package dev.afina.modules.memory

import dev.afina.core.memory.*

import java.security.MessageDigest
import java.util.Locale

/**
 * Local, explainable extractor. It only proposes candidates; MemoryManager
 * decides whether they become memory. It never treats a command, a question or
 * a one-off event as a stable personal fact.
 */
class LocalMemoryExtractor {

    private val secret = Regex("(пароль|токен|api[_ -]?key|приватн\\w* ключ|pin|пин-код|seed-фраз)", RegexOption.IGNORE_CASE)
    private val command = Regex("^(который час|сколько времени|какое сегодня|какая сегодня|посчитай|вычисли|добавь|удали|очисти|напомни|поставь напоминание|сделай|включи|выключи|поставь громкость|диагностика|статус системы|что в .*списке)", RegexOption.IGNORE_CASE)
    private val health = Regex("(болею|болезн|диагноз|лекарств|аллерги|здоров|терапевт|врач)", RegexOption.IGNORE_CASE)
    private val finance = Regex("(зарплат|доход|расход|кредит|ипотек|банк|карт[аы]|деньг|бюджет|налог)", RegexOption.IGNORE_CASE)
    private val address = Regex("(адрес|улица|проспект|дом \\d|квартир|почтовый индекс)", RegexOption.IGNORE_CASE)
    private val thirdParty = Regex("(моя жена|мой муж|моя мама|мой папа|сын|дочь|коллег|друг|подруг)", RegexOption.IGNORE_CASE)
    private val minor = Regex("(ребен|ребён|школ|детск|несовершеннолет)", RegexOption.IGNORE_CASE)

    fun extract(userId: String, conversationId: String, messages: List<Pair<String, String>>, now: Long = System.currentTimeMillis()): ExtractionResult {
        val candidates = mutableListOf<MemoryCandidate>()
        val rejected = mutableListOf<String>()
        for ((role, raw) in messages) {
            if (role != "user") continue
            if (secret.containsMatchIn(raw)) { rejected += "secret"; continue }
            if (command.containsMatchIn(raw.trim())) { rejected += "command"; continue }
            val sentences = raw.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.length in 8..300 }
            for (sentence in sentences.take(3)) {
                val c = classify(userId, conversationId, sentence, now) ?: continue
                if (candidates.none { it.recordKey == c.recordKey && it.content.equals(c.content, true) }) {
                    candidates += c
                }
                if (candidates.size >= 6) break
            }
            if (candidates.size >= 6) break
        }
        return ExtractionResult(candidates, "local_rules", rejected)
    }

    private fun classify(userId: String, conversationId: String, sentence: String, now: Long): MemoryCandidate? {
        val s = sentence.trim().trimEnd('.', '!', '?')
        val lower = s.lowercase(Locale("ru", "RU")).replace('ё', 'е')
        if (s.length < 8) return null
        var type: String? = null
        var key: String? = null
        var content: String? = null
        var origin = MemoryOrigin.USER_STATED
        var sensitivity = MemorySensitivity.NORMAL
        var confidence = 0.75f
        var temporary = false

        fun put(t: String, k: String, c: String) { type = t; key = k; content = c }

        when {
            Regex("(?:^|\\s)(?:я\\s+)?(?:не\\s+люблю|не\\s+нравится|ненавижу)\\s+(.+)", RegexOption.IGNORE_CASE).find(lower) != null -> {
                val obj = Regex("(?:^|\\s)(?:я\\s+)?(?:не\\s+люблю|не\\s+нравится|ненавижу)\\s+(.+)", RegexOption.IGNORE_CASE).find(lower)!!.groupValues[1]
                put("preference", "preference:" + stem(obj), "Не любит $obj")
            }
            Regex("(?:^|\\s)(?:я\\s+)?(?:очень\\s+)?(?:люблю|нравится|предпочитаю|обожаю)\\s+(.+)", RegexOption.IGNORE_CASE).find(lower) != null -> {
                val obj = Regex("(?:^|\\s)(?:я\\s+)?(?:очень\\s+)?(?:люблю|нравится|предпочитаю|обожаю)\\s+(.+)", RegexOption.IGNORE_CASE).find(lower)!!.groupValues[1]
                put("preference", "preference:" + stem(obj), "Любит $obj")
            }
            lower.startsWith("у меня ") || lower.contains(" у меня ") -> {
                val obj = lower.substringAfter("у меня ").trim()
                if (obj.length >= 2) {
                    put("possession", "possession:" + stem(obj), "У пользователя $obj")
                    if (Regex("(ноутбук|компьютер|телефон|планшет|машин|автомобил|велосипед|камер)").containsMatchIn(obj)) {
                        key = "device:" + stem(obj)
                    }
                }
            }
            lower.startsWith("я работаю") || lower.startsWith("я учусь") -> {
                put("profile", "profile:occupation", s)
            }
            lower.startsWith("меня зовут") -> {
                put("profile", "profile:name", s)
            }
            lower.startsWith("я живу") || lower.startsWith("я родился") -> {
                put("profile", "profile:location", s)
                sensitivity = MemorySensitivity.ADDRESS
            }
            Regex("(?:^|\\s)(?:я\\s+)?(?:хочу|планирую|собираюсь|мечтаю)\\s+(.+)", RegexOption.IGNORE_CASE).containsMatchIn(lower) -> {
                val obj = lower.substringAfterAny("хочу ", lower.substringAfterAny("планирую ", lower.substringAfterAny("собираюсь ", lower.substringAfter("мечтаю "))))
                if (obj.isNotBlank()) {
                    put("goal", "goal:" + stem(obj), "Цель: $obj")
                    origin = MemoryOrigin.TEMPORARY_INTENT
                }
            }
            Regex("(?:^|\\s)(?:я\\s+)?(?:решил|решила|выбрал|выбрала)\\s+(.+)", RegexOption.IGNORE_CASE).containsMatchIn(lower) -> {
                val obj = lower.substringAfterAny("решил ", lower.substringAfterAny("решила ", lower.substringAfterAny("выбрал ", lower.substringAfter("выбрала "))))
                if (obj.isNotBlank()) put("decision", "decision:" + stem(obj), s)
            }
            Regex("(?:^|\\s)(?:мой|наш)\\s+проект\\s+(.+)", RegexOption.IGNORE_CASE).containsMatchIn(lower) ||
                Regex("(?:^|\\s)(?:я\\s+)?(?:собираю|делаю|строю)\\s+(.+)", RegexOption.IGNORE_CASE).containsMatchIn(lower) -> {
                val obj = lower.substringAfter("проект ", lower.substringAfter("собираю ", lower.substringAfter("делаю ", lower.substringAfter("строю ", lower))))
                if (obj.isNotBlank()) put("project", "project:" + stem(obj), s)
            }
            lower.contains("на самом деле") || lower.contains("исправь") || lower.contains("неверно") || lower.contains("ошибся") -> {
                put("correction", "correction:" + stem(lower), s)
                confidence = 0.9f
            }
        }
        if (type == null || key == null) return null
        val finalType = type!!
        val finalKey = key!!

        if (Regex("(сегодня|вчера|на этой неделе|сейчас|в данный момент)").containsMatchIn(lower) &&
            type in setOf("preference", "possession", "device")) {
            temporary = true
            origin = MemoryOrigin.TEMPORARY_INTENT
            confidence = 0.55f
        }
        if (health.containsMatchIn(lower)) { sensitivity = MemorySensitivity.HEALTH; confidence = minOf(confidence, 0.7f) }
        if (finance.containsMatchIn(lower)) sensitivity = MemorySensitivity.FINANCIAL
        if (address.containsMatchIn(lower)) sensitivity = MemorySensitivity.ADDRESS
        if (minor.containsMatchIn(lower)) sensitivity = MemorySensitivity.MINOR
        if (thirdParty.containsMatchIn(lower)) sensitivity = MemorySensitivity.THIRD_PARTY

        val canonical = content ?: s
        val id = "cand_" + hash("$userId|$key|$canonical|${now / 60_000}")
        val sourceId = "src_conv_" + conversationId
        return MemoryCandidate(
            id = id, space = "personal", ownerUserId = userId, type = finalType, recordKey = finalKey,
            content = canonical.take(300), structured = null,
            confidence = confidence, salience = if (finalType == "preference") 0.8f else 0.6f,
            sensitivity = sensitivity, origin = origin, sourceId = sourceId, createdAt = now,
        )
    }

    private fun stem(text: String): String {
        val words = Regex("[а-яёa-z0-9]{2,}").findAll(text.lowercase().replace('ё', 'е')).map { it.value }.toList()
        return words.take(6).joinToString("-") { if (it.length > 5) it.take(5) else it }
    }

    private fun String.substringAfterAny(vararg delimiters: String): String {
        for (d in delimiters) {
            val i = indexOf(d)
            if (i >= 0) return substring(i + d.length).trim()
        }
        return ""
    }

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
}
