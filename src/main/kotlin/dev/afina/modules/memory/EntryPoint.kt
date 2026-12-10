package dev.afina.modules.memory

import dev.afina.core.integrations.BuiltinModule
import dev.afina.core.integrations.MemoryExtension
import dev.afina.core.integrations.ModuleFactory
import dev.afina.core.integrations.ModuleHost
import dev.afina.core.integrations.ModuleLifecycle
import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule {
        val repository = host.memoryRepository
        val embedding = EmbeddingFactory.create(host.context, host.store)
        val retrieval = MemoryRetrieval(repository, embedding)
        val manager = MemoryManager(repository, host.events) { item ->
            host.scope.launch {
                try { retrieval.index(item) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { host.metrics.inc("memory.index_errors") }
            }
        }
        val extraction = MemoryExtractionService(
            host.store, repository, retrieval, LocalMemoryExtractor(),
            LlmMemoryExtractor(host.llm, repository, host.store), manager, host.events, host.metrics,
        ) { host.isEnabled(it, manifest.id) }
        val worker = MemoryWorker(host.scope, extraction, host.metrics)
        val tools = MemoryModule(host.store, repository, manager, retrieval, host.permissionManager, manifest)
        return object : BuiltinModule by tools, MemoryExtension, ModuleLifecycle {
            override val embeddingId = embedding.id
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
            override fun start() = worker.start()
            override fun stop() = worker.stop()
        }
    }
}
