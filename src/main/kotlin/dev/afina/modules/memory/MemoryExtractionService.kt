package dev.afina.modules.memory

import dev.afina.core.memory.*

import dev.afina.core.events.EventBus
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Asynchronous, bounded memory extraction. The LLM is not on the hot path: a
 * completed text turn only enqueues a job. Jobs are idempotent, retried a
 * bounded number of times and never write directly to memory.
 */
class MemoryExtractionService(
    private val store: CoreStore,
    private val repo: MemoryRepository,
    private val retrieval: MemoryRetrieval,
    private val extractor: LocalMemoryExtractor,
    private val llmExtractor: LlmMemoryExtractor? = null,
    private val manager: MemoryManager,
    private val events: EventBus,
    private val metrics: MetricsRegistry,
    private val moduleEnabled: (String) -> Boolean = { true },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val paused = AtomicBoolean(false)

    fun pause() { paused.set(true) }
    fun resume() { paused.set(false) }

    fun enqueue(userId: String, conversationId: String, now: Long = System.currentTimeMillis()): String? {
        if (!moduleEnabled(userId)) return null
        if (store.getSetting("memory_optout:$conversationId") == "1") return null
        store.sessionForConversation(conversationId)?.let {
            if (store.getSetting("memory_optout:session:$it") == "1") return null
        }
        val messages = store.recentMessages(conversationId, userId, 20)
        if (messages.isEmpty()) return null
        val last = messages.last().second.take(80)
        val key = sha("$userId|$conversationId|${messages.size}|$last|${now / 60_000}")
        val payload = buildJsonArray {
            for ((role, text) in messages) add(buildJsonObject { put("role", role); put("text", text.take(1000)) })
        }.toString()
        val id = repo.enqueueJob(key, "memory.extract", userId, conversationId, now, 5, payload)
        if (id != null) {
            metrics.inc("memory.jobs_enqueued")
            events.publish("MemoryExtractionQueued", mapOf("jobId" to id), persistent = false)
        }
        return id
    }

    suspend fun processDue(now: Long = System.currentTimeMillis(), limit: Int = 3): Int {
        if (paused.get()) return 0
        var processed = 0
        for (job in repo.dueJobs(now, limit)) {
            val jobId = job["jobId"] as String
            val type = job["type"] as String
            val userId = job["userId"] as String
            val conversationId = job["conversationId"] as String?
            // Recheck consent and identity at execution time: a job may have
            // been queued before the user opted out, was disabled, or changed
            // the memory policy.
            if (store.getUser(userId) == null) {
                repo.markJob(jobId, "failed", "user_missing_or_disabled")
                processed++
                continue
            }
            if (conversationId != null && (store.getSetting("memory_optout:$conversationId") == "1" ||
                    store.sessionForConversation(conversationId)?.let { store.getSetting("memory_optout:session:$it") } == "1")) {
                repo.markJob(jobId, "done", "opted_out")
                processed++
                continue
            }
            if (!moduleEnabled(userId) || !repo.getPolicy(userId, "personal", "NORMAL").third) {
                repo.markJob(jobId, "done", "auto_extract_disabled")
                processed++
                continue
            }
            repo.markJob(jobId, "running")
            metrics.inc("memory.jobs_started")
            try {
                when (type) {
                    "memory.extract" -> extract(job, userId, conversationId)
                    "memory.consolidate" -> consolidate(userId, conversationId, job["payload"] as String)
                    else -> throw IllegalArgumentException("unknown memory job $type")
                }
                repo.markJob(jobId, "done")
                metrics.inc("memory.jobs_done")
            } catch (e: Throwable) {
                metrics.inc("memory.jobs_failed")
                val attempts = (job["attempts"] as? Int) ?: 0
                val max = (job["maxAttempts"] as? Int) ?: 3
                if (attempts + 1 < max) repo.retryJob(jobId, now + 30_000, e.message ?: "error")
                else repo.markJob(jobId, "failed", e.message ?: "error")
                events.publish("MemoryExtractionFailed", mapOf("jobId" to jobId, "error" to (e.message ?: "error")), persistent = true)
            }
            processed++
        }
        return processed
    }

    private suspend fun extract(job: Map<String, Any?>, userId: String, conversationId: String?) {
        if (conversationId == null) return
        if (store.getSetting("memory_optout:$conversationId") == "1") return
        if (store.getUser(userId) == null) return
        if (!moduleEnabled(userId) || !repo.getPolicy(userId, "personal", "NORMAL").third) return
        // Re-read the conversation at execution time; do not trust a stale job
        // payload. The repository re-checks the owner as part of this read.
        val messages = store.recentMessages(conversationId, userId, 20)
        if (messages.isEmpty()) return
        val cloudResult = llmExtractor?.extract(userId, conversationId, messages, job["jobId"] as String)
        val result = if (cloudResult != null && cloudResult.candidates.isNotEmpty()) cloudResult
            else extractor.extract(userId, conversationId, messages)
        if (result.provider == "cloud_llm" && !repo.getPolicy(userId, "personal", "NORMAL").second) return
        val sourceId = repo.addSource(userId, "conversation", conversationId)
        for (c in result.candidates) {
            if (store.getSetting("memory_optout:$conversationId") == "1") break
            if (store.getUser(userId) == null) break
            if (!moduleEnabled(userId) || !repo.getPolicy(userId, "personal", "NORMAL").third) break
            if (c.origin == MemoryOrigin.ASSISTANT_INFERENCE || c.origin == MemoryOrigin.ASSUMPTION) continue
            if (MemoryPrivacyFilter.sensitivityOf(c.content) == MemorySensitivity.SECRET) continue
            val categoryPolicy = repo.getPolicy(userId, "personal", c.sensitivity.name)
            if (!categoryPolicy.third && c.sensitivity != MemorySensitivity.NORMAL) continue
            val withSource = c.copy(sourceId = sourceId)
            val applied = manager.apply(userId, withSource)
            val recordId = applied.recordId
            if (applied.action in setOf("created", "updated", "temporary") && recordId != null) {
                repo.getItem(recordId)?.let { retrieval.index(it) }
                if (withSource.type in setOf("preference", "profile", "possession", "device") &&
                    withSource.sensitivity == MemorySensitivity.NORMAL &&
                    withSource.origin in setOf(MemoryOrigin.USER_STATED, MemoryOrigin.TOOL_VERIFIED)) {
                    repo.upsertAttribute(ProfileAttribute(
                        id = "attr_" + store.random(12), userId = userId,
                        key = withSource.recordKey, value = withSource.content,
                        valueType = "text", confidence = withSource.confidence,
                        sourceRecordId = recordId, status = "active", version = 1,
                    ))
                }
                if (withSource.type == "project") {
                    val now = System.currentTimeMillis()
                    val projectId = repo.upsertProject(ProjectItem(
                        id = "prj_" + store.random(12), userId = userId,
                        name = withSource.content.take(80), description = withSource.content,
                        goal = "", status = "active", createdAt = now, updatedAt = now,
                    ))
                    repo.linkProject(projectId, conversationId, recordId, "derived_from_memory")
                }
                events.publish(EventBus.MEMORY_UPDATED, mapOf(
                    "action" to applied.action, "recordId" to recordId,
                ), persistent = true)
            }
        }
        metrics.observe("memory.extract_ms", 0.0)
        // Consolidation is a separate, deferrable job.
        repo.enqueueJob(sha("cons|$userId|$conversationId|${messages.size}"), "memory.consolidate",
            userId, conversationId, System.currentTimeMillis() + 60_000, 8, "{}")
    }

    private fun consolidate(userId: String, conversationId: String?, payload: String) {
        if (conversationId == null) return
        val messages = store.recentMessages(conversationId, userId, 30)
        if (messages.size < 4) return
        val userTexts = messages.filter { it.first == "user" }.map { it.second.trim() }.filter { it.length > 10 }
        if (userTexts.isEmpty()) return
        // Extractive summary: keep the user's own significant statements, not model guesses.
        val summary = userTexts.takeLast(6).joinToString(" ") { it.take(180) }.take(1200)
        repo.saveSummary(conversationId, userId, summary)
        events.publish("MemoryConsolidated", mapOf("conversationId" to conversationId, "userId" to userId), persistent = true)
        metrics.inc("memory.consolidations")
    }

    private fun sha(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

class MemoryWorker(
    private val scope: CoroutineScope,
    private val service: MemoryExtractionService,
    private val metrics: MetricsRegistry,
) {
    private var job: Job? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        job = scope.launch {
            while (isActive && running.get()) {
                try { service.processDue() } catch (_: Throwable) { metrics.inc("memory.worker_errors") }
                delay(5000)
            }
        }
    }

    fun stop() {
        running.set(false)
        job?.cancel()
        job = null
    }
}
