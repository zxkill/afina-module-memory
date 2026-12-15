package dev.afina.modules.memory

import dev.afina.core.memory.*
import dev.afina.core.integrations.MemoryApplyResult

import dev.afina.core.events.EventBus
import java.security.MessageDigest
import java.util.Locale


/**
 * Trusted Memory Manager. The extractor/LLM only proposes candidates; this
 * class decides duplicate/update/conflict/tombstone behavior and writes
 * versions. Old facts are retained as SUPERSEDED, not overwritten.
 */
class MemoryManager(
    private val repo: ModuleMemoryRepository,
    private val events: EventBus? = null,
    private val onChanged: ((MemoryItem) -> Unit)? = null,
) {
    fun changePersonal(userId: String, id: String, version: Int, replacement: String?): Boolean {
        if (!repo.changePersonal(userId, id, version, replacement)) return false
        if (replacement != null) repo.getItem(id)?.let { onChanged?.invoke(it) }
        events?.publish(EventBus.MEMORY_UPDATED, mapOf(
            "action" to if (replacement == null) "deleted" else "updated", "recordId" to id,
        ), persistent = true)
        return true
    }

    fun apply(userId: String, candidate: MemoryCandidate, createOnly: Boolean = false): MemoryApplyResult {
        if (candidate.ownerUserId != userId) return MemoryApplyResult(null, "rejected", reason = "owner_mismatch")
        if (repo.isTombstoned(userId, candidate.recordKey, candidate.content)) {
            return MemoryApplyResult(null, "rejected", reason = "tombstoned")
        }
        val space = candidate.space
        val existing = if (createOnly) null else findRelated(userId, space, candidate)
        val now = System.currentTimeMillis()

        if (existing == null) {
            val item = toItem(candidate, existing = null, now)
            val id = repo.insertItem(item)
            repo.addEvidence(id, candidate.sourceId, null, candidate.content)
            repo.index(id, candidate.content)
            onChanged?.invoke(item.copy(id = id))
            events?.publish(EventBus.MEMORY_UPDATED, mapOf("action" to "created", "recordId" to id), persistent = true)
            return MemoryApplyResult(id, "created")
        }

        if (sameValue(existing.content, candidate.content)) {
            repo.addEvidence(existing.id, candidate.sourceId, null, candidate.content)
            val merged = existing.copy(
                confidence = maxOf(existing.confidence, candidate.confidence),
                salience = maxOf(existing.salience, candidate.salience),
                updatedAt = now,
            )
            repo.updateItem(merged)
            return MemoryApplyResult(existing.id, "duplicate")
        }

        if (isTemporary(candidate)) {
            val item = toItem(candidate, null, now).copy(validTo = now + 24 * 3600 * 1000L, salience = 0.3f)
            val id = repo.insertItem(item)
            repo.addEvidence(id, candidate.sourceId, null, candidate.content)
            repo.index(id, candidate.content)
            onChanged?.invoke(item.copy(id = id))
            return MemoryApplyResult(id, "temporary")
        }

        val correction = candidate.type == "correction" ||
            Regex("(на самом деле|исправь|неверно|ошибся|поменял|изменил|теперь|сейчас у меня|уже не)").containsMatchIn(candidate.content.lowercase(Locale("ru")))
        if (correction || candidate.origin == MemoryOrigin.USER_STATED) {
            val old = existing.copy(status = MemoryStatus.SUPERSEDED, validTo = now, updatedAt = now)
            repo.updateItem(old)
            repo.addRevision(old, userId, "superseded by ${candidate.recordKey}")
            val item = toItem(candidate, existing, now)
            val id = repo.insertItem(item)
            repo.addEvidence(id, candidate.sourceId, null, candidate.content)
            repo.index(id, candidate.content)
            onChanged?.invoke(item.copy(id = id))
            events?.publish(EventBus.MEMORY_UPDATED, mapOf("action" to "updated", "recordId" to id), persistent = true)
            return MemoryApplyResult(id, "updated", reason = "user_correction_or_update")
        }

        val conflictId = repo.addConflict(userId, candidate.recordKey, existing.id, candidate.id)
        val disputed = toItem(candidate, existing, now).copy(status = MemoryStatus.DISPUTED)
        val id = repo.insertItem(disputed)
        repo.addEvidence(id, candidate.sourceId, null, candidate.content)
        events?.publish("MemoryConflict", mapOf("conflictId" to conflictId, "recordId" to id), persistent = true)
        return MemoryApplyResult(id, "conflict", conflictId)
    }

    fun resolveConflict(userId: String, conflictId: String, keep: String): MemoryApplyResult {
        val conflict = repo.getConflict(userId, conflictId)
            ?: return MemoryApplyResult(null, "rejected", reason = "conflict_not_found")
        if (conflict["status"] != "open") return MemoryApplyResult(null, "rejected", reason = "already_resolved")
        val aId = conflict["a"]!!
        val bId = conflict["b"]!!
        val a = repo.getItem(aId) ?: return MemoryApplyResult(null, "rejected", reason = "record_missing")
        val b = repo.getItem(bId) ?: return MemoryApplyResult(null, "rejected", reason = "record_missing")
        if (a.ownerUserId != userId || b.ownerUserId != userId) return MemoryApplyResult(null, "rejected", reason = "owner_mismatch")
        val now = System.currentTimeMillis()
        if (keep == "a") {
            repo.updateItem(b.copy(status = MemoryStatus.REJECTED, updatedAt = now))
            repo.resolveConflict(conflictId, "kept_a")
            onChanged?.invoke(a)
            return MemoryApplyResult(aId, "conflict_kept_a")
        }
        if (keep != "b") return MemoryApplyResult(null, "rejected", reason = "bad_choice")
        val old = a.copy(status = MemoryStatus.SUPERSEDED, validTo = now, updatedAt = now)
        repo.updateItem(old)
        repo.addRevision(old, userId, "conflict resolution $conflictId")
        val active = b.copy(status = MemoryStatus.ACTIVE, version = a.version + 1,
            validFrom = now, validTo = null, updatedAt = now, lastVerified = now)
        repo.updateItem(active)
        repo.resolveConflict(conflictId, "kept_b")
        onChanged?.invoke(active)
        return MemoryApplyResult(bId, "conflict_kept_b")
    }

    private fun findRelated(userId: String, space: String, candidate: MemoryCandidate): MemoryItem? {        repo.findActiveByKey(space, userId, candidate.recordKey)?.let { return it }
        val active = repo.listItems(space, userId, setOf(MemoryStatus.ACTIVE), 500)
        val tokens = tokens(candidate.content)
        return active.filter { item ->
            val overlap = tokens.intersect(tokens(item.content)).size.toDouble() /
                maxOf(1, tokens.union(tokens(item.content)).size)
            overlap >= 0.5
        }.maxByOrNull { it.updatedAt }
    }

    private fun toItem(candidate: MemoryCandidate, existing: MemoryItem?, now: Long): MemoryItem {
        val version = (existing?.version ?: 0) + 1
        return MemoryItem(
            id = "mem_" + MessageDigest.getInstance("SHA-256")
                .digest("${candidate.ownerUserId}|${candidate.recordKey}|${candidate.content}|$now".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(16),
            space = candidate.space, ownerUserId = candidate.ownerUserId, type = candidate.type,
            recordKey = candidate.recordKey, content = candidate.content,
            sourceId = candidate.sourceId, confidence = candidate.confidence,
            salience = candidate.salience, sensitivity = candidate.sensitivity,
            origin = candidate.origin, status = MemoryStatus.ACTIVE, version = version,
            createdAt = now, updatedAt = now, validFrom = now, validTo = null,
            lastVerified = now, contextAllowed = true, cloudAllowed = candidate.sensitivity == MemorySensitivity.NORMAL,
        )
    }

    private fun isTemporary(candidate: MemoryCandidate): Boolean =
        candidate.origin == MemoryOrigin.TEMPORARY_INTENT &&
            Regex("(сегодня|вчера|на этой неделе|сейчас)").containsMatchIn(candidate.content.lowercase())

    private fun sameValue(a: String, b: String): Boolean {
        val x = normalize(a); val y = normalize(b)
        return x == y || x.contains(y) || y.contains(x)
    }

    private fun normalize(s: String): String =
        s.lowercase(Locale("ru", "RU")).replace('ё', 'е').replace(Regex("[^а-яa-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ").trim()

    private fun tokens(s: String): Set<String> =
        Regex("[а-яa-z0-9]{3,}").findAll(normalize(s)).map { it.value }.toSet()
}
