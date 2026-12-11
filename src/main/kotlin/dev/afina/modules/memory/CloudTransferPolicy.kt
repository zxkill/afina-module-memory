package dev.afina.modules.memory

import dev.afina.core.memory.*

/**
 * Single policy point for local memory reads that may be forwarded to a cloud
 * model. A local permission check alone is not enough: the record, its source
 * message and the current cloud policy all have to agree.
 */
object CloudTransferPolicy {
    fun canSend(
        repo: ModuleMemoryRepository,
        userId: String,
        space: String,
        sensitivity: MemorySensitivity,
        sourceId: String?,
    ): Boolean {
        if (sensitivity != MemorySensitivity.NORMAL) return false
        val policy = repo.getPolicy(userId, space, sensitivity.name)
        if (!policy.first || !policy.second) return false
        if (sourceId != null) {
            val source = repo.getItem(sourceId) ?: return false
            if (source.ownerUserId != null && source.ownerUserId != userId) return false
            if (!source.contextAllowed || !source.cloudAllowed) return false
            if (source.sensitivity != MemorySensitivity.NORMAL) return false
            val sourcePolicy = repo.getPolicy(userId, source.space, source.sensitivity.name)
            if (!sourcePolicy.first || !sourcePolicy.second) return false
        }
        return true
    }

    fun canSend(repo: ModuleMemoryRepository, userId: String, item: MemoryItem): Boolean =
        canSend(repo, userId, item.space, item.sensitivity, item.sourceId)
}
