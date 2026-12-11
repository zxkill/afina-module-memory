package dev.afina.modules.memory

import dev.afina.core.memory.*

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp

/**
 * Hybrid retrieval: local embedding cosine + lexical overlap + recency +
 * confidence/salience. Candidate rows and vectors are decrypted once per
 * repository revision; Android Keystore AES operations are too expensive to
 * repeat for every query, and retrieval cost must stay bounded as memory grows.
 */
class MemoryRetrieval(
    private val repo: ModuleMemoryRepository,
    private val embedding: EmbeddingModel = HashingEmbeddingModel(),
) {
    private data class CachedItem(val item: MemoryItem, val tokens: Set<String>)
    private data class Snapshot(
        val revision: Long,
        val entries: List<CachedItem>,
        val vectors: Map<String, FloatArray>,
    )

    private val cache = ConcurrentHashMap<String, Snapshot>()

    suspend fun index(item: MemoryItem) {
        val vec = embedding.embed(item.content)
        repo.putEmbedding(item.id, embedding.id, embedding.version, vec)
        repo.index(item.id, item.content)
    }

    suspend fun indexAll(userId: String, space: String = "personal") {
        val owner = if (space == "personal") userId else null
        for (item in repo.listItems(space, owner, setOf(MemoryStatus.ACTIVE), 10_000)) {
            index(item)
        }
    }

    suspend fun search(
        userId: String,
        query: String,
        space: String = "personal",
        limit: Int = 10,
        includeFamily: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): List<RetrievedMemory> {
        val owner = if (space == "personal") userId else null
        val combined = mutableListOf<CachedItem>()
        val vectors = mutableMapOf<String, FloatArray>()
        combined += snapshot(space, owner).entries
        vectors.putAll(snapshot(space, owner).vectors)
        if (includeFamily && space == "personal") {
            val family = snapshot("family", null)
            combined += family.entries
            vectors.putAll(family.vectors)
        }
        if (combined.isEmpty()) return emptyList()
        val qTokens = tokens(query)
        val qVec = embedding.embed(query)

        val scored = combined.map { cached ->
            val item = cached.item
            val vec = vectors[item.id]
            val cos = if (vec != null) EmbeddingMath.cosine(qVec, vec).coerceIn(0.0, 1.0) else 0.0
            val lexical = if (qTokens.isEmpty() || cached.tokens.isEmpty()) 0.0
            else qTokens.intersect(cached.tokens).size.toDouble() / qTokens.size
            val ageDays = ((now - item.updatedAt).coerceAtLeast(0)) / 86_400_000.0
            val recency = exp(-ageDays / 120.0)
            val quality = item.confidence * 0.6 + item.salience * 0.4
            var score = cos * 0.55 + lexical * 0.25 + recency * 0.10 + quality * 0.10
            if (item.recordKey.isNotBlank() && qTokens.any { item.recordKey.contains(it) }) score += 0.05
            val reason = buildString {
                append("cos=").append("%.2f".format(cos))
                append(",lex=").append("%.2f".format(lexical))
                append(",recency=").append("%.2f".format(recency))
            }
            RetrievedMemory(item, score.coerceIn(0.0, 2.0), reason)
        }
        return scored.sortedByDescending { it.score }
            .distinctBy { it.item.ownerUserId + "|" + it.item.space + "|" + normalizeContent(it.item.content) }
            .take(limit)
    }

    fun invalidate() = cache.clear()

    fun release() = embedding.release()

    private fun snapshot(space: String, owner: String?): Snapshot {
        val revision = repo.revision()
        val key = "$space|${owner ?: "-"}|${embedding.id}|${embedding.version}"
        cache[key]?.let { if (it.revision == revision) return it }
        val items = repo.listItems(space, owner, setOf(MemoryStatus.ACTIVE), 100_000)
        val vectors = repo.embeddings(owner, space, embedding.id).toMap()
        val snap = Snapshot(revision, items.map { CachedItem(it, tokens(it.content)) }, vectors)
        if (cache.size > 16) cache.clear()
        cache[key] = snap
        return snap
    }

    private fun normalizeContent(s: String): String =
        s.lowercase().replace('ё', 'е').replace(Regex("[^а-яa-z0-9]+"), " ").trim()

    private fun tokens(s: String): Set<String> =
        Regex("[а-яёa-z0-9]{3,}").findAll(s.lowercase().replace('ё', 'е')).map { it.value }.toSet()
}
