package dev.afina.modules.memory

import dev.afina.core.integrations.BuiltinModule
import dev.afina.core.integrations.MemoryExtension
import dev.afina.core.integrations.ModuleDiaryBridge
import dev.afina.core.integrations.ModuleFactory
import dev.afina.core.integrations.ModuleHost
import dev.afina.core.integrations.ModuleLifecycle
import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.integrations.ModuleObservationBridge
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryItem
import dev.afina.core.memory.MemoryStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule {
        val db = MemoryDb(host.context)
        db.migrateFromCore()
        val repository = ModuleMemoryRepository(host.context, db)
        val embedding = EmbeddingFactory.create(host.context, host.data)
        val retrieval = MemoryRetrieval(repository, embedding)
        val chronicleStore = SqliteChronicleStateStore(host.context, db)
        val chronicle = ChronicleService(
            store = chronicleStore,
            policy = { userId, space, category -> repository.getPolicy(userId, space, category) },
            cloudSourceAllowed = { userId, _, ref ->
                val p = repository.getPolicy(userId, "personal", "NORMAL")
                when {
                    !p.first || !p.second -> false
                    ref != null && ref.startsWith("record:") -> {
                        val item = repository.getItem(ref.removePrefix("record:"))
                        item != null && CloudTransferPolicy.canSend(repository, userId, item)
                    }
                    else -> true
                }
            },
            jobSink = { key, type, userId, conv, scheduledAt, priority, payload ->
                repository.enqueueJob(key, type, userId, conv, scheduledAt, priority, payload)
            },
            legacyConversationOptOut = { conv -> host.data.setting("memory_optout:$conv") == "1" },
            onConversationExcluded = { userId, conv ->
                host.data.putSetting("memory_optout:$conv", "1")
                repository.optOutConversation(userId, conv)
                retrieval.invalidate()
            },
        )
        val context = MemoryContext(host.data, repository, retrieval, chronicle)
        val manager = MemoryManager(repository, host.events) { item ->
            host.scope.launch {
                try { retrieval.index(item) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { host.metrics.inc("memory.index_errors") }
            }
        }
        val extraction = MemoryExtractionService(
            host.data, repository, retrieval, LocalMemoryExtractor(),
            LlmMemoryExtractor(host.llm, repository, host.data), manager, host.events, host.metrics,
            chronicle = chronicle,
        ) { host.isEnabled(it, manifest.id) }
        val worker = MemoryWorker(host.scope, extraction, host.metrics)
        val tools = MemoryModule(host.data, repository, manager, retrieval, host.permissionManager, manifest, chronicle)
        return object : BuiltinModule by tools, MemoryExtension, ModuleLifecycle, ModuleDiaryBridge, ModuleObservationBridge {
            override val embeddingId = embedding.id
            override val ownsRepository = true
            override fun recentObservations(userId: String, purpose: String, limit: Int): List<String> {
                // Cloud-purpose context is filtered by memory policy (cloudAllowed, exclusions, SECRET).
                val ctx = chronicle.context(userId, "cloud", 1800)
                return ctx.text.split('\n').map { it.trim() }.filter { it.isNotBlank() }.take(limit.coerceIn(1, 20))
            }
            override fun recordEvent(
                userId: String, title: String, content: String, sourceRef: String,
                kind: String, eventAt: Long, dedupKey: String,
            ): String? {
                if (title.isBlank() || content.isBlank()) return null
                if (!repository.getPolicy(userId, "personal", "NORMAL").first) return null
                val res = chronicle.recordEvent(userId, EventInput(
                    kind = kind.ifBlank { "result" },
                    title = title.trim().take(200),
                    content = content.trim().take(4000),
                    author = ChronicleAuthor.ASSISTANT,
                    eventAt = eventAt,
                    origin = "module_research",
                    sourceRef = sourceRef.takeIf { it.isNotBlank() },
                    dedupKey = dedupKey.takeIf { it.isNotBlank() },
                ))
                val ev = res.event ?: return null
                // Rebuild immediately so the diary is visible even if the background worker is delayed.
                chronicle.buildDiariesForDate(userId, ev.localDate)
                return ev.id
            }
            override fun retractSource(userId: String, sourceRef: String): Int {
                if (sourceRef.isBlank()) return 0
                val ids = chronicleStore.load(userId).events.filter { it.sourceRef == sourceRef }.map { it.id }
                var removed = 0
                for (id in ids) {
                    if (chronicle.forgetEpisode(userId, id, "module_source_retracted").removedEvent) removed++
                }
                return removed
            }
            override fun item(id: String) = repository.getItem(id)
            override fun insertItem(item: MemoryItem) = repository.insertItem(item)
            override fun addSource(userId: String?, type: String, refId: String?) =
                repository.addSource(userId, type, refId)
            override fun isTombstoned(userId: String, key: String, content: String) =
                repository.isTombstoned(userId, key, content)
            override fun upsertAttribute(attribute: dev.afina.core.memory.ProfileAttribute) =
                repository.upsertAttribute(attribute)
            override fun upsertProject(project: dev.afina.core.memory.ProjectItem) =
                repository.upsertProject(project)
            override fun deleteCascade(recordId: String, userId: String) =
                repository.deleteCascade(recordId, userId)
            override fun listItems(
                space: String,
                ownerUserId: String?,
                statuses: Set<MemoryStatus>,
                limit: Int,
            ) = repository.listItems(space, ownerUserId, statuses, limit)
            override fun countJobs() = repository.countJobs()
            override fun countEmbeddings(model: String) = repository.countEmbeddings(model)
            override fun candidates(userId: String, limit: Int) = repository.listCandidates(userId, limit)
            override fun candidate(candidateId: String, userId: String) =
                repository.getCandidate(candidateId, userId)
            override fun deleteCandidate(candidateId: String, userId: String) =
                repository.deleteCandidate(candidateId, userId)
            override fun conflicts(userId: String, limit: Int) = repository.listConflicts(userId, limit)
            override fun attributes(userId: String) = repository.listAttributes(userId)
            override fun projects(userId: String) = repository.listProjects(userId)
            override fun projectSourceRecord(projectId: String) = repository.projectSourceRecord(projectId)
            override fun policy(userId: String, space: String, category: String) =
                repository.getPolicy(userId, space, category)
            override fun setPolicy(
                userId: String,
                space: String,
                category: String,
                contextAllowed: Boolean,
                cloudAllowed: Boolean,
                autoExtract: Boolean,
            ) = repository.setPolicy(userId, space, category, contextAllowed, cloudAllowed, autoExtract)
            override fun summaries(userId: String, limit: Int) =
                repository.listSummariesDetailed(userId, limit)
            override fun apply(userId: String, candidate: MemoryCandidate) = manager.apply(userId, candidate)
            override fun resolveConflict(userId: String, conflictId: String, keep: String) =
                manager.resolveConflict(userId, conflictId, keep)
            override fun enqueue(userId: String, conversationId: String) = extraction.enqueue(userId, conversationId)
            override suspend fun processDue() = extraction.processDue()
            override suspend fun index(item: MemoryItem) = retrieval.index(item)
            override suspend fun indexAll(userId: String, space: String) = retrieval.indexAll(userId, space)
            override suspend fun search(userId: String, query: String, space: String, limit: Int,
                                        includeFamily: Boolean, now: Long) =
                retrieval.search(userId, query, space, limit, includeFamily, now)
            override suspend fun context(
                request: dev.afina.core.model.CoreRequest,
                purpose: String,
                maxChars: Int,
                now: Long,
            ) = context.build(request, purpose, maxChars, now)
            override fun start() = worker.start()
            override fun stop() = worker.stop()
        }
    }
}
