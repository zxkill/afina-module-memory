package dev.afina.modules.memory

import dev.afina.core.memory.*

import kotlin.math.sqrt

interface EmbeddingModel {
    val id: String
    val version: String
    val dimensions: Int
    suspend fun embed(text: String): FloatArray
    fun release() {}
}

/**
 * Dependency-free lexical fallback. It is deliberately labelled as a fallback,
 * not as a semantic model: it hashes words, word bigrams and character
 * trigrams into a fixed vector. It keeps retrieval working if no ONNX model is
 * installed and is used by the JVM/integration tests.
 */
class HashingEmbeddingModel(
    override val dimensions: Int = 384,
    override val id: String = "hash-ngram-384",
    override val version: String = "1",
) : EmbeddingModel {
    override suspend fun embed(text: String): FloatArray {
        val out = FloatArray(dimensions)
        val normalized = text.lowercase().replace('ё', 'е')
        val words = Regex("[а-яёa-z0-9]{2,}").findAll(normalized).map { it.value }.toList()
        for (w in words) {
            add(out, w, 1.0)
            for (i in 0..w.length - 3) add(out, w.substring(i, i + 3), 0.35)
        }
        for (i in 0 until words.size - 1) add(out, words[i] + "_" + words[i + 1], 0.7)
        var norm = 0.0
        for (x in out) norm += x * x
        norm = sqrt(norm)
        if (norm > 0) for (i in out.indices) out[i] = (out[i] / norm).toFloat()
        return out
    }

    private fun add(out: FloatArray, token: String, weight: Double) {
        var h = 2166136261u
        for (ch in token) {
            h = h xor ch.code.toUInt()
            h *= 16777619u
        }
        val idx = (h.toInt() and Int.MAX_VALUE) % dimensions
        val sign = if ((h.toInt() ushr 31) and 1 == 1) -1.0 else 1.0
        out[idx] = (out[idx] + sign * weight).toFloat()
    }
}

object EmbeddingMath {
    fun cosine(a: FloatArray, b: FloatArray): Double {
        if (a.size != b.size) return 0.0
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]
        }
        return dot / (sqrt(na) * sqrt(nb) + 1e-9)
    }
}
