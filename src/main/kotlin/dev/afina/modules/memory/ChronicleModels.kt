package dev.afina.modules.memory

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

@Serializable
enum class ChronicleAuthor { OWNER, ASSISTANT, TOOL, SYSTEM }

@Serializable
enum class OpinionStance { SUPPORT, OPPOSE, ALTERNATIVE }

@Serializable
enum class DiaryKind(val wire: String) {
    MY_STORY("my_story"),
    AFINA_DIARY("afina_diary");

    companion object {
        fun from(value: String?): DiaryKind? = entries.firstOrNull { it.wire == value }
    }
}

@Serializable
data class ChronicleEvent(
    val id: String,
    val kind: String,
    val title: String,
    val content: String,
    val author: ChronicleAuthor,
    val origin: String = "user_stated",
    val eventAt: Long,
    val toldAt: Long,
    val validFrom: Long? = eventAt,
    val validTo: Long? = null,
    val localDate: String,
    val timezone: String,
    val projectId: String? = null,
    val conversationId: String? = null,
    val sourceMessageId: String? = null,
    val sourceRef: String? = null,
    val sourceId: String? = null,
    val sensitivity: String = "NORMAL",
    val confidence: Float = 0.8f,
    val salience: Float = 0.5f,
    val adviceAllowed: Boolean = true,
    val proactiveAllowed: Boolean = true,
    val pinned: Boolean = false,
    val status: String = "active",
    val contentHash: String = "",
    val dedupKey: String? = null,
    val createdAt: Long = toldAt,
    val updatedAt: Long = toldAt,
    val revisions: List<EventRevision> = emptyList(),
)

@Serializable
data class EventRevision(
    val content: String,
    val eventAt: Long,
    val reason: String,
    val status: String = "erroneous",
    val replacedAt: Long,
)

@Serializable
data class EventMention(
    val id: String,
    val canonicalEventId: String,
    val kind: String,
    val content: String,
    val author: ChronicleAuthor = ChronicleAuthor.OWNER,
    val conversationId: String? = null,
    val sourceMessageId: String? = null,
    val createdAt: Long,
)

@Serializable
data class DecisionRecord(
    val id: String,
    val title: String,
    val chosenOption: String,
    val alternatives: List<String> = emptyList(),
    val arguments: List<String> = emptyList(),
    val conditionsToRevise: String = "",
    val verification: String = "",
    val status: String = "chosen",
    val decidedAt: Long,
    val toldAt: Long = decidedAt,
    val projectId: String? = null,
    val sourceEventId: String? = null,
    val createdAt: Long = toldAt,
    val updatedAt: Long = toldAt,
)

@Serializable
data class ExperienceRecord(
    val id: String,
    val kind: String,
    val topic: String,
    val content: String,
    /** proposed, accepted, declined, attempted, completed, superseded */
    val state: String = "proposed",
    /** pending, succeeded, failed, mixed, unknown, not_attempted */
    val outcome: String = "pending",
    /** unverified, owner_reported, tool_verified */
    val verification: String = "unverified",
    val proposedAt: Long,
    val respondedAt: Long? = null,
    val resultAt: Long? = null,
    val projectId: String? = null,
    val sourceEventId: String? = null,
    val parentId: String? = null,
    val createdAt: Long = proposedAt,
    val updatedAt: Long = proposedAt,
)

@Serializable
data class OpinionEvidence(
    val eventId: String,
    val stance: OpinionStance,
    val note: String = "",
    val verified: Boolean = true,
    val createdAt: Long,
)

@Serializable
data class OpinionResponse(
    val id: String,
    val kind: String,
    val content: String,
    val createdAt: Long,
)

@Serializable
data class OpinionRecord(
    val id: String,
    val topicKey: String,
    val question: String,
    val statement: String,
    val requestedStatement: String = "",
    val scope: String = "",
    /** insufficient, hypothesis, supported, disputed, revised, retracted */
    val status: String = "insufficient",
    val boundaryNote: String = "",
    val ownerPosition: String = "",
    val changeCondition: String = "",
    val version: Int = 1,
    val active: Boolean = true,
    val previousId: String? = null,
    val revisionReason: String = "",
    val supportCount: Int = 0,
    val opposeCount: Int = 0,
    val alternativeCount: Int = 0,
    val evidence: List<OpinionEvidence> = emptyList(),
    val responses: List<OpinionResponse> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long = createdAt,
)

@Serializable
data class DiaryEntry(
    val id: String,
    val kind: DiaryKind,
    val localDate: String,
    val timezone: String,
    val title: String,
    val content: String,
    val hidden: Boolean = false,
    val userAdditions: String = "",
    val version: Int = 1,
    val generatedAt: Long,
    val updatedAt: Long = generatedAt,
    val sourceFingerprint: String = "",
    val linkedEventIds: List<String> = emptyList(),
)

@Serializable
data class SourceGap(
    val from: Long,
    val to: Long,
    val reason: String,
)

@Serializable
data class SourceCoverage(
    val sourceKind: String,
    val sourceRef: String,
    val firstAt: Long? = null,
    val lastAt: Long? = null,
    val lastSuccessAt: Long? = null,
    val cursorMessageId: String? = null,
    val lastError: String = "",
    val gaps: List<SourceGap> = emptyList(),
)

@Serializable
data class ChronicleExclusion(
    val id: String,
    val scope: String,
    val target: String,
    val effects: List<String>,
    val reason: String = "",
    val createdAt: Long,
)

@Serializable
data class ChronicleTombstone(
    val sourceMessageId: String? = null,
    val contentHash: String,
    val reason: String,
    val createdAt: Long,
)

@Serializable
data class ChroniclePreference(
    val key: String,
    val value: String,
    val updatedAt: Long,
)

@Serializable
data class RevisionLogEntry(
    val id: String,
    val targetType: String,
    val targetId: String,
    val reason: String,
    val previousJson: String,
    val createdAt: Long,
)

@Serializable
data class ChronicleState(
    val schema: Int = 1,
    val events: MutableList<ChronicleEvent> = mutableListOf(),
    val mentions: MutableList<EventMention> = mutableListOf(),
    val decisions: MutableList<DecisionRecord> = mutableListOf(),
    val experiences: MutableList<ExperienceRecord> = mutableListOf(),
    val opinions: MutableList<OpinionRecord> = mutableListOf(),
    val diaries: MutableList<DiaryEntry> = mutableListOf(),
    val exclusions: MutableList<ChronicleExclusion> = mutableListOf(),
    val coverage: MutableList<SourceCoverage> = mutableListOf(),
    val preferences: MutableList<ChroniclePreference> = mutableListOf(),
    val tombstones: MutableList<ChronicleTombstone> = mutableListOf(),
    val revisions: MutableList<RevisionLogEntry> = mutableListOf(),
    var updatedAt: Long = 0L,
)

/** Input request for appending one timeline record. */
data class EventInput(
    val kind: String,
    val title: String,
    val content: String,
    val author: ChronicleAuthor,
    val eventAt: Long,
    val toldAt: Long = eventAt,
    val origin: String = "user_stated",
    val localDate: String? = null,
    val timezone: String? = null,
    val projectId: String? = null,
    val conversationId: String? = null,
    val sourceMessageId: String? = null,
    val sourceRef: String? = null,
    val sourceId: String? = null,
    val sensitivity: String = "NORMAL",
    val confidence: Float = 0.8f,
    val salience: Float = 0.5f,
    val adviceAllowed: Boolean = true,
    val proactiveAllowed: Boolean = true,
    val validFrom: Long? = eventAt,
    val validTo: Long? = null,
    val supersedesEventId: String? = null,
    val dedupKey: String? = null,
    val retellsEventId: String? = null,
    val mentionKind: String = "retelling",
)

data class OpinionAssessment(
    val status: String,
    val statement: String,
    val boundaryNote: String,
    val supportCount: Int,
    val opposeCount: Int,
    val alternativeCount: Int,
)

data class PeriodRange(val start: LocalDate, val end: LocalDate) // inclusive dates

object ChronicleDates {
    fun localDate(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    fun dateKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        localDate(epochMs, zone).toString()

    fun startOfDay(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        date.atStartOfDay(zone).toInstant().toEpochMilli()

    fun endOfDayExclusive(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun evening(date: LocalDate, zone: ZoneId = ZoneId.systemDefault(), hour: Int = 21): Long =
        date.atTime(hour.coerceIn(0, 23), 0).atZone(zone).toInstant().toEpochMilli()

    fun period(scope: String, anchor: LocalDate): PeriodRange = when (scope.lowercase()) {
        "day" -> PeriodRange(anchor, anchor)
        "week" -> {
            val monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            PeriodRange(monday, monday.plusDays(6))
        }
        "month" -> PeriodRange(anchor.withDayOfMonth(1), anchor.withDayOfMonth(anchor.lengthOfMonth()))
        "year" -> PeriodRange(anchor.withDayOfYear(1), anchor.withDayOfYear(anchor.lengthOfYear()))
        else -> PeriodRange(anchor, anchor)
    }

    fun dates(range: PeriodRange): List<LocalDate> =
        generateSequence(range.start) { it.plusDays(1) }.takeWhile { !it.isAfter(range.end) }.toList()
}

object ChronicleHashing {
    fun sha(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun contentKey(content: String): String =
        sha(content.lowercase().replace('ё', 'е').replace(Regex("[^а-яa-z0-9]+"), " ").trim())

    fun normalizeContent(content: String): String =
        content.lowercase().replace('ё', 'е').replace(Regex("[^а-яa-z0-9]+"), " ").trim()
}

/**
 * Composes one diary perspective without calling a model: both diaries are
 * extractive over allowed primary events and retain linked episode ids.
 */
object DiaryComposer {
    private val significantOwners = setOf(
        "life_event", "achievement", "meeting", "decision", "preference", "project",
        "unfinished", "episode", "interest", "result", "mistake", "plan", "open_question",
    )
    private val assistantKinds = setOf(
        "proposal", "suggestion", "attempt", "result", "mistake", "revision", "experience", "decision",
    )

    fun myStory(
        events: List<ChronicleEvent>,
        decisions: List<DecisionRecord>,
        experiences: List<ExperienceRecord>,
        date: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<String, String>? {
        val parts = mutableListOf<String>()
        val linked = linkedSetOf<String>()
        val ownerEvents = events.filter { it.author == ChronicleAuthor.OWNER && it.status == "active" &&
            (it.kind in significantOwners || it.kind == "episode") }
            .sortedBy { it.eventAt }
        for (e in ownerEvents) {
            val quote = e.content.trim().take(240)
            if (quote.isNotBlank()) {
                parts += "Ты рассказал: «$quote»"
                linked += e.id
            }
        }
        for (d in decisions.sortedBy { it.decidedAt }) {
            if (ChronicleDates.localDate(d.decidedAt, zone).toString() != date) continue
            parts += "Решение: ${d.chosenOption.ifBlank { d.title }}${d.conditionsToRevise.takeIf { it.isNotBlank() }?.let { " (пересмотреть, если: $it)" } ?: ""}"
            d.sourceEventId?.let { linked += it }
        }
        for (x in experiences.sortedBy { it.resultAt ?: it.respondedAt ?: it.proposedAt }) {
            when {
                x.state == "declined" -> {
                    val whenDay = ChronicleDates.localDate(x.respondedAt ?: x.resultAt ?: x.proposedAt, zone).toString()
                    if (whenDay == date) parts += "Ты отказался от предложения: ${x.topic.ifBlank { x.content }} (совет не проверялся)"
                }
                x.state == "accepted" -> {
                    val whenDay = ChronicleDates.localDate(x.respondedAt ?: x.proposedAt, zone).toString()
                    if (whenDay == date) parts += "Ты согласился попробовать: ${x.topic.ifBlank { x.content }}"
                }
                x.state == "completed" || x.outcome == "succeeded" || x.outcome == "failed" -> {
                    val whenDay = ChronicleDates.localDate(x.resultAt ?: x.respondedAt ?: x.proposedAt, zone).toString()
                    if (whenDay == date) parts += "Результат: ${x.topic.ifBlank { x.content }} — ${outcomeRu(x.outcome)}"
                }
            }
        }
        if (parts.isEmpty()) return null
        val text = parts.distinct().joinToString("\n")
        return "Моя история · $date" to text
    }

    fun afinaDiary(
        events: List<ChronicleEvent>,
        decisions: List<DecisionRecord>,
        experiences: List<ExperienceRecord>,
        opinions: List<OpinionRecord>,
        date: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<String, String>? {
        val parts = mutableListOf<String>()
        val assistantEvents = events.filter {
            it.author == ChronicleAuthor.ASSISTANT && it.status == "active" && it.kind in assistantKinds
        }.sortedBy { it.eventAt }
        for (e in assistantEvents) {
            parts += "Я сказала: «${e.content.trim().take(240)}»"
        }
        for (x in experiences.sortedBy { it.proposedAt }) {
            val proposedDay = ChronicleDates.localDate(x.proposedAt, zone).toString()
            if (proposedDay == date) {
                parts += when (x.state) {
                    "proposed" -> "Я предложила: ${x.topic.ifBlank { x.content }}"
                    else -> "Я предложила: ${x.topic.ifBlank { x.content }}"
                }
            }
            val response = (x.respondedAt ?: x.resultAt)
            if (response != null && ChronicleDates.localDate(response, zone).toString() == date) {
                when (x.state) {
                    "declined" -> parts += "Ты отказался от моего предложения «${x.topic.ifBlank { x.content }}»; это не проверенный результат и не неудачный эксперимент."
                    "accepted" -> parts += "Ты согласился попробовать «${x.topic.ifBlank { x.content }}»."
                }
            }
            val result = x.resultAt
            if (result != null && ChronicleDates.localDate(result, zone).toString() == date && x.state != "declined") {
                parts += when {
                    x.state == "attempted" -> "Мы попробовали: ${x.topic.ifBlank { x.content }} — результат пока не подтверждён."
                    x.state == "completed" -> "Проверили: ${x.topic.ifBlank { x.content }} — ${outcomeRu(x.outcome)}."
                    else -> ""
                }
            }
        }
        for (o in opinions.filter { it.createdAt > 0 }) {
            val day = ChronicleDates.localDate(o.updatedAt, zone).toString()
            if (day != date) continue
            if (o.revisionReason.isNotBlank() && o.version > 1) {
                parts += "Я пересмотрела оценку «${o.question.take(100)}»: ${o.revisionReason.take(200)}."
            } else if (o.status == "hypothesis" || o.status == "supported") {
                parts += "Я заметила: ${o.statement.take(200)}"
            }
        }
        for (d in decisions.sortedBy { it.decidedAt }) {
            if (ChronicleDates.localDate(d.decidedAt, zone).toString() != date) continue
            if (d.verification.isNotBlank()) parts += "Мы выбрали «${d.chosenOption.take(120)}»; проверка: ${d.verification.take(160)}."
        }
        if (parts.isEmpty()) return null
        val text = parts.distinct().joinToString("\n")
        return "Дневник Афины · $date" to text
    }

    private fun outcomeRu(outcome: String): String = when (outcome) {
        "succeeded" -> "получилось (по словам владельца, если не указано иначе)"
        "failed" -> "не получилось"
        "mixed" -> "результат смешанный"
        "unknown" -> "результат неизвестен"
        else -> "результат не подтверждён"
    }
}

/**
 * Explainable opinion calculation. Only canonical active episodes with the
 * owner's own words or verified results count; retellings, assistant phrases
 * and summaries never become independent evidence.
 */
object OpinionAnalyzer {
    const val STABILITY_THRESHOLD = 3

    fun evaluate(
        question: String,
        requestedStatement: String,
        evidence: List<Pair<ChronicleEvent, OpinionStance>>,
        scope: String = "",
        ownerPosition: String = "",
        changeCondition: String = "",
    ): OpinionAssessment {
        val unique = linkedMapOf<String, Pair<ChronicleEvent, OpinionStance>>()
        for ((event, stance) in evidence) {
            if (event.status != "active" || !event.adviceAllowed) continue
            if (event.author != ChronicleAuthor.OWNER || event.origin == "assistant_inference") continue
            if (event.sensitivity == "SECRET") continue
            if (event.localDate.isBlank() && event.eventAt <= 0) continue
            unique.putIfAbsent(event.id, event to stance)
        }
        val support = unique.values.count { it.second == OpinionStance.SUPPORT }
        val oppose = unique.values.count { it.second == OpinionStance.OPPOSE }
        val alternative = unique.values.count { it.second == OpinionStance.ALTERNATIVE }
        val total = support + oppose + alternative
        val range = scope.takeIf { it.isNotBlank() }?.let { " в рамках: $it" }.orEmpty()
        val condition = changeCondition.ifBlank {
            "Если появится подтверждённый эпизод, который противоречит выводу или объясняет его внешними обстоятельствами."
        }
        val boundaryParts = mutableListOf<String>()
        boundaryParts += "Независимых эпизодов: $total (за: $support, против: $oppose, альтернативное объяснение: $alternative)$range."
        if (ownerPosition.isNotBlank()) boundaryParts += "Позиция владельца: $ownerPosition."
        boundaryParts += "Что изменит вывод: $condition"
        if (total == 0) {
            return OpinionAssessment("insufficient", requestedStatement, boundaryParts.joinToString(" "), 0, 0, 0)
        }
        if (support == 0 && oppose > 0) {
            val stmt = "Я бы поспорила с выводом «$requestedStatement»: против него $oppose подтверждённых ${pluralEpisodes(oppose)}, а в пользу вывода подтверждённых эпизодов нет."
            return OpinionAssessment("disputed", stmt, boundaryParts.joinToString(" "), support, oppose, alternative)
        }
        if (alternative > 0 && alternative >= support) {
            val stmt = if (support == 0) requestedStatement else "Я бы не спешила с выводом «$requestedStatement»: есть альтернативные объяснения тем же случаям."
            return OpinionAssessment("disputed", stmt, boundaryParts.joinToString(" "), support, oppose, alternative)
        }
        if (support >= STABILITY_THRESHOLD && support > oppose) {
            val exceptions = if (oppose > 0) " С учётом исключений: $oppose." else ""
            val stmt = "$requestedStatement (подтверждено независимыми эпизодами: $support из $total).$exceptions"
            return OpinionAssessment("supported", stmt, boundaryParts.joinToString(" "), support, oppose, alternative)
        }
        val stmt = when {
            support == 1 && total == 1 -> "Пока это единичный случай: $requestedStatement. По одному эпизоду рано говорить о закономерности."
            else -> "Пока у меня только $support ${pluralEpisodes(support)} за этот вывод${if (oppose > 0) " и $oppose против" else ""}; рано говорить о закономерности."
        }
        return OpinionAssessment("hypothesis", stmt, boundaryParts.joinToString(" "), support, oppose, alternative)
    }

    private fun pluralEpisodes(n: Int): String {
        val mod10 = n % 10
        val mod100 = n % 100
        return when {
            mod10 == 1 && mod100 != 11 -> "пример"
            mod10 in 2..4 && mod100 !in 12..14 -> "примера"
            else -> "примеров"
        }
    }
}
