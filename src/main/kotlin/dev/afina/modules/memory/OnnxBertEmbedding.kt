package dev.afina.modules.memory

import dev.afina.core.memory.*
import dev.afina.core.integrations.ModuleData

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * Optional local ONNX BERT encoder (rubert-tiny / rubert-tiny2). Tokenization
 * is a small WordPiece implementation over the model's vocab.txt; only the
 * encoder runs locally, never a generative LLM.
 */
class OnnxBertEmbeddingModel(
    private val context: Context,
    private val modelFile: File,
    private val vocabFile: File,
    override val id: String,
    override val dimensions: Int,
    private val maxLength: Int = 128,
    private val lowercase: Boolean = true,
) : EmbeddingModel {
    override val version: String = "onnx-v1"
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val vocab: Map<String, Int>
    private val cls: Int
    private val sep: Int
    private val pad: Int
    private val unk: Int

    init {
        require(modelFile.isFile) { "embedding model not found: ${modelFile.absolutePath}" }
        require(vocabFile.isFile) { "embedding vocab not found: ${vocabFile.absolutePath}" }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelFile.absolutePath, opts)
        vocab = HashMap<String, Int>(90_000).apply {
            vocabFile.useLines { lines -> lines.forEachIndexed { i, token -> put(token, i) } }
        }
        cls = vocab["[CLS]"] ?: 1
        sep = vocab["[SEP]"] ?: 2
        pad = vocab["[PAD]"] ?: 0
        unk = vocab["[UNK]"] ?: 100
    }

    override suspend fun embed(text: String): FloatArray = withContext(Dispatchers.Default) {
        val ids = tokenize(text)
        val len = ids.size
        val inputIds = LongArray(len) { ids[it].toLong() }
        val mask = LongArray(len) { 1L }
        val types = LongArray(len) { 0L }
        val tensors = mutableListOf<OnnxTensor>()
        try {
            val t1 = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), longArrayOf(1, len.toLong()))
            val t2 = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), longArrayOf(1, len.toLong()))
            val t3 = OnnxTensor.createTensor(env, LongBuffer.wrap(types), longArrayOf(1, len.toLong()))
            tensors += t1; tensors += t2; tensors += t3
            val inputs = mapOf("input_ids" to t1, "attention_mask" to t2, "token_type_ids" to t3)
            session.run(inputs).use { result ->
                val value = result[0].value
                val vec = when (value) {
                    is Array<*> -> {
                        val first = value.firstOrNull()
                        @Suppress("UNCHECKED_CAST")
                        (first as? FloatArray)?.copyOf() ?: FloatArray(dimensions)
                    }
                    is FloatArray -> value
                    else -> FloatArray(dimensions)
                }
                normalize(vec)
            }
        } finally {
            tensors.forEach { try { it.close() } catch (_: Throwable) {} }
        }
    }

    private fun tokenize(text: String): List<Int> {
        val normalized = if (lowercase) text.lowercase().replace('ё', 'е') else text
        val basic = mutableListOf<String>()
        val word = StringBuilder()
        fun flush() { if (word.isNotEmpty()) { basic += word.toString(); word.clear() } }
        for (ch in normalized) {
            when {
                ch.isWhitespace() -> flush()
                ch.isLetterOrDigit() -> word.append(ch)
                else -> { flush(); basic += ch.toString() }
            }
        }
        flush()
        val ids = mutableListOf<Int>()
        ids += cls
        for (w in basic) {
            val pieces = wordPiece(w)
            if (ids.size + pieces.size >= maxLength) break
            ids += pieces
        }
        ids += sep
        while (ids.size < maxLength && ids.size < 8) ids += pad
        return ids
    }

    private fun wordPiece(word: String): List<Int> {
        if (word.length > 100) return listOf(unk)
        val out = mutableListOf<Int>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            var found = -1
            while (start < end) {
                val piece = if (start == 0) word.substring(start, end) else "##" + word.substring(start, end)
                val id = vocab[piece]
                if (id != null) { found = id; break }
                end--
            }
            if (found < 0) return listOf(unk)
            out += found
            start = end
        }
        return out
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x
        n = sqrt(n)
        if (n <= 1e-9) return v
        for (i in v.indices) v[i] = (v[i] / n).toFloat()
        return v
    }

    override fun release() {
        try { session.close() } catch (_: Throwable) {}
    }
}

object EmbeddingFactory {
    fun create(context: Context, data: ModuleData): EmbeddingModel {
        val chosen = data.setting("embedding_model") ?: "rubert-tiny"
        val dir = dev.afina.core.ModelStore.embeddingDir(context)
        val file = File(dir, "$chosen.onnx")
        val vocab = File(dir, "${chosen}_vocab.txt")
        if (file.isFile && vocab.isFile) {
            return try {
                val dim = when (chosen) { "rubert-tiny2", "rubert-tiny" -> 312; else -> 312 }
                OnnxBertEmbeddingModel(context, file, vocab, chosen, dim)
            } catch (_: Throwable) { HashingEmbeddingModel() }
        }
        return HashingEmbeddingModel()
    }
}
