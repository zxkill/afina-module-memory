package dev.afina.modules.memory

import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

interface ChronicleStateStore {
    fun load(userId: String): ChronicleState
    fun save(userId: String, state: ChronicleState)
}

data class EventWriteResult(
    val event: ChronicleEvent?,
    val created: Boolean,
    val mentionId: String? = null,
    val reason: String = "",
)

data class TimelineResult(
    val events: List<ChronicleEvent>,
    val coverage: List<SourceCoverage>,
    val gaps: List<SourceGap>,
)

data class DiaryDayResult(
    val date: String,
    val entries: List<DiaryEntry>,
    val hiddenEntries: List<DiaryEntry> = emptyList(),
    val hasCoverage: Boolean = false,
)

data class ReviewDay(
    val date: String,
    val entries: List<DiaryEntry>,
    val linkedEventIds: List<String>,
)

data class ReviewResult(
    val scope: String,
    val start: String,
    val end: String,
    val days: List<ReviewDay>,
    val text: String,
    val status: String, // ok, empty, gap
    val gaps: List<SourceGap>,
    val coverage: List<SourceCoverage>,
)

data class OpinionView(
    val opinion: OpinionRecord,
    val evidenceEvents: List<Pair<ChronicleEvent, OpinionStance>>,
    val history: List<OpinionRecord>,
    val shortText: String,
    val explanation: String,
)

data class SearchHit(
    val type: String,
    val id: String,
    val date: String,
    val title: String,
    val snippet: String,
    val score: Double,
    val sourceRef: String? = null,
)

data class ChronicleContextResult(
    val text: String,
    val includedIds: List<String>,
    val excluded: List<String>,
)

data class ForgettingResult(
    val removedEvent: Boolean,
    val removedMentions: Int,
    val removedDiaryFragments: Int,
    val affectedOpinions: List<String>,
    val deletedRecordIds: List<String> = emptyList(),
)

/**
 * Pure chronicle domain service over one encrypted per-user state document.
 * It is independent of Android so all time, dedup, diary, opinion and privacy
 * rules can be verified with local JVM tests; EntryPoint plugs in the SQLite
 * state store and the existing module repository/policies.
 */
class ChronicleService(
    private val store: ChronicleStateStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val policy: (userId: String, space: String, category: String) -> Triple<Boolean, Boolean, Boolean> =
        { _, _, _ -> Triple(true, true, true) },
    private val cloudSourceAllowed: (userId: String, sourceKind: String, sourceRef: String?) -> Boolean =
        { _, _, _ -> true },
    private val jobSink: (key: String, type: String, userId: String, conversationId: String?, scheduledAt: Long, priority: Int, payload: String) -> String? =
        { _, _, _, _, _, _, _ -> null },
    private val legacyConversationOptOut: (conversationId: String) -> Boolean = { false },
    private val onConversationExcluded: (userId: String, conversationId: String) -> Unit = { _, _ -> },
    private val recordLinkDeleter: (userId: String, eventId: String) -> List<String> = { _, _ -> emptyList() },
    private val gapThresholdMs: Long = 6L * 3600_000L,
) {
    companion object {
        const val EX_NO_STORE = "no_store"
        const val EX_NO_ADVICE = "no_advice"
        const val EX_NO_PROACTIVE = "no_proactive"
        const val EX_NO_CLOUD = "no_cloud"
        const val EX_NO_DIARY = "no_diary"
        const val EX_CONVERSATION = "conversation"
        const val EX_EVENT = "event"
        const val EX_PROJECT = "project"
        const val EX_TOPIC = "topic"
        const val EX_SOURCE = "source"
    }

    // ------------------------------------------------------------------ utils

    private fun newId(prefix: String): String = prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(16)
    private fun now(): Long = clock()
    private fun today(): LocalDate = ChronicleDates.localDate(now(), zone())

    private fun hasExclusion(
        state: ChronicleState,
        userId: String,
        scope: String,
        target: String,
        effect: String,
    ): Boolean = state.exclusions.any {
        it.scope == scope && it.target == target && effect in it.effects
    }

    private fun allEventsForUser(state: ChronicleState): List<ChronicleEvent> = state.events.toList()

    private fun eventBlockedForState(state: ChronicleState, event: ChronicleEvent, effect: String): Boolean {
        if (event.status == "deleted") return true
        if (hasExclusion(state, "", EX_EVENT, event.id, effect)) return true
        event.conversationId?.let { if (hasExclusion(state, "", EX_CONVERSATION, it, effect)) return true }
        event.projectId?.let { if (hasExclusion(state, "", EX_PROJECT, it, effect)) return true }
        if (event.kind.isNotBlank() && hasExclusion(state, "", EX_TOPIC, event.kind, effect)) return true
        event.sourceRef?.let { if (hasExclusion(state, "", EX_SOURCE, it, effect)) return true }
        return false
    }

    private fun eventAllowedForAdvice(state: ChronicleState, event: ChronicleEvent): Boolean =
        event.adviceAllowed && !eventBlockedForState(state, event, EX_NO_ADVICE) &&
            event.author != ChronicleAuthor.ASSISTANT && event.origin != "assistant_inference" &&
            event.status == "active" && event.sensitivity != "SECRET"

    private fun eventAllowedForDiary(state: ChronicleState, event: ChronicleEvent, kind: DiaryKind): Boolean =
        event.status == "active" && !eventBlockedForState(state, event, EX_NO_STORE) &&
            !eventBlockedForState(state, event, EX_NO_DIARY) &&
            !(kind == DiaryKind.MY_STORY && event.author == ChronicleAuthor.SYSTEM)

    private fun eventCloudSafe(state: ChronicleState, userId: String, event: ChronicleEvent): Boolean {
        if (event.sensitivity != "NORMAL") return false
        if (eventBlockedForState(state, event, EX_NO_CLOUD)) return false
        if (policy(userId, "personal", "NORMAL").second != true) return false
        if (!cloudSourceAllowed(userId, event.sourceRef?.substringBefore(':') ?: "conversation", event.sourceRef)) return false
        return true
    }

    private fun eventContextAllowed(state: ChronicleState, userId: String, event: ChronicleEvent, purpose: String): Boolean {
        if (event.status != "active" || event.sensitivity == "SECRET") return false
        if (eventBlockedForState(state, event, EX_NO_STORE)) return false
        if (eventBlockedForState(state, event, EX_NO_ADVICE)) return false
        if (event.author == ChronicleAuthor.ASSISTANT || event.origin == "assistant_inference") return false
        if (purpose == "cloud") {
            if (!eventCloudSafe(state, userId, event)) return false
            val cat = policy(userId, "personal", event.sensitivity)
            if (!cat.first || !cat.second) return false
        } else {
            val cat = policy(userId, "personal", event.sensitivity)
            if (!cat.first) return false
        }
        return true
    }

    private fun isTombstoned(state: ChronicleState, sourceMessageId: String?, contentHash: String): Boolean {
        if (state.tombstones.any { it.sourceMessageId != null && it.sourceMessageId == sourceMessageId }) return true
        return state.tombstones.any { it.contentHash == contentHash }
    }

    private fun findCanonicalEvent(state: ChronicleState, id: String?): ChronicleEvent? {
        if (id.isNullOrBlank()) return null
        state.events.firstOrNull { it.id == id }?.let { return it }
        val mention = state.mentions.firstOrNull { it.id == id } ?: return null
        return state.events.firstOrNull { it.id == mention.canonicalEventId }
    }

    private fun resolveCanonicalId(state: ChronicleState, id: String): String? {
        if (state.events.any { it.id == id }) return id
        return state.mentions.firstOrNull { it.id == id }?.canonicalEventId
    }

    private fun addRevision(state: ChronicleState, type: String, id: String, reason: String, previous: Any) {
        state.revisions += RevisionLogEntry(
            id = newId("revlog"), targetType = type, targetId = id, reason = reason,
            previousJson = previous.toString(), createdAt = now(),
        )
    }

    private fun scheduleDiary(state: ChronicleState, userId: String, date: LocalDate, now: Long) {
        for (kind in DiaryKind.entries) {
            val key = "diary_paused:${kind.wire}"
            if (pref(state, key) == "1") continue
            val fp = diaryFingerprint(state, userId, date.toString(), kind)
            val evening = ChronicleDates.evening(date, zone())
            val scheduled = if (now >= evening) now + 500 else evening
            val payload = """{"date":"${date}","kind":"${kind.wire}","fingerprint":"$fp"}"""
            jobSink("diary:$userId:${kind.wire}:$date:$fp", "memory.diary", userId, null, scheduled, 7, payload)
        }
    }

    private fun pref(state: ChronicleState, key: String): String? =
        state.preferences.firstOrNull { it.key == key }?.value

    private fun setPref(state: ChronicleState, key: String, value: String) {
        state.preferences.removeAll { it.key == key }
        state.preferences += ChroniclePreference(key, value, now())
    }

    private fun diaryFingerprint(state: ChronicleState, userId: String, date: String, kind: DiaryKind): String {
        val events = state.events.filter { it.localDate == date && eventAllowedForDiary(state, it, kind) }
            .sortedBy { it.id }.joinToString("|") { "${it.id}:${it.updatedAt}:${it.content.hashCode()}" }
        val decisions = state.decisions.filter { ChronicleDates.localDate(it.decidedAt, zone()).toString() == date }
            .sortedBy { it.id }.joinToString("|") { "${it.id}:${it.updatedAt}" }
        val experiences = state.experiences.filter {
            ChronicleDates.localDate(it.resultAt ?: it.respondedAt ?: it.proposedAt, zone()).toString() == date ||
                ChronicleDates.localDate(it.proposedAt, zone()).toString() == date
        }.sortedBy { it.id }.joinToString("|") { "${it.id}:${it.updatedAt}" }
        val opinions = if (kind == DiaryKind.AFINA_DIARY)
            state.opinions.filter { it.active && ChronicleDates.localDate(it.updatedAt, zone()).toString() == date }
                .sortedBy { it.id }.joinToString("|") { "${it.id}:${it.updatedAt}" }
        else ""
        val hidden = pref(state, diaryHiddenKey(kind, date)) ?: ""
        val additions = state.diaries.firstOrNull { it.kind == kind && it.localDate == date }?.userAdditions.orEmpty()
        return ChronicleHashing.sha("$events##$decisions##$experiences##$opinions##$hidden##$additions")
    }

    private fun diaryHiddenKey(kind: DiaryKind, date: String) = "diary_hidden:${kind.wire}:$date"

    // --------------------------------------------------------------- ingestion

    fun ingestMessage(
        userId: String,
        conversationId: String,
        messageId: String,
        role: String,
        text: String,
        createdAt: Long,
        sourceRef: String = "conversation:$conversationId",
    ): EventWriteResult {
        val state = store.load(userId)
        if (hasExclusion(state, userId, EX_CONVERSATION, conversationId, EX_NO_STORE) ||
            legacyConversationOptOut(conversationId)) {
            return EventWriteResult(null, false, reason = "conversation_optout")
        }
        if (text.isBlank()) return EventWriteResult(null, false, reason = "empty")
        if (state.events.any { it.sourceMessageId == messageId } ||
            state.mentions.any { it.sourceMessageId == messageId }) {
            return EventWriteResult(null, false, reason = "duplicate_message")
        }
        val author = when (role.lowercase()) {
            "user" -> ChronicleAuthor.OWNER
            "assistant" -> ChronicleAuthor.ASSISTANT
            "tool" -> ChronicleAuthor.TOOL
            else -> ChronicleAuthor.SYSTEM
        }
        val t = if (createdAt > 0) createdAt else now()
        val date = ChronicleDates.localDate(t, zone())
        val kind = classifyKind(text, author)
        val input = EventInput(
            kind = kind, title = titleFor(kind, text), content = text.trim(),
            author = author, eventAt = t, toldAt = t,
            origin = if (author == ChronicleAuthor.OWNER) "user_stated" else "assistant_message",
            conversationId = conversationId, sourceMessageId = messageId, sourceRef = sourceRef,
            sourceId = if (author == ChronicleAuthor.OWNER) "src_conv_$conversationId" else "src_assistant_$conversationId",
            confidence = if (author == ChronicleAuthor.OWNER) 0.8f else 0.55f,
            salience = if (author == ChronicleAuthor.OWNER) 0.6f else 0.35f,
        )
        val result = appendEvent(state, userId, input, t)
        updateCoverage(state, userId, "conversation", conversationId, t, messageId)
        if (result.created && result.event != null) {
            scheduleDiary(state, userId, date, t)
        }
        store.save(userId, state)
        return result
    }

    private fun classifyKind(text: String, author: ChronicleAuthor): String {
        val lower = text.lowercase().replace('ё', 'е')
        if (author == ChronicleAuthor.ASSISTANT) {
            return when {
                Regex("(предлаг|предлож|давай|можем|стоит попробовать|советую)").containsMatchIn(lower) -> "proposal"
                Regex("(ошиб|исправ|пересмотр|изменила мнение)").containsMatchIn(lower) -> "revision"
                else -> "episode"
            }
        }
        return when {
            Regex("(решил|решила|выбрал|выбрала|договорились)").containsMatchIn(lower) -> "decision"
            Regex("(проект|запустил|завершил|закончил|бросил|вернулся)").containsMatchIn(lower) -> "project"
            Regex("(люблю|нравится|предпочитаю|не люблю|ненавижу)").containsMatchIn(lower) -> "preference"
            Regex("(встреч|событ|случил|произошл|получилось|не получилось)").containsMatchIn(lower) -> "life_event"
            Regex("(хочу выяснить|надо выяснить|осталось выяснить|хочу понять|интересно,|не знаю|вопрос)").containsMatchIn(lower) -> "open_question"
            Regex("(план|хочу|мечтаю|собираюсь|намерен|планирую)").containsMatchIn(lower) -> "plan"
            Regex("(ошиб|исправ|неверно)").containsMatchIn(lower) -> "correction"
            else -> "episode"
        }
    }

    private fun titleFor(kind: String, text: String): String =
        text.trim().replace(Regex("\\s+"), " ").take(90)

    private fun updateCoverage(
        state: ChronicleState,
        userId: String,
        sourceKind: String,
        sourceRef: String,
        at: Long,
        messageId: String?,
    ) {
        val idx = state.coverage.indexOfFirst { it.sourceKind == sourceKind && it.sourceRef == sourceRef }
        val now = now()
        if (idx < 0) {
            state.coverage += SourceCoverage(
                sourceKind = sourceKind, sourceRef = sourceRef, firstAt = at, lastAt = at,
                lastSuccessAt = now, cursorMessageId = messageId,
            )
            return
        }
        val old = state.coverage[idx]
        val gaps = old.gaps.toMutableList()
        val ordered = old.lastAt != null && at > old.lastAt!! + gapThresholdMs
        if (ordered) gaps += SourceGap(old.lastAt!!, at, "message_gap")
        state.coverage[idx] = old.copy(
            firstAt = minOf(old.firstAt ?: at, at),
            lastAt = maxOf(old.lastAt ?: at, at),
            lastSuccessAt = now,
            cursorMessageId = messageId ?: old.cursorMessageId,
            gaps = gaps,
        )
    }

    fun recordSourceGap(userId: String, sourceKind: String, sourceRef: String, from: Long, to: Long, reason: String): Boolean {
        val state = store.load(userId)
        val idx = state.coverage.indexOfFirst { it.sourceKind == sourceKind && it.sourceRef == sourceRef }
        if (idx < 0) {
            state.coverage += SourceCoverage(sourceKind = sourceKind, sourceRef = sourceRef, gaps = listOf(SourceGap(from, to, reason)))
        } else {
            val old = state.coverage[idx]
            state.coverage[idx] = old.copy(gaps = old.gaps + SourceGap(from, to, reason))
        }
        store.save(userId, state)
        return true
    }

    /** Records an episode/decision/proposal/result from any allowed source. */
    fun recordEvent(userId: String, input: EventInput): EventWriteResult {
        val state = store.load(userId)
        val t = now()
        val evAt = if (input.eventAt > 0) input.eventAt else t
        val localZone = zone()
        val date = input.localDate ?: ChronicleDates.localDate(evAt, localZone).toString()
        val contentHash = ChronicleHashing.contentKey(input.content)
        if (input.sourceMessageId != null && hasExclusion(state, userId, EX_CONVERSATION, input.conversationId ?: "", EX_NO_STORE)) {
            return EventWriteResult(null, false, reason = "conversation_optout")
        }
        if (isTombstoned(state, input.sourceMessageId, contentHash)) {
            return EventWriteResult(null, false, reason = "tombstoned")
        }
        if (input.sourceMessageId != null && state.events.any { it.sourceMessageId == input.sourceMessageId }) {
            return EventWriteResult(state.events.first { it.sourceMessageId == input.sourceMessageId }, false, reason = "duplicate_message")
        }
        val dedup = input.dedupKey?.let { "${it}:$contentHash" }
        if (dedup != null) {
            state.events.firstOrNull { it.status != "deleted" && it.contentHash == contentHash &&
                (it.projectId == input.projectId || input.dedupKey.isNullOrBlank()) }?.let {
                return EventWriteResult(it, false, reason = "duplicate_content")
            }
        }
        if (input.retellsEventId != null) {
            val canonical = findCanonicalEvent(state, input.retellsEventId)
                ?: return EventWriteResult(null, false, reason = "canonical_event_missing")
            val existingMention = input.sourceMessageId?.let { mid -> state.mentions.firstOrNull { it.sourceMessageId == mid } }
            if (existingMention != null) {
                return EventWriteResult(canonical, false, mentionId = existingMention.id, reason = "duplicate_mention")
            }
            val mention = EventMention(
                id = newId("men"), canonicalEventId = canonical.id, kind = input.mentionKind,
                content = input.content, author = input.author, conversationId = input.conversationId,
                sourceMessageId = input.sourceMessageId, createdAt = t,
            )
            state.mentions += mention
            state.updatedAt = t
            store.save(userId, state)
            return EventWriteResult(canonical, false, mentionId = mention.id, reason = "retelling_linked")
        }
        val result = appendEvent(state, userId, input.copy(localDate = date, timezone = input.timezone ?: localZone.id), t)
        if (result.created && result.event != null) scheduleDiary(state, userId, LocalDate.parse(date), t)
        store.save(userId, state)
        return result
    }

    private fun appendEvent(
        state: ChronicleState,
        userId: String,
        input: EventInput,
        t: Long,
    ): EventWriteResult {
        val evAt = if (input.eventAt > 0) input.eventAt else t
        val localZone = zone()
        val date = input.localDate ?: ChronicleDates.localDate(evAt, localZone).toString()
        val contentHash = ChronicleHashing.contentKey(input.content)
        if (isTombstoned(state, input.sourceMessageId, contentHash)) {
            return EventWriteResult(null, false, reason = "tombstoned")
        }
        val existing = input.sourceMessageId?.let { mid -> state.events.firstOrNull { it.sourceMessageId == mid } }
            ?: state.events.firstOrNull { input.dedupKey != null && it.status != "deleted" && it.dedupKey == input.dedupKey }
        if (existing != null) return EventWriteResult(existing, false, reason = "duplicate")
        val validFrom = input.validFrom ?: evAt
        val event = ChronicleEvent(
            id = newId("evt"), kind = input.kind, title = input.title.ifBlank { titleFor(input.kind, input.content) },
            content = input.content.trim(), author = input.author, origin = input.origin,
            eventAt = evAt, toldAt = input.toldAt, validFrom = validFrom, validTo = input.validTo,
            localDate = date, timezone = input.timezone ?: localZone.id, projectId = input.projectId,
            conversationId = input.conversationId, sourceMessageId = input.sourceMessageId,
            sourceRef = input.sourceRef, sourceId = input.sourceId, sensitivity = input.sensitivity,
            confidence = input.confidence, salience = input.salience, adviceAllowed = input.adviceAllowed,
            proactiveAllowed = input.proactiveAllowed, status = "active", contentHash = contentHash,
            dedupKey = input.dedupKey, createdAt = t, updatedAt = t,
        )
        if (input.supersedesEventId != null) {
            val oldIdx = state.events.indexOfFirst { it.id == input.supersedesEventId }
            if (oldIdx >= 0) {
                val old = state.events[oldIdx]
                state.events[oldIdx] = old.copy(status = "superseded", validTo = evAt, updatedAt = t)
                addRevision(state, "event", old.id, "superseded_by:${event.id}", old.content)
            }
        }
        state.events += event
        state.updatedAt = t
        return EventWriteResult(event, true)
    }

    fun addMention(userId: String, canonicalEventId: String, kind: String, content: String, sourceMessageId: String? = null, author: ChronicleAuthor = ChronicleAuthor.OWNER): EventMention? {
        val state = store.load(userId)
        val canonical = findCanonicalEvent(state, canonicalEventId) ?: return null
        if (sourceMessageId != null && state.mentions.any { it.sourceMessageId == sourceMessageId }) return null
        val hash = ChronicleHashing.contentKey(content)
        if (isTombstoned(state, sourceMessageId, hash)) return null
        val mention = EventMention(newId("men"), canonical.id, kind, content, author, null, sourceMessageId, now())
        state.mentions += mention
        state.updatedAt = now()
        store.save(userId, state)
        return mention
    }

    // -------------------------------------------------------------- timeline

    fun timeline(
        userId: String,
        from: Long? = null,
        to: Long? = null,
        date: String? = null,
        kind: String? = null,
        projectId: String? = null,
        query: String? = null,
        includeHistorical: Boolean = false,
        includeArchived: Boolean = false,
        limit: Int = 100,
    ): TimelineResult {
        val state = store.load(userId)
        val zoneId = zone()
        val qTokens = query?.let { tokens(it) }.orEmpty()
        val events = state.events.asSequence()
            .filter { ev ->
                if (ev.status == "deleted") return@filter false
                if (!includeArchived && ev.status == "archived") return@filter false
                if (!includeHistorical && ev.status == "superseded") return@filter false
                if (date != null && ev.localDate != date) return@filter false
                if (from != null && ev.eventAt < from) return@filter false
                if (to != null && ev.eventAt >= to) return@filter false
                if (kind != null && ev.kind != kind) return@filter false
                if (projectId != null && ev.projectId != projectId) return@filter false
                if (hasExclusion(state, userId, EX_CONVERSATION, ev.conversationId ?: "", EX_NO_STORE)) return@filter false
                if (qTokens.isNotEmpty()) {
                    val hay = tokens("${ev.title} ${ev.content} ${ev.kind} ${ev.projectId.orEmpty()}").toSet()
                    if (qTokens.none { it in hay }) return@filter false
                }
                true
            }
            .sortedWith(compareBy<ChronicleEvent> { it.pinned }.reversed().thenByDescending { it.eventAt }.thenBy { it.id })
            .take(limit.coerceIn(1, 500)).toList()
        val coverage = coverageFor(state, from, to, date)
        return TimelineResult(events, state.coverage.toList(), coverage.flatMap { it.gaps })
    }

    private fun coverageFor(state: ChronicleState, from: Long?, to: Long?, date: String?): List<SourceCoverage> {
        val zoneId = zone()
        val start = when {
            date != null -> ChronicleDates.startOfDay(LocalDate.parse(date), zoneId)
            else -> from
        }
        val end = when {
            date != null -> ChronicleDates.endOfDayExclusive(LocalDate.parse(date), zoneId)
            else -> to
        }
        return state.coverage.filter { c ->
            (start == null || (c.lastAt ?: 0) >= start) && (end == null || (c.firstAt ?: Long.MAX_VALUE) < end)
        }.map { c ->
            c.copy(gaps = c.gaps.filter { g ->
                (start == null || g.to >= start) && (end == null || g.from < end)
            })
        }
    }

    fun search(
        userId: String,
        query: String,
        from: Long? = null,
        to: Long? = null,
        kinds: Set<String>? = null,
        includeArchived: Boolean = false,
        limit: Int = 20,
    ): List<SearchHit> {
        val state = store.load(userId)
        val qTokens = tokens(query)
        val zoneId = zone()
        fun inTime(at: Long): Boolean = (from == null || at >= from) && (to == null || at < to)
        fun isVisible(status: String): Boolean =
            status == "active" || (includeArchived && status == "archived")
        fun matchesQuery(hay: List<String>): Boolean =
            qTokens.isEmpty() || qTokens.all { q -> hay.any { it == q || (q.length >= 3 && it.startsWith(q)) } }
        fun score(text: String, at: Long, confidence: Float, salience: Float): Double {
            val hay = tokens(text)
            val lexical = if (qTokens.isEmpty()) 0.0
            else qTokens.count { q -> hay.any { it == q || (q.length >= 3 && it.startsWith(q)) } }.toDouble() / qTokens.size
            val ageDays = ((now() - at).coerceAtLeast(0)) / 86_400_000.0
            val recency = kotlin.math.exp(-ageDays / 120.0)
            val pinned = 0.0
            return lexical * 0.65 + recency * 0.15 + (confidence * 0.6 + salience * 0.4) * 0.2 + pinned
        }
        val hits = mutableListOf<SearchHit>()
        for (ev in state.events) {
            if (!isVisible(ev.status)) continue
            if (!inTime(ev.eventAt)) continue
            if (hasExclusion(state, userId, EX_CONVERSATION, ev.conversationId ?: "", EX_NO_STORE)) continue
            if (kinds != null && "event" !in kinds && ev.kind !in kinds) continue
            val title = ev.title
            val hay = tokens("$title ${ev.content} ${ev.kind} ${ev.projectId.orEmpty()}")
            if (!matchesQuery(hay)) continue
            val score = score("$title ${ev.content}", ev.eventAt, ev.confidence, ev.salience) + if (ev.pinned) 0.1 else 0.0
            hits += SearchHit("event", ev.id, ev.localDate, title, ev.content.take(240), score, ev.sourceRef)
        }
        for (d in state.decisions) {
            if (!inTime(d.decidedAt)) continue
            if (hasExclusion(state, userId, EX_PROJECT, d.projectId ?: "", EX_NO_STORE)) continue
            val hay = tokens("${d.title} ${d.chosenOption} ${d.alternatives.joinToString(" ")} ${d.arguments.joinToString(" ")}")
            if (!matchesQuery(hay)) continue
            hits += SearchHit("decision", d.id, ChronicleDates.localDate(d.decidedAt, zoneId).toString(), d.title,
                "${d.chosenOption} ${d.arguments.joinToString("; ")}".take(240), score("${d.title} ${d.chosenOption}", d.decidedAt, 0.9f, 0.7f))
        }
        for (e in state.experiences) {
            val at = e.resultAt ?: e.respondedAt ?: e.proposedAt
            if (!inTime(at)) continue
            val hay = tokens("${e.kind} ${e.topic} ${e.content} ${e.state} ${e.outcome}")
            if (!matchesQuery(hay)) continue
            hits += SearchHit("experience", e.id, ChronicleDates.localDate(e.proposedAt, zoneId).toString(), e.topic,
                "${e.content} (${e.state}, ${e.outcome}, ${e.verification})".take(240),
                score("${e.topic} ${e.content}", e.proposedAt, 0.8f, 0.6f))
        }
        for (diary in state.diaries) {
            if (diary.hidden || diary.content.isBlank()) continue
            val dayStart = ChronicleDates.startOfDay(LocalDate.parse(diary.localDate), zoneId)
            if (!inTime(dayStart)) continue
            if (kinds != null && "diary" !in kinds && diary.kind.wire !in kinds) continue
            val hay = tokens("${diary.title} ${diary.content} ${diary.userAdditions}")
            if (!matchesQuery(hay)) continue
            hits += SearchHit("diary:${diary.kind.wire}", diary.id, diary.localDate, diary.title,
                diary.content.take(240), score("${diary.title} ${diary.content}", dayStart, 0.7f, 0.5f))
        }
        for (o in state.opinions.filter { it.active && it.status != "retracted" }) {
            if (!inTime(o.updatedAt)) continue
            if (!matchesQuery(tokens("${o.question} ${o.statement} ${o.scope}"))) continue
            val view = opinionView(state, userId, o, "local")
            hits += SearchHit("opinion", o.id, ChronicleDates.localDate(o.updatedAt, zoneId).toString(), o.question,
                view.shortText.take(240), score("${o.question} ${o.statement}", o.updatedAt, 0.7f, 0.6f))
        }
        return hits.sortedByDescending { it.score }.take(limit.coerceIn(1, 100))
    }

    // --------------------------------------------------- decisions/experience

    fun recordDecision(userId: String, title: String, chosenOption: String, alternatives: List<String> = emptyList(),
                       arguments: List<String> = emptyList(), conditionsToRevise: String = "",
                       verification: String = "", projectId: String? = null, sourceEventId: String? = null,
                       decidedAt: Long = now()): DecisionRecord {
        val state = store.load(userId)
        val rec = DecisionRecord(
            id = newId("dec"), title = title.trim(), chosenOption = chosenOption.trim(),
            alternatives = alternatives.map { it.trim() }.filter { it.isNotBlank() },
            arguments = arguments.map { it.trim() }.filter { it.isNotBlank() },
            conditionsToRevise = conditionsToRevise.trim(), verification = verification.trim(),
            status = "chosen", decidedAt = decidedAt, toldAt = now(), projectId = projectId,
            sourceEventId = sourceEventId, createdAt = now(), updatedAt = now(),
        )
        state.decisions += rec
        state.updatedAt = now()
        scheduleDiary(state, userId, ChronicleDates.localDate(decidedAt, zone()), now())
        store.save(userId, state)
        return rec
    }

    fun decisions(userId: String, query: String? = null, projectId: String? = null, limit: Int = 20): List<DecisionRecord> {
        val state = store.load(userId)
        val qTokens = query?.let { tokens(it) }.orEmpty()
        return state.decisions.filter { d ->
            if (projectId != null && d.projectId != projectId) return@filter false
            if (qTokens.isNotEmpty() && qTokens.none { it in tokens("${d.title} ${d.chosenOption} ${d.alternatives.joinToString(" ")} ${d.arguments.joinToString(" ")}") }) return@filter false
            true
        }.sortedByDescending { it.decidedAt }.take(limit.coerceIn(1, 100))
    }

    fun recordExperience(
        userId: String, kind: String, topic: String, content: String,
        state: String = "proposed", outcome: String = "pending", verification: String = "unverified",
        projectId: String? = null, sourceEventId: String? = null, parentId: String? = null,
        proposedAt: Long = now(),
    ): ExperienceRecord {
        val st = store.load(userId)
        val rec = ExperienceRecord(
            id = newId("exp"), kind = kind, topic = topic.trim(), content = content.trim(),
            state = state, outcome = if (state == "declined") "not_attempted" else outcome,
            verification = verification, proposedAt = proposedAt,
            respondedAt = if (state in setOf("accepted", "declined")) clock() else null,
            projectId = projectId, sourceEventId = sourceEventId, parentId = parentId,
            createdAt = now(), updatedAt = now(),
        )
        st.experiences += rec
        st.updatedAt = now()
        scheduleDiary(st, userId, ChronicleDates.localDate(proposedAt, zone()), now())
        store.save(userId, st)
        return rec
    }

    fun respondExperience(userId: String, experienceId: String, accepted: Boolean, text: String = "", at: Long = now()): ExperienceRecord? {
        val state = store.load(userId)
        val idx = state.experiences.indexOfFirst { it.id == experienceId }
        if (idx < 0) return null
        val old = state.experiences[idx]
        val updated = old.copy(
            state = if (accepted) "accepted" else "declined",
            outcome = if (accepted) "pending" else "not_attempted",
            verification = old.verification,
            content = if (text.isNotBlank()) old.content + (if (old.content.isBlank()) "" else "\n") + text.trim() else old.content,
            respondedAt = at, updatedAt = at,
        )
        state.experiences[idx] = updated
        addRevision(state, "experience", old.id, "owner_response:${if (accepted) "accepted" else "declined"}", old.state)
        scheduleDiary(state, userId, ChronicleDates.localDate(at, zone()), at)
        store.save(userId, state)
        return updated
    }

    fun completeExperience(
        userId: String, experienceId: String, state: String, outcome: String,
        verification: String = "owner_reported", note: String = "", resultAt: Long = now(),
    ): ExperienceRecord? {
        val st = store.load(userId)
        val idx = st.experiences.indexOfFirst { it.id == experienceId }
        if (idx < 0) return null
        val old = st.experiences[idx]
        // A declined proposal was never attempted: it must not turn into a failed experiment.
        if (old.state == "declined") return null
        val updated = old.copy(
            state = state, outcome = outcome, verification = verification,
            content = if (note.isNotBlank()) old.content + (if (old.content.isBlank()) "" else "\n") + note.trim() else old.content,
            resultAt = resultAt, updatedAt = resultAt,
        )
        st.experiences[idx] = updated
        addRevision(st, "experience", old.id, "result:$state/$outcome/$verification", "${old.state}/${old.outcome}")
        scheduleDiary(st, userId, ChronicleDates.localDate(resultAt, zone()), resultAt)
        store.save(userId, st)
        return updated
    }

    fun experiences(userId: String, projectId: String? = null, topic: String? = null): List<ExperienceRecord> {
        val st = store.load(userId)
        val q = topic?.let { tokens(it) }.orEmpty()
        return st.experiences.filter {
            (projectId == null || it.projectId == projectId) &&
                (q.isEmpty() || q.any { t -> t in tokens("${it.topic} ${it.content}") })
        }.sortedByDescending { it.resultAt ?: it.respondedAt ?: it.proposedAt }
    }

    // -------------------------------------------------------------- opinions

    fun recordOpinion(
        userId: String, question: String, requestedStatement: String, scope: String = "",
        evidence: List<Pair<String, OpinionStance>>, ownerPosition: String = "",
        changeCondition: String = "", topicKey: String? = null, reason: String = "formed",
        at: Long = now(),
    ): OpinionRecord {
        val state = store.load(userId)
        val rec = createOpinionVersion(state, userId, question, requestedStatement, scope, evidence, ownerPosition,
            changeCondition, topicKey, reason, at, previous = null)
        store.save(userId, state)
        return rec
    }

    private fun createOpinionVersion(
        state: ChronicleState, userId: String, question: String, requestedStatement: String, scope: String,
        evidence: List<Pair<String, OpinionStance>>, ownerPosition: String, changeCondition: String,
        topicKey: String?, reason: String, at: Long, previous: OpinionRecord?,
        responses: List<OpinionResponse> = emptyList(),
    ): OpinionRecord {
        val topic = topicKey?.takeIf { it.isNotBlank() } ?: ChronicleHashing.contentKey(question).take(48)
        val existingActive = previous ?: state.opinions.firstOrNull { it.active && it.topicKey == topic }
        if (existingActive != null) {
            val idx = state.opinions.indexOfFirst { it.id == existingActive.id }
            if (idx >= 0) state.opinions[idx] = state.opinions[idx].copy(active = false, updatedAt = at)
        }
        val resolved = resolveEvidence(state, evidence)
        val analysis = OpinionAnalyzer.evaluate(question, requestedStatement, resolved, scope, ownerPosition, changeCondition)
        val rec = OpinionRecord(
            id = newId("opn"), topicKey = topic, question = question, statement = analysis.statement,
            requestedStatement = requestedStatement.trim(),
            scope = scope, status = analysis.status, boundaryNote = analysis.boundaryNote,
            ownerPosition = ownerPosition, changeCondition = changeCondition, version = (previous?.version ?: existingActive?.version ?: 0) + 1,
            active = true, previousId = previous?.id ?: existingActive?.id,
            revisionReason = reason, supportCount = analysis.supportCount, opposeCount = analysis.opposeCount,
            alternativeCount = analysis.alternativeCount, evidence = resolved.map { (ev, stance) ->
                OpinionEvidence(ev.id, stance, verified = ev.author != ChronicleAuthor.ASSISTANT, createdAt = at)
            }, responses = responses, createdAt = at, updatedAt = at,
        )
        state.opinions += rec
        state.updatedAt = at
        return rec
    }

    private fun resolveEvidence(state: ChronicleState, raw: List<Pair<String, OpinionStance>>): List<Pair<ChronicleEvent, OpinionStance>> {
        val out = linkedMapOf<String, Pair<ChronicleEvent, OpinionStance>>()
        for ((rawId, stance) in raw) {
            val canonicalId = resolveCanonicalId(state, rawId.trim()) ?: continue
            val ev = state.events.firstOrNull { it.id == canonicalId } ?: continue
            if (ev.status != "active") continue
            if (ev.sensitivity == "SECRET") continue
            if (ev.author != ChronicleAuthor.OWNER || ev.origin == "assistant_inference") continue
            out.putIfAbsent(ev.id, ev to stance)
        }
        return out.values.toList()
    }

    private fun rebuildDiariesAfterMutation(userId: String, dates: Set<String>, now: Long) {
        for (date in dates) {
            runCatching { LocalDate.parse(date) }.getOrNull() ?: continue
            buildDiariesForDate(userId, date, now = now)
        }
    }

    fun reviseOpinion(
        userId: String, opinionId: String, evidence: List<Pair<String, OpinionStance>>? = null,
        statement: String? = null, scope: String? = null, ownerPosition: String? = null,
        changeCondition: String? = null, reason: String, at: Long = now(),
    ): OpinionRecord? {
        val state = store.load(userId)
        val old = state.opinions.firstOrNull { it.id == opinionId } ?: return null
        val newEvidence = evidence ?: old.evidence.map { it.eventId to it.stance }
        val rec = createOpinionVersion(
            state, userId, old.question, statement ?: requestedStatementFrom(old), scope ?: old.scope, newEvidence,
            ownerPosition ?: old.ownerPosition, changeCondition ?: old.changeCondition, old.topicKey,
            reason, at, previous = old, responses = old.responses,
        )
        store.save(userId, state)
        return rec
    }

    fun respondOpinion(
        userId: String, opinionId: String, kind: String, content: String, at: Long = now(),
    ): OpinionRecord? {
        val state = store.load(userId)
        val old = state.opinions.firstOrNull { it.id == opinionId } ?: return null
        val response = OpinionResponse(newId("opr"), kind, content.trim(), at)
        val isDisagree = kind == "disagree" || kind == "correct"
        val ownerPos = if (isDisagree && content.isNotBlank()) content.trim() else old.ownerPosition
        val reason = when (kind) {
            "agree" -> "owner_agreed_interpretation"
            "disagree" -> "owner_disagreed_without_new_facts"
            "correct" -> "owner_corrected_facts"
            else -> "owner_response"
        }
        val rec = createOpinionVersion(
            state, userId, old.question, requestedStatementFrom(old), old.scope,
            old.evidence.map { it.eventId to it.stance }, ownerPos, old.changeCondition,
            old.topicKey, reason, at, previous = old, responses = old.responses + response,
        )
        // A disagreement over interpretation must not present the disputed reading as established.
        if (isDisagree && kind == "disagree") {
            val idx = state.opinions.indexOfLast { it.id == rec.id }
            if (idx >= 0) {
                val framed = "По моей оценке: ${old.statement} При этом ты с этим не согласен; я сохраняю твою позицию отдельно и не считаю оценку установленной."
                state.opinions[idx] = state.opinions[idx].copy(status = "disputed", statement = framed,
                    revisionReason = reason, updatedAt = at)
            }
        }
        store.save(userId, state)
        return state.opinions.lastOrNull { it.previousId == old.id } ?: rec
    }

    private fun opinionView(state: ChronicleState, userId: String, opinion: OpinionRecord, purpose: String): OpinionView {
        val allowed = mutableListOf<Pair<ChronicleEvent, OpinionStance>>()
        val excluded = mutableListOf<String>()
        for (evRef in opinion.evidence) {
            val ev = state.events.firstOrNull { it.id == evRef.eventId && it.status == "active" }
            if (ev == null) { excluded += "missing:${evRef.eventId}"; continue }
            if (!eventAllowedForAdvice(state, ev)) { excluded += "advice_blocked:${ev.id}"; continue }
            if (purpose == "cloud" && !eventCloudSafe(state, userId, ev)) { excluded += "cloud_blocked:${ev.id}"; continue }
            allowed += ev to evRef.stance
        }
        val analysis = OpinionAnalyzer.evaluate(opinion.question,
            if (excluded.isNotEmpty()) "Вывод по доступным подтверждённым основаниям" else requestedStatementFrom(opinion),
            allowed, opinion.scope,
            if (purpose == "cloud" && excluded.isNotEmpty()) "" else opinion.ownerPosition,
            if (purpose == "cloud" && excluded.isNotEmpty()) "" else opinion.changeCondition)
        val retainedDispute = opinion.revisionReason == "owner_disagreed_without_new_facts" && opinion.status == "disputed"
        val retainedRetraction = opinion.status == "retracted"
        val policyPartial = excluded.isNotEmpty()
        val view = opinion.copy(
            statement = when {
                policyPartial && retainedDispute ->
                    "Оценка спорная: ${analysis.statement} Ты с этим не согласен; часть оснований исключена политикой."
                policyPartial && retainedRetraction ->
                    "Вывод пересмотрен: подтверждённых оснований в этом режиме недостаточно."
                policyPartial -> analysis.statement
                retainedDispute -> opinion.statement
                retainedRetraction && opinion.statement.isNotBlank() -> opinion.statement
                else -> analysis.statement
            },
            status = when {
                retainedDispute -> "disputed"
                retainedRetraction -> "retracted"
                else -> analysis.status
            },
            ownerPosition = if (purpose == "cloud" && policyPartial) "" else opinion.ownerPosition,
            changeCondition = if (purpose == "cloud" && policyPartial) "" else opinion.changeCondition,
            revisionReason = if (purpose == "cloud" && policyPartial) "" else opinion.revisionReason,
            requestedStatement = if (policyPartial) "" else opinion.requestedStatement,
            boundaryNote = analysis.boundaryNote + if (excluded.isNotEmpty()) " Часть оснований исключена политикой: ${excluded.size}." else "",
            supportCount = analysis.supportCount, opposeCount = analysis.opposeCount, alternativeCount = analysis.alternativeCount,
        )
        val history = state.opinions.filter { it.topicKey == opinion.topicKey && it.id != opinion.id }
            .sortedBy { it.version }
            .map { old ->
                if (purpose == "cloud") old.copy(
                    statement = "Версия ${old.version}: формулировка и основания доступны локально.",
                    requestedStatement = "", ownerPosition = "", changeCondition = "", revisionReason = "",
                ) else old
            }
        val counts = "за: ${view.supportCount}, против: ${view.opposeCount}, альтернатив: ${view.alternativeCount}"
        val episodes = allowed.joinToString("\n") { (ev, stance) ->
            "— ${ev.localDate}: [${stance.name.lowercase()}] ${ev.title} (${ev.author.name.lowercase()}, id=${ev.id})"
        }.ifBlank { "— подтверждённых эпизодов нет" }
        val explain = buildString {
            append(view.statement).append("\n")
            append("Границы: ").append(view.boundaryNote).append("\n")
            append("Основания (").append(counts).append("):\n").append(episodes).append("\n")
            if (view.ownerPosition.isNotBlank()) append("Позиция владельца: ").append(view.ownerPosition).append("\n")
            append("Что изменит мнение: ").append(view.changeCondition.ifBlank { "новые подтверждённые данные или исправление обстоятельств" })
            if (view.revisionReason.isNotBlank() && view.version > 1) append("\nПричина пересмотра: ").append(view.revisionReason)
        }
        return OpinionView(view, allowed, history, view.statement, explain)
    }

    private fun requestedStatementFrom(opinion: OpinionRecord): String {
        if (opinion.requestedStatement.isNotBlank()) return opinion.requestedStatement
        // Remove generated prefix/counters from legacy records without a stored request.
        val s = opinion.statement
        val prefix = "Я бы не спешила с выводом «"
        if (s.startsWith(prefix)) {
            val end = s.indexOf("»:")
            if (end > prefix.length) return s.substring(prefix.length, end)
        }
        val marker = " (подтверждено независимыми"
        if (s.contains(marker)) return s.substringBefore(marker)
        return s
    }

    fun opinion(userId: String, idOrQuery: String, purpose: String = "local", includeHistory: Boolean = true): OpinionView? {
        val state = store.load(userId)
        val active = state.opinions.filter { it.active }
        val byId = active.firstOrNull { it.id == idOrQuery }
            ?: state.opinions.firstOrNull { it.id == idOrQuery }?.let { old ->
                active.firstOrNull { it.topicKey == old.topicKey }
            }
        val opinion = byId
            ?: active.firstOrNull { ChronicleHashing.contentKey(it.question).contains(ChronicleHashing.normalizeContent(idOrQuery)) ||
                ChronicleHashing.normalizeContent(it.question).contains(ChronicleHashing.normalizeContent(idOrQuery)) }
            ?: return null
        val view = opinionView(state, userId, opinion, purpose)
        return if (includeHistory) view else view.copy(history = emptyList())
    }

    fun activeOpinions(userId: String): List<OpinionRecord> = store.load(userId).opinions.filter { it.active }

    fun changedOpinionsSince(userId: String, since: Long): List<OpinionView> {
        val state = store.load(userId)
        return state.opinions.filter { it.active && it.updatedAt >= since && it.version > 1 }
            .sortedByDescending { it.updatedAt }
            .map { opinionView(state, userId, it, "local") }
    }

    fun mentions(userId: String, eventId: String): List<EventMention> =
        store.load(userId).mentions.filter { it.canonicalEventId == eventId }

    fun event(userId: String, eventId: String): ChronicleEvent? =
        store.load(userId).events.firstOrNull { it.id == eventId }

    private fun recomputeAffectedOpinions(state: ChronicleState, userId: String, affectedEventIds: Set<String>, reason: String, at: Long) {
        val affectedTopics = state.opinions.filter { it.active && it.evidence.any { ev -> ev.eventId in affectedEventIds } }.map { it.topicKey }.distinct()
        for (topic in affectedTopics) {
            val old = state.opinions.firstOrNull { it.active && it.topicKey == topic } ?: continue
            val remaining = old.evidence.filter { it.eventId in state.events.map { e -> e.id } }
                .map { it.eventId to it.stance }
            // createOpinionVersion marks old inactive and appends new revision using remaining evidence.
            createOpinionVersion(
                state, userId, old.question, requestedStatementFrom(old), old.scope, remaining,
                old.ownerPosition, old.changeCondition, old.topicKey, reason, at, previous = old, responses = old.responses,
            )
            if (remaining.isEmpty()) {
                val idx = state.opinions.lastIndex
                state.opinions[idx] = state.opinions[idx].copy(status = "retracted", statement = "Вывод пересмотрен: основания удалены или исключены.",
                    revisionReason = reason, updatedAt = at)
            }
        }
    }

    // ---------------------------------------------------------------- diaries

    fun buildDiariesForDate(userId: String, date: String, onlyKind: DiaryKind? = null, now: Long = now()): List<DiaryEntry> {
        val state = store.load(userId)
        val day = LocalDate.parse(date)
        val zoneId = zone()
        val dayStart = ChronicleDates.startOfDay(day, zoneId)
        val dayEnd = ChronicleDates.endOfDayExclusive(day, zoneId)
        val kinds = onlyKind?.let { listOf(it) } ?: DiaryKind.entries
        val events = state.events.filter { it.localDate == date }
        val decisions = state.decisions.filter { it.decidedAt in dayStart until dayEnd }
        val experiences = state.experiences.filter {
            val a = it.proposedAt in dayStart until dayEnd
            val b = (it.resultAt ?: it.respondedAt)?.let { t -> t in dayStart until dayEnd } ?: false
            a || b
        }
        val opinions = state.opinions.filter { it.active && it.updatedAt in dayStart until dayEnd }
        val out = mutableListOf<DiaryEntry>()
        for (kind in kinds) {
            if (pref(state, "diary_paused:${kind.wire}") == "1") continue
            val allowed = events.filter { eventAllowedForDiary(state, it, kind) }
            val composed = when (kind) {
                DiaryKind.MY_STORY -> DiaryComposer.myStory(allowed, decisions, experiences, date, zoneId)
                DiaryKind.AFINA_DIARY -> DiaryComposer.afinaDiary(allowed, decisions, experiences, opinions, date, zoneId)
            }
            val existing = state.diaries.firstOrNull { it.kind == kind && it.localDate == date }
            val hiddenPref = pref(state, diaryHiddenKey(kind, date)) == "1"
            if (composed == null) {
                if (existing != null) {
                    if (existing.userAdditions.isBlank()) {
                        state.diaries.removeAll { it.id == existing.id }
                        if (hiddenPref) setPref(state, diaryHiddenKey(kind, date), "1")
                        continue
                    }
                    val cleared = existing.copy(content = "", version = existing.version + 1, updatedAt = now,
                        sourceFingerprint = diaryFingerprint(state, userId, date, kind), linkedEventIds = emptyList())
                    state.diaries[state.diaries.indexOfFirst { it.id == existing.id }] = cleared
                    out += cleared
                    continue
                }
                continue
            }
            val fp = diaryFingerprint(state, userId, date, kind)
            val links = linkedEventIdsForDiary(state, allowed, decisions, experiences, kind, date, dayStart, dayEnd)
            if (existing != null) {
                if (existing.sourceFingerprint == fp && existing.title == composed.first && existing.content == composed.second) {
                    // Idempotent rerun: keep one row, preserve owner additions and hidden flag.
                    if (existing.hidden != (hiddenPref || existing.hidden)) {
                        val synced = existing.copy(hidden = existing.hidden || hiddenPref)
                        state.diaries[state.diaries.indexOfFirst { it.id == existing.id }] = synced
                        out += synced
                    } else out += existing
                    continue
                }
                val updated = existing.copy(
                    title = composed.first, content = composed.second,
                    hidden = existing.hidden || hiddenPref,
                    version = existing.version + 1, generatedAt = now, updatedAt = now,
                    sourceFingerprint = fp, linkedEventIds = links,
                )
                state.diaries[state.diaries.indexOfFirst { it.id == existing.id }] = updated
                out += updated
            } else {
                val entry = DiaryEntry(
                    id = newId("dia"), kind = kind, localDate = date, timezone = zoneId.id,
                    title = composed.first, content = composed.second, hidden = hiddenPref,
                    version = 1, generatedAt = now, updatedAt = now, sourceFingerprint = fp,
                    linkedEventIds = links,
                )
                state.diaries += entry
                out += entry
            }
        }
        state.updatedAt = now()
        store.save(userId, state)
        return out
    }

    private fun linkedEventIdsForDiary(
        state: ChronicleState, allowed: List<ChronicleEvent>, decisions: List<DecisionRecord>,
        experiences: List<ExperienceRecord>, kind: DiaryKind, date: String, dayStart: Long, dayEnd: Long,
    ): List<String> {
        val ids = linkedSetOf<String>()
        for (e in allowed) {
            if (kind == DiaryKind.MY_STORY && e.author == ChronicleAuthor.OWNER) ids += e.id
            if (kind == DiaryKind.AFINA_DIARY && e.author == ChronicleAuthor.ASSISTANT) ids += e.id
        }
        for (d in decisions) if (d.sourceEventId != null) ids += d.sourceEventId
        for (x in experiences) {
            if (x.sourceEventId != null) ids += x.sourceEventId
            val day = ChronicleDates.localDate(x.resultAt ?: x.respondedAt ?: x.proposedAt, zone()).toString()
            if (day == date) {
                state.events.firstOrNull { it.conversationId == null && it.kind == "proposal" }?.let { }
            }
        }
        return ids.toList()
    }

    fun ensureDiariesForDate(userId: String, date: String, now: Long = now()): DiaryDayResult {
        buildDiariesForDate(userId, date, now = now)
        return diaryDay(userId, date)
    }

    fun diaryDay(userId: String, date: String, includeHidden: Boolean = false): DiaryDayResult {
        val state = store.load(userId)
        val all = state.diaries.filter { it.localDate == date }.sortedBy { it.kind.ordinal }
        val visible = if (includeHidden) all else all.filter { !it.hidden }
        val hidden = if (includeHidden) emptyList() else all.filter { it.hidden }
        val zoneId = zone()
        val day = LocalDate.parse(date)
        val dayStart = ChronicleDates.startOfDay(day, zoneId)
        val dayEnd = ChronicleDates.endOfDayExclusive(day, zoneId)
        val hasCoverage = state.coverage.any { (it.lastAt ?: 0) >= dayStart && (it.firstAt ?: Long.MAX_VALUE) < dayEnd }
        return DiaryDayResult(date, visible, hidden, hasCoverage)
    }

    fun appendDiaryAddition(userId: String, date: String, kind: DiaryKind, text: String, now: Long = now()): DiaryEntry {
        val state = store.load(userId)
        val idx = state.diaries.indexOfFirst { it.kind == kind && it.localDate == date }
        val clean = text.trim()
        val entry: DiaryEntry
        if (idx >= 0) {
            val old = state.diaries[idx]
            entry = old.copy(userAdditions = listOf(old.userAdditions, clean).filter { it.isNotBlank() }.joinToString("\n"),
                version = old.version + 1, updatedAt = now)
            state.diaries[idx] = entry
        } else {
            entry = DiaryEntry(
                id = newId("dia"), kind = kind, localDate = date, timezone = zone().id,
                title = if (kind == DiaryKind.MY_STORY) "Моя история · $date" else "Дневник Афины · $date",
                content = "", userAdditions = clean, hidden = pref(state, diaryHiddenKey(kind, date)) == "1",
                version = 1, generatedAt = now, updatedAt = now,
            )
            state.diaries += entry
        }
        state.updatedAt = now
        store.save(userId, state)
        return entry
    }

    fun hideDiaryEntry(userId: String, date: String, kind: DiaryKind, hidden: Boolean, now: Long = now()) {
        val state = store.load(userId)
        val idx = state.diaries.indexOfFirst { it.kind == kind && it.localDate == date }
        if (idx >= 0) {
            val old = state.diaries[idx]
            state.diaries[idx] = old.copy(hidden = hidden, version = old.version + 1, updatedAt = now)
        }
        if (hidden) setPref(state, diaryHiddenKey(kind, date), "1") else state.preferences.removeAll { it.key == diaryHiddenKey(kind, date) }
        state.updatedAt = now
        store.save(userId, state)
    }

    fun pauseDiary(userId: String, kind: DiaryKind, paused: Boolean) {
        val state = store.load(userId)
        if (paused) setPref(state, "diary_paused:${kind.wire}", "1")
        else state.preferences.removeAll { it.key == "diary_paused:${kind.wire}" }
        state.updatedAt = now()
        store.save(userId, state)
    }

    fun isDiaryPaused(userId: String, kind: DiaryKind): Boolean =
        pref(store.load(userId), "diary_paused:${kind.wire}") == "1"

    fun review(
        userId: String, scope: String = "week", anchorDate: String? = null,
        diaryKind: DiaryKind? = null, now: Long = now(), buildMissing: Boolean = true,
    ): ReviewResult {
        val zoneId = zone()
        val anchor = if (anchorDate != null) LocalDate.parse(anchorDate) else ChronicleDates.localDate(now, zoneId)
        val range = ChronicleDates.period(scope, anchor)
        val dates = ChronicleDates.dates(range)
        if (buildMissing) {
            for (date in dates) {
                val state = store.load(userId)
                val hasAnyEvents = state.events.any { it.localDate == date.toString() } ||
                    state.decisions.any { ChronicleDates.localDate(it.decidedAt, zoneId).toString() == date.toString() } ||
                    state.experiences.any {
                        ChronicleDates.localDate(it.resultAt ?: it.respondedAt ?: it.proposedAt, zoneId).toString() == date.toString() ||
                            ChronicleDates.localDate(it.proposedAt, zoneId).toString() == date.toString()
                    }
                if (hasAnyEvents) buildDiariesForDate(userId, date.toString(), now = now)
            }
        }
        val state = store.load(userId)
        val days = mutableListOf<ReviewDay>()
        for (date in dates) {
            val entries = state.diaries.filter {
                it.localDate == date.toString() && !it.hidden && (it.content.isNotBlank() || it.userAdditions.isNotBlank())
            }
                .filter { diaryKind == null || it.kind == diaryKind }
                .sortedBy { it.kind.ordinal }
            if (entries.isNotEmpty()) {
                days += ReviewDay(date.toString(), entries,
                    entries.flatMap { it.linkedEventIds }.distinct())
            }
        }
        val startMs = ChronicleDates.startOfDay(range.start, zoneId)
        val endMs = ChronicleDates.endOfDayExclusive(range.end, zoneId)
        val coverage = state.coverage.filter { c ->
            val overlapsWindow = (c.lastSuccessAt ?: 0) >= startMs && (c.firstAt ?: Long.MAX_VALUE) < endMs
            val hasGapInWindow = c.gaps.any { it.to >= startMs && it.from < endMs }
            overlapsWindow || hasGapInWindow
        }
        val gaps = coverage.flatMap { c -> c.gaps.filter { it.to >= startMs && it.from < endMs } }
        val hasAnyCoverage = coverage.isNotEmpty()
        val status = when {
            gaps.isNotEmpty() -> "gap"
            days.isNotEmpty() -> "ok"
            !hasAnyCoverage -> "gap"
            else -> "empty"
        }
        val text = if (days.isEmpty()) {
            when (status) {
                "gap" -> "За период ${range.start}…${range.end} есть пробел в данных: записей нет."
                else -> "За период ${range.start}…${range.end} событий нет."
            }
        } else {
            buildString {
                if (scope.lowercase() == "week") append("Краткая сводка за неделю ${range.start}…${range.end}:\n")
                else append("Обзор за ${periodRu(scope)} ${range.start}…${range.end}:\n")
                for (day in days) {
                    for (en in day.entries) {
                        append("• ${en.localDate} [${if (en.kind == DiaryKind.MY_STORY) "Моя история" else "Дневник Афины"}] ")
                        append(en.content.replace("\n", " ").take(320))
                        if (en.userAdditions.isNotBlank()) append(" (дополнение владельца: ${en.userAdditions.replace("\n", " ").take(120)})")
                        append("\n")
                    }
                }
                if (gaps.isNotEmpty()) append("Пробелы в данных: ${gaps.size}.")
            }.trim()
        }
        return ReviewResult(scope, range.start.toString(), range.end.toString(), days, text, status, gaps, coverage)
    }

    private fun periodRu(scope: String): String = when (scope.lowercase()) {
        "month" -> "месяц"
        "year" -> "год"
        else -> "период"
    }

    // ---------------------------------------------------- exclusions/deletion

    private fun addExclusion(state: ChronicleState, scope: String, target: String, effect: String, reason: String, at: Long) {
        val idx = state.exclusions.indexOfFirst { it.scope == scope && it.target == target }
        if (idx < 0) {
            state.exclusions += ChronicleExclusion(newId("exc"), scope, target, listOf(effect), reason, at)
        } else {
            val old = state.exclusions[idx]
            if (effect !in old.effects) state.exclusions[idx] = old.copy(effects = old.effects + effect)
        }
    }

    fun excludeConversation(userId: String, conversationId: String, reason: String = "owner_request"): ForgettingResult {
        val state = store.load(userId)
        val at = now()
        addExclusion(state, EX_CONVERSATION, conversationId, EX_NO_STORE, reason, at)
        addExclusion(state, EX_CONVERSATION, conversationId, EX_NO_ADVICE, reason, at)
        addExclusion(state, EX_CONVERSATION, conversationId, EX_NO_PROACTIVE, reason, at)
        addExclusion(state, EX_CONVERSATION, conversationId, EX_NO_CLOUD, reason, at)
        val removed = state.events.filter { it.conversationId == conversationId }
        val affectedDates = removed.map { it.localDate }.toMutableSet()
        val affectedEventIds = removed.map { it.id }.toSet()
        val linkedRecords = mutableListOf<String>()
        for (ev in removed) {
            linkedRecords += recordLinkDeleter(userId, ev.id)
            state.tombstones += ChronicleTombstone(ev.sourceMessageId, ev.contentHash, reason, at)
        }
        state.events.removeAll { it.conversationId == conversationId }
        val removedMentions = state.mentions.count { it.conversationId == conversationId || it.canonicalEventId in affectedEventIds }
        state.mentions.removeAll { it.conversationId == conversationId || it.canonicalEventId in affectedEventIds }
        val affectedOpinions = recomputeAfterDeletion(state, userId, affectedEventIds, "conversation_excluded", at)
        val dependentDates = removeDependentRecords(state, affectedEventIds)
        affectedDates += dependentDates
        rebuildDatesAfterDeletion(state, userId, affectedDates, at)
        state.updatedAt = at
        store.save(userId, state)
        onConversationExcluded(userId, conversationId)
        rebuildDiariesAfterMutation(userId, affectedDates, at)
        return ForgettingResult(removed.isNotEmpty(), removedMentions, affectedDates.size, affectedOpinions, linkedRecords)
    }

    fun isConversationExcluded(userId: String, conversationId: String): Boolean {
        val state = store.load(userId)
        return hasExclusion(state, userId, EX_CONVERSATION, conversationId, EX_NO_STORE) ||
            legacyConversationOptOut(conversationId)
    }

    /** True when a message from history is excluded or tombstoned and must not feed extraction/summaries. */
    fun shouldSkipMessage(userId: String, conversationId: String, messageId: String, text: String): Boolean {
        val state = store.load(userId)
        if (hasExclusion(state, userId, EX_CONVERSATION, conversationId, EX_NO_STORE) ||
            legacyConversationOptOut(conversationId)) return true
        val hash = ChronicleHashing.contentKey(text)
        return isTombstoned(state, messageId, hash)
    }

    fun setAdviceAllowed(userId: String, scope: String, target: String, allowed: Boolean, reason: String = "owner_choice"): Boolean {
        val state = store.load(userId)
        val at = now()
        if (!allowed) addExclusion(state, scope, target, EX_NO_ADVICE, reason, at)
        else state.exclusions.removeAll { it.scope == scope && it.target == target && it.effects == listOf(EX_NO_ADVICE) }
        val affected = state.events.filter { ev ->
            (scope == EX_EVENT && ev.id == target) || (scope == EX_PROJECT && ev.projectId == target) ||
                (scope == EX_TOPIC && ev.kind == target)
        }.map { it.id }.toSet()
        if (affected.isNotEmpty()) recomputeAfterDeletion(state, userId, affected, "advice_policy_changed", at)
        state.updatedAt = at
        store.save(userId, state)
        return true
    }

    fun setProactiveAllowed(userId: String, scope: String, target: String, allowed: Boolean, reason: String = "owner_choice"): Boolean {
        val state = store.load(userId)
        val at = now()
        if (!allowed) addExclusion(state, scope, target, EX_NO_PROACTIVE, reason, at)
        else state.exclusions.removeAll { it.scope == scope && it.target == target && it.effects == listOf(EX_NO_PROACTIVE) }
        state.updatedAt = at
        store.save(userId, state)
        return true
    }

    fun setSourceCloudAllowed(userId: String, sourceRef: String, allowed: Boolean, reason: String = "owner_choice"): Boolean {
        val state = store.load(userId)
        val at = now()
        if (!allowed) addExclusion(state, EX_SOURCE, sourceRef, EX_NO_CLOUD, reason, at)
        else state.exclusions.removeAll { it.scope == EX_SOURCE && it.target == sourceRef && EX_NO_CLOUD in it.effects }
        state.updatedAt = at
        store.save(userId, state)
        return true
    }

    fun setEventPinned(userId: String, eventId: String, pinned: Boolean): Boolean {
        val state = store.load(userId)
        val idx = state.events.indexOfFirst { it.id == eventId }
        if (idx < 0) return false
        state.events[idx] = state.events[idx].copy(pinned = pinned, updatedAt = now())
        store.save(userId, state)
        return true
    }

    fun archiveEvent(userId: String, eventId: String, archived: Boolean): Boolean {
        val state = store.load(userId)
        val idx = state.events.indexOfFirst { it.id == eventId }
        if (idx < 0) return false
        val old = state.events[idx]
        state.events[idx] = old.copy(status = if (archived) "archived" else "active", updatedAt = now())
        store.save(userId, state)
        return true
    }

    fun correctEpisode(
        userId: String, eventId: String, newEventAt: Long? = null, newContent: String? = null,
        newTitle: String? = null, reason: String = "owner_correction", at: Long = now(),
    ): ChronicleEvent? {
        val state = store.load(userId)
        val idx = state.events.indexOfFirst { it.id == eventId }
        if (idx < 0) return null
        val old = state.events[idx]
        val updatedAt = newEventAt ?: old.eventAt
        val newDate = ChronicleDates.localDate(updatedAt, zone()).toString()
        val newContentValue = newContent?.trim()?.takeIf { it.isNotBlank() } ?: old.content
        val updated = old.copy(
            title = newTitle?.takeIf { it.isNotBlank() }
                ?: if (newContentValue != old.content && old.title == titleFor(old.kind, old.content)) titleFor(old.kind, newContentValue) else old.title,
            content = newContentValue, eventAt = updatedAt, localDate = newDate,
            contentHash = if (newContentValue != old.content) ChronicleHashing.contentKey(newContentValue) else old.contentHash,
            updatedAt = at,
            revisions = old.revisions + EventRevision(old.content, old.eventAt, reason, "erroneous", at),
        )
        state.events[idx] = updated
        addRevision(state, "event", old.id, reason, "${old.eventAt}:${old.content}")
        val dates = setOf(old.localDate, newDate)
        rebuildDatesAfterDeletion(state, userId, dates, at)
        recomputeAfterDeletion(state, userId, setOf(eventId), "event_corrected", at)
        state.updatedAt = at
        store.save(userId, state)
        rebuildDiariesAfterMutation(userId, dates, at)
        return updated
    }

    fun forgetEpisode(userId: String, eventId: String, reason: String = "owner_forget"): ForgettingResult {
        val state = store.load(userId)
        val at = now()
        val event = state.events.firstOrNull { it.id == eventId }
            ?: return ForgettingResult(false, 0, 0, emptyList())
        val dates = mutableSetOf(event.localDate)
        state.tombstones += ChronicleTombstone(event.sourceMessageId, event.contentHash, reason, at)
        state.mentions.removeAll { it.canonicalEventId == event.id }
        state.events.removeAll { it.id == event.id }
        val linked = recordLinkDeleter(userId, event.id)
        val affectedOpinions = recomputeAfterDeletion(state, userId, setOf(event.id), "episode_deleted", at)
        dates += removeDependentRecords(state, setOf(event.id))
        rebuildDatesAfterDeletion(state, userId, dates, at)
        state.updatedAt = at
        store.save(userId, state)
        rebuildDiariesAfterMutation(userId, dates, at)
        return ForgettingResult(true, 1, dates.size, affectedOpinions, linked)
    }

    fun forgetCandidates(userId: String, query: String, limit: Int = 5): List<ChronicleEvent> =
        timeline(userId, query = query, limit = limit).events

    /**
     * Decisions and experiences derived from a removed episode are not independent
     * facts: keeping them with a nulled link would resurrect the deleted text in
     * diaries, reviews and search. Remove only records explicitly linked to the
     * affected event ids; independent records stay intact.
     */
    private fun removeDependentRecords(state: ChronicleState, removedEventIds: Set<String>): Set<String> {
        if (removedEventIds.isEmpty()) return emptySet()
        val dates = mutableSetOf<String>()
        val zoneId = zone()
        val removedDecisions = state.decisions.filter { it.sourceEventId in removedEventIds }
        for (d in removedDecisions) dates += ChronicleDates.localDate(d.decidedAt, zoneId).toString()
        state.decisions.removeAll { it.sourceEventId in removedEventIds }
        val removedExperienceIds = state.experiences.filter { it.sourceEventId in removedEventIds }
            .map { it.id }.toMutableSet()
        var changed = true
        while (changed) {
            val more = state.experiences.filter { it.parentId in removedExperienceIds && it.id !in removedExperienceIds }
            if (more.isEmpty()) changed = false else removedExperienceIds += more.map { it.id }
        }
        val removedExperiences = state.experiences.filter { it.id in removedExperienceIds }
        for (x in removedExperiences) {
            dates += ChronicleDates.localDate(x.proposedAt, zoneId).toString()
            x.respondedAt?.let { dates += ChronicleDates.localDate(it, zoneId).toString() }
            x.resultAt?.let { dates += ChronicleDates.localDate(it, zoneId).toString() }
        }
        state.experiences.removeAll { it.id in removedExperienceIds }
        return dates
    }

    private fun recomputeAfterDeletion(
        state: ChronicleState, userId: String, removedEventIds: Set<String>, reason: String, at: Long,
    ): List<String> {
        val affected = state.opinions.filter { it.active && it.evidence.any { it.eventId in removedEventIds } }.map { it.topicKey }.distinct()
        val ids = mutableListOf<String>()
        for (topic in affected) {
            val old = state.opinions.firstOrNull { it.active && it.topicKey == topic } ?: continue
            val remaining = old.evidence.filter { ev -> state.events.any { it.id == ev.eventId && it.status == "active" } }
                .map { it.eventId to it.stance }
            val rec = createOpinionVersion(
                state, userId, old.question, requestedStatementFrom(old), old.scope, remaining,
                old.ownerPosition, old.changeCondition, old.topicKey, reason, at, previous = old, responses = old.responses,
            )
            ids += rec.id
            if (remaining.isEmpty()) {
                val idx = state.opinions.lastIndex
                state.opinions[idx] = state.opinions[idx].copy(
                    status = "retracted", statement = "Вывод пересмотрен: подтверждённых оснований не осталось.",
                    revisionReason = reason, updatedAt = at,
                )
            }
        }
        return ids
    }

    private fun rebuildDatesAfterDeletion(state: ChronicleState, userId: String, dates: Set<String>, at: Long) {
        // Clear derived diary fragments for affected dates; the next build/pass
        // regenerates them solely from events that remain allowed.
        for (date in dates) {
            val affected = state.diaries.filter { it.localDate == date }
            for (entry in affected) {
                val keepAdditions = entry.userAdditions
                if (keepAdditions.isBlank()) {
                    state.diaries.removeAll { it.id == entry.id }
                } else {
                    val idx = state.diaries.indexOfFirst { it.id == entry.id }
                    state.diaries[idx] = entry.copy(content = "", linkedEventIds = emptyList(),
                        version = entry.version + 1, updatedAt = at, sourceFingerprint = "")
                }
            }
        }
        // Save intermediate state via caller; schedule jobs for days that still have allowed events.
        for (date in dates) {
            val day = runCatching { LocalDate.parse(date) }.getOrNull() ?: continue
            scheduleDiary(state, userId, day, at)
        }
    }

    // ---------------------------------------------------------------- context

    fun context(userId: String, purpose: String, maxChars: Int, now: Long = now()): ChronicleContextResult {
        val state = store.load(userId)
        val lines = mutableListOf<String>()
        val included = mutableListOf<String>()
        val excluded = mutableListOf<String>()
        val activeOpinions = state.opinions.filter { it.active }.sortedByDescending { it.updatedAt }
        for (op in activeOpinions) {
            if (op.status == "retracted") { excluded += "opinion_retracted:${op.id}"; continue }
            if (op.evidence.any { ev -> state.events.none { it.id == ev.eventId } }) { /* recompute view below */ }
            val view = opinionView(state, userId, op, purpose)
            if (view.opinion.status == "retracted" || (purpose == "cloud" && view.evidenceEvents.isEmpty())) {
                excluded += "opinion_policy:${op.id}"
                continue
            }
            if (view.evidenceEvents.isEmpty()) { excluded += "opinion_no_evidence:${op.id}"; continue }
            val block = "Мнение Афины (не факт, версия ${op.version}; ${ChronicleDates.localDate(op.updatedAt, zone())}): ${view.shortText.take(300)}\n"
            if (lines.sumOf { it.length } + block.length > maxChars) break
            lines += block
            included += "opinion:${op.id}"
        }
        val maybeEvents = state.events.filter { eventContextAllowed(state, userId, it, purpose) }
            .sortedWith(compareByDescending<ChronicleEvent> { it.pinned }.thenByDescending { it.eventAt })
            .take(12)
        for (ev in maybeEvents) {
            val block = "[${ev.localDate}] ${if (ev.author == ChronicleAuthor.OWNER) "Слова владельца" else "Подтверждено"}: ${ev.content.take(260)} (id=${ev.id}, источник=${ev.sourceRef ?: "неизвестен"})\n"
            if (lines.sumOf { it.length } + block.length > maxChars) { excluded += "limit:${ev.id}"; break }
            lines += block
            included += "event:${ev.id}"
        }
        return ChronicleContextResult(lines.joinToString(""), included, excluded)
    }

    fun coverage(userId: String): List<SourceCoverage> = store.load(userId).coverage.toList()

    private fun tokens(text: String): List<String> =
        Regex("[а-яёa-z0-9]{3,}").findAll(text.lowercase().replace('ё', 'е')).map { it.value }.toList()
}
