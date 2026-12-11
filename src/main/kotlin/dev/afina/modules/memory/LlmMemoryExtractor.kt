package dev.afina.modules.memory

import dev.afina.core.memory.*

import dev.afina.core.llm.LlmGateway
import dev.afina.core.llm.LlmMessage
import dev.afina.core.integrations.ModuleData
import kotlinx.serialization.json.*
import java.security.MessageDigest

/**
 * Optional cloud structured extractor. It is used only when a real provider is
 * configured, the user's cloud/auto-extract policy allows it, the conversation
 * is not opted out, and the source messages pass the local privacy filter.
 * The model returns candidates, never SQL or tool calls; MemoryManager still
 * validates and writes them, and an unsupported model candidate is discarded.
 */
class LlmMemoryExtractor(
    private val llm: LlmGateway,
    private val repo: ModuleMemoryRepository,
    private val data: ModuleData,
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    suspend fun extract(
        userId: String,
        conversationId: String,
        messages: List<Pair<String, String>>,
        requestId: String,
    ): ExtractionResult? {
        if (!llm.isCloudConfigured("memory")) return null
        if (data.user(userId) == null) return null
        if (data.setting("memory_optout:$conversationId") == "1") return null
        val policy = repo.getPolicy(userId, "personal", "NORMAL")
        if (!policy.third || !policy.second) return null // auto-extract or cloud disabled
        val safeMessages = messages.filter { it.first == "user" }
            .filter { MemoryPrivacyFilter.safeForCloud(it.second) }
            .takeLast(12)
        if (safeMessages.isEmpty()) return null
        val source = safeMessages.joinToString("\n") { "Пользователь: ${it.second.take(800)}" }
        val schema = """
            {"candidates":[{"type":"preference|fact|goal|project|decision|profile|possession",
            "key":"stable_snake_case_key","content":"краткое утверждение на русском",
            "confidence":0.0..1.0,"sensitivity":"NORMAL|HEALTH|FINANCIAL|ADDRESS|DOCUMENT|THIRD_PARTY|MINOR"}]}
        """.trimIndent()
        val prompt = "Извлеки только устойчивые значимые сведения, прямо подтверждённые текстом пользователя. " +
            "Не извлекай команды, вопросы, разовые события и секреты. Не придумывай факты. " +
            "Каждый кандидат должен содержать ровно один факт. Формулируй кратко, в третьем лице, " +
            "например «Пользователь любит зелёный чай» или «Пользователь работает инженером в Казани». " +
            "Не объединяй несколько фактов в одну строку. Не добавляй даты, метаданные, пояснения, " +
            "упоминания других записей или предположения. " +
            "Верни строгий JSON по схеме: $schema\n\nДиалог:\n$source"
        val response = try {
            llm.complete(
                listOf(LlmMessage("system", "Ты извлекатель памяти. Возвращай только JSON, без пояснений."),
                    LlmMessage("user", prompt)),
                requestId, userId = userId, category = "memory",
            )
        } catch (_: Throwable) { return null }
        val array = try {
            val root = json.parseToJsonElement(response.text).jsonObject
            root["candidates"]?.jsonArray ?: return null
        } catch (_: Throwable) { return null }
        val out = mutableListOf<MemoryCandidate>()
        for (el in array.take(8)) {
            val o = try { el.jsonObject } catch (_: Throwable) { continue }
            val type = o["type"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: continue
            if (type !in setOf("preference", "fact", "goal", "project", "decision", "profile", "possession")) continue
            val key = o["key"]?.jsonPrimitive?.contentOrNull?.take(80)?.lowercase() ?: continue
            val content = o["content"]?.jsonPrimitive?.contentOrNull?.take(300) ?: continue
            if (content.isBlank() || key.isBlank()) continue
            val sensitivity = try {
                MemorySensitivity.valueOf(o["sensitivity"]?.jsonPrimitive?.contentOrNull ?: "NORMAL")
            } catch (_: Throwable) { MemorySensitivity.NORMAL }
            if (sensitivity != MemorySensitivity.NORMAL) continue
            // A candidate must be supported by the user's source text. The model
            // may summarize, but it may not invent a fact and label it as a user statement.
            if (MemoryPrivacyFilter.sensitivityOf(content) != MemorySensitivity.NORMAL) continue
            if (!MemoryPrivacyFilter.supportedBySource(content, source)) continue
            val confidence = (o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.6)
                .toFloat().coerceIn(0f, 0.9f)
            val id = "cand_" + MessageDigest.getInstance("SHA-256")
                .digest("$userId|$key|$content|$requestId".toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
            out += MemoryCandidate(
                id = id, space = "personal", ownerUserId = userId, type = type, recordKey = key,
                content = content, structured = null, confidence = confidence,
                salience = 0.65f, sensitivity = sensitivity, origin = MemoryOrigin.USER_STATED,
                sourceId = "src_llm_$requestId", createdAt = System.currentTimeMillis(),
            )
        }
        return ExtractionResult(out, "cloud_llm", emptyList())
    }
}
