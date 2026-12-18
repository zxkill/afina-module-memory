package dev.afina.modules.memory

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class ChronicleServiceTest {
    private class MemoryStore : ChronicleStateStore {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        private val rows = mutableMapOf<String, String>()
        override fun load(userId: String): ChronicleState =
            rows[userId]?.let { runCatching { json.decodeFromString<ChronicleState>(it) }.getOrNull() } ?: ChronicleState()
        override fun save(userId: String, state: ChronicleState) {
            rows[userId] = json.encodeToString(state)
        }
    }

    private data class Job(val key: String, val type: String, val scheduledAt: Long, val payload: String)

    private var now = ms("2026-12-14T09:00:00Z")
    private val jobs = mutableListOf<Job>()
    private val zone = ZoneOffset.UTC

    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun service(
        store: ChronicleStateStore,
        cloudAllowed: (String, String, String?) -> Boolean = { _, _, _ -> true },
        gapThresholdMs: Long = 6L * 3600_000L,
        onExcluded: (String, String) -> Unit = { _, _ -> },
    ) = ChronicleService(
        store = store,
        clock = { now },
        zone = { zone },
        cloudSourceAllowed = cloudAllowed,
        jobSink = { key, type, _, _, scheduledAt, _, payload ->
            jobs += Job(key, type, scheduledAt, payload); "job_${jobs.size}"
        },
        onConversationExcluded = onExcluded,
        gapThresholdMs = gapThresholdMs,
    )

    private fun input(
        content: String,
        at: String,
        kind: String = "episode",
        author: ChronicleAuthor = ChronicleAuthor.OWNER,
        origin: String = "user_stated",
        sourceMessageId: String? = null,
        conversationId: String? = null,
        sourceRef: String? = null,
        retellsEventId: String? = null,
        supersedesEventId: String? = null,
        sensitivity: String = "NORMAL",
        eventAt: Long = ms(at),
        localDate: String? = null,
    ) = EventInput(
        kind = kind, title = content.take(80), content = content, author = author,
        eventAt = eventAt, toldAt = eventAt, origin = origin,
        localDate = localDate ?: ChronicleDates.localDate(eventAt, zone).toString(),
        timezone = "UTC", sourceMessageId = sourceMessageId, conversationId = conversationId,
        sourceRef = sourceRef, sensitivity = sensitivity,
        retellsEventId = retellsEventId, supersedesEventId = supersedesEventId,
    )

    // ------------------------------------------------------------ stage 2.1

    @Test fun stage21_historySourcesDedupVersionsGapsRestartUsersAndDeletion() {
        val store = MemoryStore()
        var svc = service(store)
        val c1 = "conv-1"
        // Overlapping extraction windows with stable message ids.
        val m1 = svc.ingestMessage("u1", c1, "msg-1", "user", "Я решил запустить проект Альфа.", ms("2026-12-14T09:00:00Z"))
        assertTrue(m1.created)
        svc.ingestMessage("u1", c1, "msg-2", "assistant", "Давай обсудим первый шаг.", ms("2026-12-14T09:01:00Z"))
        val dup = svc.ingestMessage("u1", c1, "msg-1", "user", "Я решил запустить проект Альфа.", ms("2026-12-14T09:00:00Z"))
        assertFalse(dup.created)
        assertEquals("duplicate_message", dup.reason)
        // A 10-hour gap is recorded; later messages in overlapping windows stay deduplicated.
        svc.ingestMessage("u1", c1, "msg-3", "user", "Вечером вернулся к проекту.", ms("2026-12-14T19:00:00Z"))
        val tl = svc.timeline("u1")
        assertEquals(3, tl.events.size)
        assertTrue(tl.coverage.single().gaps.isNotEmpty())
        assertTrue(jobs.any { it.type == "memory.diary" })

        // Long conversation (30 messages) ingested with no duplicate rows.
        for (i in 1..30) {
            now = ms("2026-12-15T10:00:00Z") + i * 60_000L
            svc.ingestMessage("u1", "conv-long", "long-$i", if (i % 2 == 0) "assistant" else "user", "Реплика номер $i для длинной истории.", now)
        }
        assertEquals(30, svc.timeline("u1", date = "2026-12-15").events.size)

        // Three retellings and two summaries link to one canonical episode and do not add events.
        val canonical = svc.timeline("u1", query = "Альфа").events.single()
        val mentions = listOf(
            svc.addMention("u1", canonical.id, "retelling", "Помнишь, я рассказывал про Альфу?", "retell-1"),
            svc.addMention("u1", canonical.id, "retelling", "Как я говорил, Альфа — мой проект.", "retell-2"),
            svc.addMention("u1", canonical.id, "retelling", "Я уже упоминал про запуск Альфы.", "retell-3"),
            svc.addMention("u1", canonical.id, "summary", "Сводка: запуск Альфы.", "summary-1"),
            svc.addMention("u1", canonical.id, "summary", "Итог недели: Альфа.", "summary-2"),
        )
        assertTrue(mentions.all { it != null })
        assertEquals(3, svc.mentions("u1", canonical.id).count { it.kind == "retelling" })
        assertEquals(33, svc.timeline("u1", limit = 100).events.size)

        // Preference change ends the previous period; historical query shows both.
        val oldPref = svc.recordEvent("u1", input("Я люблю зелёный чай.", "2026-12-01T10:00:00Z", kind = "preference")).event!!
        val newPref = svc.recordEvent("u1", input("Я больше не люблю зелёный чай.", "2026-12-10T10:00:00Z", kind = "preference", supersedesEventId = oldPref.id)).event!!
        val currentPrefs = svc.timeline("u1", kind = "preference").events
        assertEquals(listOf(newPref.id), currentPrefs.map { it.id })
        val historical = svc.timeline("u1", kind = "preference", includeHistorical = true).events
        val old = historical.single { it.id == oldPref.id }
        assertEquals("superseded", old.status)
        assertEquals(newPref.eventAt, old.validTo)
        assertTrue(svc.search("u1", "зелёный чай").none { it.id == oldPref.id })

        // Correction replaces current version, keeps erroneous revision, and is searchable by new date.
        now = ms("2026-12-18T12:00:00Z")
        val corrected = svc.correctEpisode("u1", newPref.id, newEventAt = ms("2026-12-11T10:00:00Z"),
            newContent = "Я снова люблю зелёный чай.", reason = "Уточнил дату и предпочтение")!!
        assertEquals("2026-12-11", corrected.localDate)
        assertEquals(1, corrected.revisions.size)
        assertEquals("erroneous", corrected.revisions.single().status)
        assertTrue(svc.search("u1", "снова люблю").any { it.id == corrected.id })
        assertTrue(svc.search("u1", "больше не люблю").isEmpty())

        // Restart/persistence: a fresh service sees the same timeline.
        svc = service(store)
        assertEquals("2026-12-11", svc.event("u1", corrected.id)?.localDate)

        // Second user with same-named project is fully isolated.
        now = ms("2026-12-14T09:30:00Z")
        val other = svc.recordEvent("u2", input("Я решил запустить проект Альфа.", "2026-12-14T09:30:00Z")).event!!
        assertTrue(svc.timeline("u2").events.any { it.id == other.id })
        assertFalse(svc.timeline("u1").events.any { it.id == other.id })
        assertEquals(other.id, svc.timeline("u2", query = "Альфа").events.single().id)

        // Deletion removes episodes/mentions and tombstones prevent import resurrection.
        val forgotten = svc.forgetEpisode("u1", canonical.id)
        assertTrue(forgotten.removedEvent)
        assertTrue(svc.mentions("u1", canonical.id).isEmpty())
        assertNull(svc.event("u1", canonical.id))
        val again = svc.recordEvent("u1", input("Я решил запустить проект Альфа.", "2026-12-14T09:00:00Z", sourceMessageId = "msg-1"))
        assertNull(again.event)
        assertEquals("tombstoned", again.reason)
        assertTrue(svc.search("u1", "запустить проект Альфа").isEmpty())
    }

    // ------------------------------------------------------------ stage 2.2

    @Test fun stage22_decisionsExperienceAndMondayWednesdayDiaries() {
        val store = MemoryStore()
        val svc = service(store)
        // Monday: Afina proposes an experiment.
        now = ms("2026-12-14T09:00:00Z")
        val proposal = svc.recordExperience(
            "u", "proposal", "Эксперимент с монитором",
            "Попробовать развернуть монитор боком к окну и вечером проверить, стало ли удобнее.",
            proposedAt = now,
        )
        // Another proposal is rejected in a different way from a failed experiment.
        val rejected = svc.recordExperience("u", "proposal", "Купить новую лампу", "Заменить лампу.", proposedAt = ms("2026-12-14T10:00:00Z"))
        now = ms("2026-12-14T11:00:00Z")
        svc.respondExperience("u", rejected.id, accepted = false, text = "Пока не хочу ничего покупать.")
        val failed = svc.recordExperience("u", "proposal", "Попробовать клавиатуру", "Сменить раскладку.", proposedAt = ms("2026-12-14T12:00:00Z"))
        svc.respondExperience("u", failed.id, accepted = true)
        svc.completeExperience("u", failed.id, "completed", "failed", "owner_reported", "Стало неудобнее", ms("2026-12-15T12:00:00Z"))

        // Wednesday: owner declines the monitor experiment.
        now = ms("2026-12-16T18:00:00Z")
        val declined = svc.respondExperience("u", proposal.id, accepted = false, text = "Передумал, не хочу.", at = now)!!
        assertEquals("declined", declined.state)
        assertEquals("not_attempted", declined.outcome)
        assertEquals("2026-12-14", ChronicleDates.localDate(declined.proposedAt, zone).toString())
        assertEquals("2026-12-16", ChronicleDates.localDate(declined.respondedAt!!, zone).toString())

        val rejectedNow = svc.experiences("u").single { it.id == rejected.id }
        val failedNow = svc.experiences("u").single { it.id == failed.id }
        assertEquals("declined", rejectedNow.state)
        assertEquals("not_attempted", rejectedNow.outcome)
        assertEquals("unverified", rejectedNow.verification)
        assertNull(svc.completeExperience("u", rejected.id, "completed", "failed", "owner_reported", "Не должно сохраниться"))
        assertEquals("declined", svc.experiences("u").single { it.id == rejected.id }.state)
        assertEquals("completed", failedNow.state)
        assertEquals("failed", failedNow.outcome)
        assertEquals("owner_reported", failedNow.verification)

        // Decision with alternatives, arguments, verification and conditions.
        svc.recordDecision(
            "u", "Выбор способа проверки", "Точечный замер",
            alternatives = listOf("Переписать всё приложение", "Оставить как есть"),
            arguments = listOf("Переписывание дороже", "Замер проверяем за день"),
            conditionsToRevise = "Если замер покажет системную проблему",
            verification = "Профилирование подтвердило узкое место",
            projectId = "project-monitor",
        )
        val dec = svc.decisions("u", "проверки").single()
        assertEquals("Точечный замер", dec.chosenOption)
        assertTrue(dec.alternatives.contains("Переписать всё приложение"))
        assertEquals(2, dec.arguments.size)
        assertTrue(dec.conditionsToRevise.contains("системную"))
        assertEquals("Профилирование подтвердило узкое место", dec.verification)

        // Three projects can be recovered later ("after a week").
        for (i in 1..3) {
            svc.recordDecision("u", "Проект $i", "Продолжить этап $i", listOf("Заморозить"),
                listOf("Есть следующий шаг"), "Если сроки изменятся", "Проверено", "project-$i",
                decidedAt = ms("2026-12-08T10:00:00Z") + i * 3600_000L)
        }
        now = ms("2026-12-21T10:00:00Z")
        assertEquals(3, service(store).decisions("u", query = "Проект").size)

        // Monday/Wednesday diaries: correct dates, authorship, no claim experiment was completed.
        val monday = svc.ensureDiariesForDate("u", "2026-12-14")
        val mondayAfina = monday.entries.single { it.kind == DiaryKind.AFINA_DIARY }
        assertTrue(mondayAfina.content.contains("Я предложила"))
        assertTrue(mondayAfina.content.contains("Эксперимент с монитором"))
        assertFalse(monday.entries.any { it.kind == DiaryKind.MY_STORY && it.content.contains("Передумал") })
        val wednesday = svc.ensureDiariesForDate("u", "2026-12-16")
        val wedStory = wednesday.entries.single { it.kind == DiaryKind.MY_STORY }
        assertTrue(wedStory.content.contains("Передумал") || wedStory.content.contains("отказался"))
        assertTrue(wednesday.entries.any { it.kind == DiaryKind.AFINA_DIARY && it.content.contains("отказался") })
        val week = svc.review("u", "week", "2026-12-16", DiaryKind.MY_STORY)
        assertTrue(week.text.contains("отказался") || week.text.contains("Передумал"))
        assertFalse(week.text.contains("Эксперимент с монитором — получилось"))
        assertTrue(svc.experiences("u", topic = "монитор").any { it.kind == "proposal" && ChronicleDates.localDate(it.proposedAt, zone).toString() == "2026-12-14" })
    }

    // ------------------------------------------------------------ stage 2.3

    @Test fun stage23_opinionsCountIndependentEpisodesHandleDisagreementRevisionAndCloud() {
        val store = MemoryStore()
        val cloudAllowed: (String, String, String?) -> Boolean = { _, _, ref -> ref != "conversation:conv-blocked" }
        val svc = service(store, cloudAllowed = cloudAllowed)
        now = ms("2026-12-17T12:00:00Z")
        fun ev(content: String, day: String, conv: String = "conv-1", author: ChronicleAuthor = ChronicleAuthor.OWNER, origin: String = "user_stated"): String =
            svc.recordEvent("u", input(content, "${day}T10:00:00Z", sourceMessageId = "$conv-$day-${content.hashCode()}", conversationId = conv, sourceRef = "conversation:$conv", author = author, origin = origin)).event!!.id

        // Retellings do not create evidence; assistant speech is never owner evidence.
        val single = ev("Я сам придумал эту идею.", "2026-12-01")
        val m1 = svc.addMention("u", single, "retelling", "Помнишь, я сам придумал идею?", "m1")!!
        val m2 = svc.addMention("u", single, "summary", "Сводка: идея владельца.", "m2")!!
        val m3 = svc.addMention("u", single, "summary", "Ещё сводка.", "m3")!!
        val assistantEv = ev("Я сама придумала эту идею.", "2026-12-02", author = ChronicleAuthor.ASSISTANT, origin = "assistant_message")
        val one = svc.recordOpinion(
            "u", "Кто автор идеи?", "Идея принадлежит владельцу.",
            evidence = listOf(single to OpinionStance.SUPPORT, m1.id to OpinionStance.SUPPORT,
                m2.id to OpinionStance.SUPPORT, m3.id to OpinionStance.SUPPORT, assistantEv to OpinionStance.SUPPORT),
        )
        assertEquals(1, one.supportCount)
        assertEquals(1, one.evidence.size)
        assertTrue(one.status == "hypothesis")
        assertFalse(one.statement.contains("assistant"))
        assertFalse(svc.opinion("u", one.id)!!.evidenceEvents.any { it.first.author == ChronicleAuthor.ASSISTANT })

        // Five projects: 4 have known outcomes against "always abandons", 1 unknown; counts are explicit.
        val completed1 = ev("Проект Первый завершён.", "2026-04-01")
        val completed2 = ev("Проект Второй завершён.", "2026-04-02")
        val returned1 = ev("Проект Третий: вернулся после паузы и записал следующий шаг.", "2026-04-03")
        val returned2 = ev("Проект Четвёртый: вернулся после паузы и записал следующий шаг.", "2026-04-04")
        val unknown = ev("Проект Пятый: пока не знаю, чем закончился.", "2026-04-05")
        val five = svc.recordOpinion(
            "u", "Я постоянно бросаю свои проекты. Ты тоже так думаешь?", "Ты склонен бросать проекты.",
            scope = "проекты, весна 2026",
            evidence = listOf(
                completed1 to OpinionStance.OPPOSE, completed2 to OpinionStance.OPPOSE,
                returned1 to OpinionStance.OPPOSE, returned2 to OpinionStance.OPPOSE,
                unknown to OpinionStance.ALTERNATIVE,
            ),
            ownerPosition = "Я думаю, что постоянно бросаю проекты.",
            changeCondition = "Если у завершённых и возобновлённых проектов найдутся внешние объяснения или новых данных о пятом проекте.",
        )
        assertEquals("disputed", five.status)
        assertTrue(five.statement.contains("Я бы поспорила"))
        assertEquals(0, five.supportCount)
        assertEquals(4, five.opposeCount)
        assertEquals(1, five.alternativeCount)
        assertTrue(five.boundaryNote.contains("за: 0, против: 4, альтернативное объяснение: 1"))

        // Recurring pattern hypothesis: two examples, then one gets an external explanation.
        val pattern = svc.recordOpinion(
            "u", "Что общего у проектов, к которым я вернулся?", "Легче вернуться, когда заранее записан конкретный следующий шаг.",
            evidence = listOf(returned1 to OpinionStance.SUPPORT, returned2 to OpinionStance.SUPPORT),
            changeCondition = "Если второй возврат объясняется только внешней задержкой без роли записанного шага.",
        )
        assertTrue(pattern.statement.contains("2 примера"))
        assertEquals("hypothesis", pattern.status)
        assertTrue(pattern.statement.contains("рано говорить"))
        now = ms("2026-12-18T12:00:00Z")
        val revised = svc.reviseOpinion(
            "u", pattern.id,
            evidence = listOf(returned1 to OpinionStance.SUPPORT),
            reason = "У второго случая выяснилось внешнее объяснение: ждал доставку платы.",
            at = now,
        )!!
        assertEquals("hypothesis", revised.status)
        assertEquals(1, revised.supportCount)
        assertTrue(revised.statement.contains("единичный") || revised.statement.contains("1 пример"))
        assertTrue(revised.statement.contains("рано говорить"))
        val view = svc.opinion("u", revised.id)!!
        assertEquals(1, view.history.size)
        assertFalse(view.history.first { it.id == pattern.id }.active)
        assertTrue(view.explanation.contains("доставку платы"))
        assertFalse(view.shortText.contains("2 примера"))

        // Owner disagreement without new facts keeps the disagreement separate.
        val disagreed = svc.respondOpinion("u", revised.id, "disagree", "Я не согласен, просто записка не помогает.", ms("2026-12-19T12:00:00Z"))!!
        assertEquals("disputed", disagreed.status)
        assertEquals("Я не согласен, просто записка не помогает.", disagreed.ownerPosition)
        assertEquals(1, disagreed.supportCount)
        assertTrue(disagreed.statement.contains("ты с этим не согласен"))
        val afterDisagree = svc.opinion("u", disagreed.id)!!
        assertTrue(afterDisagree.history.size >= 2)
        // Later factual correction changes grounds and keeps history.
        val corrected = svc.reviseOpinion(
            "u", disagreed.id,
            evidence = listOf(returned1 to OpinionStance.SUPPORT, returned2 to OpinionStance.OPPOSE),
            statement = "Записанный следующий шаг помогает не всегда.",
            reason = "Исправлена дата и причина: плата пришла позже, записанный шаг сам по себе не сработал.",
            at = ms("2026-12-20T12:00:00Z"),
        )!!
        assertEquals(1, corrected.supportCount)
        assertEquals(1, corrected.opposeCount)
        assertEquals(4, corrected.version)
        assertTrue(corrected.revisionReason.contains("плата пришла позже"))
        assertFalse(corrected.statement.contains("2 примера"))

        // Agreement on interpretation does not create another independent episode.
        val agreed = svc.respondOpinion("u", five.id, "agree", "Согласен с твоей оценкой.", ms("2026-12-18T12:00:00Z"))!!
        assertEquals(five.opposeCount, agreed.opposeCount)
        assertEquals(1, agreed.responses.count { it.kind == "agree" })

        // Cloud policy recalculates the allowed conclusion and excludes blocked source material.
        val e1 = ev("Подтверждение А из первого источника.", "2026-05-01", "conv-1")
        val e2 = ev("Подтверждение Б из второго источника.", "2026-05-02", "conv-2")
        val e3 = ev("Подтверждение В из закрытого облачного источника.", "2026-05-03", "conv-blocked")
        val cloudOp = svc.recordOpinion("u", "Облачный вывод", "Вывод по трём источникам.",
            evidence = listOf(e1 to OpinionStance.SUPPORT, e2 to OpinionStance.SUPPORT, e3 to OpinionStance.SUPPORT))
        assertEquals("supported", cloudOp.status)
        assertEquals(3, cloudOp.supportCount)
        val cloudView = svc.opinion("u", cloudOp.id, "cloud")!!
        assertEquals(2, cloudView.opinion.supportCount)
        assertEquals("hypothesis", cloudView.opinion.status)
        assertTrue(cloudView.evidenceEvents.none { it.first.id == e3 })
        val ctx = svc.context("u", "cloud", 8000, ms("2026-12-20T12:00:00Z"))
        assertFalse(ctx.text.contains("закрытого облачного источника"))
        assertTrue(svc.context("u", "local", 8000).text.contains("закрытого облачного источника"))

        // Isolation: another user with the same project/opinion names sees only their own state.
        val otherStore = store
        svc.recordEvent("u2", input("Проект Первый завершён.", "2026-04-01T10:00:00Z", sourceMessageId = "u2-1"))
        svc.recordOpinion("u2", "Я постоянно бросаю свои проекты. Ты тоже так думаешь?", "У пользователя Б своя история.", evidence = listOf("missing" to OpinionStance.SUPPORT))
        assertTrue(svc.activeOpinions("u2").none { it.id == five.id })
        assertFalse(svc.context("u2", "local", 8000).text.contains("Подтверждение А из первого источника"))

        // No data / model failure produces no invented memory.
        assertTrue(service(otherStore).timeline("empty-user").events.isEmpty())
        assertNull(service(otherStore).opinion("empty-user", "unknown question"))
        assertEquals("gap", service(otherStore).review("empty-user", "day", "2026-12-14").status)
    }

    // ------------------------------------------------------------ stage 2.4

    @Test fun stage24_diariesIdempotencyPauseHideExcludeCorrectionReviewsAndSearch() {
        val store = MemoryStore()
        var svc = service(store)
        val day = "2026-12-14"
        now = ms("2026-12-14T09:00:00Z")
        val ownerEvent = svc.recordEvent("u", input("Я закончил важный отчёт и решил показать его команде.", "2026-12-14T09:00:00Z", kind="achievement", conversationId="conv-1", sourceMessageId="a1", sourceRef="conversation:conv-1")).event!!
        val assistantEvent = svc.recordEvent("u", input("Я предложила проверить отчёт по чек-листу.", "2026-12-14T09:05:00Z", kind="proposal", author=ChronicleAuthor.ASSISTANT, origin="assistant_message", conversationId="conv-1", sourceMessageId="a2", sourceRef="conversation:conv-1")).event!!
        val entries1 = svc.buildDiariesForDate("u", day)
        assertEquals(2, entries1.size)
        val story1 = entries1.single { it.kind == DiaryKind.MY_STORY }
        val afina1 = entries1.single { it.kind == DiaryKind.AFINA_DIARY }
        assertTrue(story1.content.contains("Ты рассказал"))
        assertTrue(afina1.content.contains("Я сказала") || afina1.content.contains("Я предложила"))

        // Owner addition survives repeated evening processing after restart and late events.
        svc.appendDiaryAddition("u", day, DiaryKind.MY_STORY, "Для меня это был важный день.")
        val restarted = service(store)
        restarted.buildDiariesForDate("u", day)
        restarted.buildDiariesForDate("u", day)
        val dayAfterRerun = restarted.ensureDiariesForDate("u", day)
        assertEquals(2, dayAfterRerun.entries.size)
        assertEquals(1, dayAfterRerun.entries.count { it.kind == DiaryKind.MY_STORY })
        assertEquals("Для меня это был важный день.", dayAfterRerun.entries.single { it.kind == DiaryKind.MY_STORY }.userAdditions)

        now = ms("2026-12-14T22:00:00Z")
        restarted.recordEvent("u", input("Вечером я успел ещё и разобрать почту.", "2026-12-14T21:00:00Z", kind="life_event", conversationId="conv-1", sourceMessageId="a3", sourceRef="conversation:conv-1"))
        restarted.buildDiariesForDate("u", day)
        val dayAfterLate = restarted.diaryDay("u", day)
        assertEquals(1, dayAfterLate.entries.count { it.kind == DiaryKind.MY_STORY })
        assertEquals(1, dayAfterLate.entries.count { it.kind == DiaryKind.AFINA_DIARY })
        val storyLate = dayAfterLate.entries.single { it.kind == DiaryKind.MY_STORY }
        assertTrue(storyLate.content.contains("разобрать почту"))
        assertEquals("Для меня это был важный день.", storyLate.userAdditions)
        assertTrue(storyLate.version >= 2)

        // Pause one diary; the other keeps working.
        restarted.pauseDiary("u", DiaryKind.MY_STORY, true)
        now = ms("2026-12-14T23:00:00Z")
        restarted.recordEvent("u", input("Ещё одна поздняя запись для проверки паузы.", "2026-12-14T22:30:00Z", kind="life_event", conversationId="conv-1", sourceMessageId="a4", sourceRef="conversation:conv-1"))
        restarted.buildDiariesForDate("u", day)
        val pausedStory = restarted.diaryDay("u", day).entries.single { it.kind == DiaryKind.MY_STORY }
        assertEquals(storyLate.version, pausedStory.version)
        assertFalse(pausedStory.content.contains("паузы"))
        restarted.pauseDiary("u", DiaryKind.MY_STORY, false)
        restarted.buildDiariesForDate("u", day)
        assertTrue(restarted.diaryDay("u", day).entries.single { it.kind == DiaryKind.MY_STORY }.content.contains("паузы"))

        // Hide only My Story entry: source and Afina diary remain.
        restarted.hideDiaryEntry("u", day, DiaryKind.MY_STORY, true)
        assertFalse(restarted.review("u", "day", day, DiaryKind.MY_STORY).text.contains("разобрать почту"))
        assertTrue(restarted.diaryDay("u", day).entries.none { it.kind == DiaryKind.MY_STORY })
        assertTrue(restarted.diaryDay("u", day).entries.any { it.kind == DiaryKind.AFINA_DIARY })
        assertTrue(restarted.timeline("u", date = day).events.any { it.id == ownerEvent.id })
        restarted.hideDiaryEntry("u", day, DiaryKind.MY_STORY, false)

        // Search, time and archive filters.
        assertTrue(restarted.search("u", "отчёт").any { it.id == ownerEvent.id })
        assertTrue(restarted.search("u", "отчёт", from = ms("2026-12-14T09:00:00Z"), to = ms("2026-12-14T09:02:00Z")).any { it.id == ownerEvent.id })
        restarted.archiveEvent("u", assistantEvent.id, true)
        assertFalse(restarted.search("u", "чек-лист").any { it.id == assistantEvent.id })
        assertTrue(restarted.search("u", "чек-лист", includeArchived = true).any { it.id == assistantEvent.id })
        restarted.archiveEvent("u", assistantEvent.id, false)

        // Correction changes source date/content and updates affected diary days.
        val corrected = restarted.correctEpisode("u", ownerEvent.id, newEventAt = ms("2026-12-15T10:00:00Z"),
            newContent = "Я закончил важный отчёт и показал его команде.", reason = "Исправлена дата события")!!
        assertEquals("2026-12-15", corrected.localDate)
        assertFalse(restarted.timeline("u", date = day).events.any { it.id == ownerEvent.id })
        assertTrue(restarted.timeline("u", date = "2026-12-15").events.any { it.id == ownerEvent.id })
        val correctedDay = restarted.ensureDiariesForDate("u", "2026-12-15")
        assertTrue(correctedDay.entries.single { it.kind == DiaryKind.MY_STORY }.content.contains("показал его команде"))
        assertFalse(restarted.diaryDay("u", day).entries.singleOrNull { it.kind == DiaryKind.MY_STORY }?.content?.contains("важный отчёт и решил") == true)

        // Year -> day -> source review keeps provenance and shows the corrected day.
        val year = restarted.review("u", "year", "2026-12-31", DiaryKind.MY_STORY)
        assertEquals("ok", year.status)
        val yearDay = year.days.firstOrNull { it.date == "2026-12-15" }
        assertNotNull(yearDay)
        assertTrue(yearDay!!.linkedEventIds.contains(ownerEvent.id))
        val month = restarted.review("u", "month", "2026-12-31", DiaryKind.MY_STORY)
        assertTrue(month.days.any { it.date == "2026-12-15" })
        val week = restarted.review("u", "week", "2026-12-17", DiaryKind.MY_STORY)
        assertTrue(week.days.any { it.date == "2026-12-15" })

        // Gap vs day without significant events.
        now = ms("2026-12-20T10:05:00Z")
        restarted.ingestMessage("u", "conv-gap", "sys-1", "system", "Служебная строка без событий.", ms("2026-12-20T10:00:00Z"))
        val emptyDay = restarted.review("u", "day", "2026-12-20", DiaryKind.MY_STORY)
        assertEquals("empty", emptyDay.status)
        val missingDay = restarted.review("u", "day", "2026-12-25", DiaryKind.MY_STORY)
        assertEquals("gap", missingDay.status)
        restarted.recordSourceGap("u", "conversation", "conv-1", ms("2026-12-21T00:00:00Z"), ms("2026-12-22T00:00:00Z"), "app_was_offline")
        val gapWeek = restarted.review("u", "week", "2026-12-22", DiaryKind.MY_STORY)
        assertEquals("gap", gapWeek.status)
        assertTrue(gapWeek.gaps.isNotEmpty())

        // Delete episode: removed from timeline, search, both diaries, reviews and opinion grounds.
        val linkedEvent = restarted.recordEvent("u", input("Я сам выбрал этот путь и очень им горжусь.", "2026-12-16T10:00:00Z", kind="decision", conversationId="conv-1", sourceMessageId="a20")).event!!
        val opinion = restarted.recordOpinion("u", "Люблю ли я этот путь?", "Да, этот путь мне подходит.",
            evidence = listOf(linkedEvent.id to OpinionStance.SUPPORT))
        restarted.buildDiariesForDate("u", "2026-12-16")
        assertTrue(restarted.review("u", "day", "2026-12-16", DiaryKind.MY_STORY).text.contains("горжусь"))
        val del = restarted.forgetEpisode("u", linkedEvent.id)
        assertTrue(del.removedEvent)
        assertTrue(restarted.timeline("u", query = "горжусь").events.isEmpty())
        assertTrue(restarted.search("u", "горжусь").isEmpty())
        assertFalse(restarted.review("u", "day", "2026-12-16", DiaryKind.MY_STORY).text.contains("горжусь"))
        assertFalse(restarted.review("u", "day", "2026-12-16", DiaryKind.AFINA_DIARY).text.contains("горжусь"))
        assertTrue(restarted.diaryDay("u", "2026-12-16").entries.none { it.linkedEventIds.contains(linkedEvent.id) })
        val opAfter = restarted.opinion("u", opinion.id)!!
        assertEquals("retracted", opAfter.opinion.status)
        assertFalse(restarted.context("u", "local", 8000).text.contains("этот путь мне подходит"))

        // Excluding a conversation retracts all derived outputs and survives restart/reprocessing.
        val secretConv = "conv-private"
        val privateEvent = restarted.recordEvent("u", input("Уникальная фраза про закрытый разговор для проверки.", "2026-12-17T10:00:00Z",
            kind="life_event", conversationId = secretConv, sourceMessageId = "private-1", sourceRef = "conversation:$secretConv")).event!!
        restarted.recordOpinion("u", "Закрытый разговор", "Закрытый разговор важен.",
            evidence = listOf(privateEvent.id to OpinionStance.SUPPORT))
        restarted.buildDiariesForDate("u", "2026-12-17")
        restarted.setSourceCloudAllowed("u", "conversation:$secretConv", false)
        assertTrue(restarted.forgetCandidates("u", "закрытый разговор").isNotEmpty())
        var excludedCallback: String? = null
        val afterExclusion = service(store, onExcluded = { _, c -> excludedCallback = c })
        afterExclusion.excludeConversation("u", secretConv, "owner_optout")
        assertEquals(secretConv, excludedCallback)
        val recreated = service(store)
        assertTrue(recreated.timeline("u").events.none { it.id == privateEvent.id })
        assertTrue(recreated.search("u", "закрытый разговор").isEmpty())
        assertFalse(recreated.context("u", "local", 8000).text.contains("закрытый разговор"))
        assertFalse(recreated.review("u", "day", "2026-12-17", DiaryKind.MY_STORY).text.contains("закрытый разговор"))
        assertFalse(recreated.review("u", "day", "2026-12-17", DiaryKind.AFINA_DIARY).text.contains("закрытый разговор"))
        assertTrue(recreated.activeOpinions("u").none { it.statement.contains("Закрытый разговор важен") })
        val reimport = recreated.recordEvent("u", input("Уникальная фраза про закрытый разговор для проверки.", "2026-12-17T10:00:00Z",
            kind="life_event", conversationId = secretConv, sourceMessageId = "private-1", sourceRef = "conversation:$secretConv"))
        assertFalse(reimport.created)
        assertTrue(reimport.reason == "tombstoned" || reimport.reason == "conversation_optout")
        assertFalse(recreated.context("u", "local", 8000).text.contains("Уникальная фраза"))
    }

    // ---------------------------------------------- acceptance regressions 2.x

    @Test fun regression_deletedEpisodeDoesNotReturnViaDecisionExperienceDiaryOrQueue() {
        val store = MemoryStore()
        var svc = service(store)
        val day = "2026-12-14"
        val ts = ms("2026-12-14T10:00:00Z")
        now = ms("2026-12-14T10:05:00Z")
        val msg = svc.ingestMessage("u", "conv-1", "msg-1", "user",
            "Уникальная метка ЭПИЗОД-901: я выбрал новый план.", ts)
        assertTrue(msg.created)
        val ev = svc.timeline("u", query = "ЭПИЗОД-901").events.single()
        svc.recordDecision("u", "Уникальная метка ЭПИЗОД-901", "Выбрать новый план",
            sourceEventId = ev.id, decidedAt = ts + 60_000)
        svc.recordExperience("u", "proposal", "Уникальная метка ЭПИЗОД-901",
            "Попробовать новый план", sourceEventId = ev.id, proposedAt = ts + 120_000)
        // Independent records must survive deletion of the unrelated episode.
        svc.recordDecision("u", "Независимое решение", "Оставить как есть", decidedAt = ts + 180_000)
        svc.recordExperience("u", "proposal", "Независимый опыт", "Проверить отдельно", proposedAt = ts + 240_000)
        svc.buildDiariesForDate("u", day)
        assertTrue(svc.review("u", "day", day, DiaryKind.MY_STORY).text.contains("ЭПИЗОД-901"))

        val forgotten = svc.forgetEpisode("u", ev.id)
        assertTrue(forgotten.removedEvent)
        assertTrue(svc.decisions("u", query = "ЭПИЗОД-901").isEmpty())
        assertTrue(svc.experiences("u").none { it.topic.contains("ЭПИЗОД-901") })
        assertTrue(svc.decisions("u").any { it.title == "Независимое решение" })
        assertTrue(svc.experiences("u").any { it.topic == "Независимый опыт" })
        assertFalse(svc.review("u", "day", day, DiaryKind.MY_STORY).text.contains("ЭПИЗОД-901"))
        assertFalse(svc.review("u", "day", day, DiaryKind.AFINA_DIARY).text.contains("ЭПИЗОД-901"))

        // Restart on the same encrypted store, then rebuild the same day.
        val reopened = service(store)
        reopened.buildDiariesForDate("u", day)
        assertTrue(reopened.decisions("u").none { it.title.contains("ЭПИЗОД-901") })
        assertTrue(reopened.experiences("u").none { it.topic.contains("ЭПИЗОД-901") })
        assertFalse(reopened.review("u", "day", day, DiaryKind.MY_STORY).text.contains("ЭПИЗОД-901"))
        assertTrue(reopened.review("u", "day", day, DiaryKind.MY_STORY).text.contains("Оставить как есть"))
        assertTrue(reopened.search("u", "ЭПИЗОД-901").isEmpty())

        // Queue/re-extraction reads the same message records again.
        assertTrue(reopened.shouldSkipMessage("u", "conv-1", "msg-1", "Уникальная метка ЭПИЗОД-901: я выбрал новый план."))
        assertFalse(reopened.shouldSkipMessage("u", "conv-1", "msg-other", "Независимое сообщение."))
        val reingest = reopened.ingestMessage("u", "conv-1", "msg-1", "user",
            "Уникальная метка ЭПИЗОД-901: я выбрал новый план.", ts)
        assertFalse(reingest.created)
        assertEquals("tombstoned", reingest.reason)
        reopened.buildDiariesForDate("u", day)
        assertFalse(reopened.review("u", "day", day, DiaryKind.MY_STORY).text.contains("ЭПИЗОД-901"))
        assertFalse(reopened.review("u", "day", day, DiaryKind.AFINA_DIARY).text.contains("ЭПИЗОД-901"))

        // Separate run for conversation exclusion: dependent records must not return either.
        val exclStore = MemoryStore()
        var excl = service(exclStore)
        val ts2 = ms("2026-12-15T10:00:00Z")
        now = ms("2026-12-15T10:05:00Z")
        excl.ingestMessage("u3", "conv-excl", "mx-1", "user",
            "Уникальная метка ИСКЛЮЧЕНО-902: обсудили планы.", ts2)
        val ev2 = excl.timeline("u3", query = "ИСКЛЮЧЕНО-902").events.single()
        excl.recordDecision("u3", "ИСКЛЮЧЕНО-902", "Обсудить планы", sourceEventId = ev2.id, decidedAt = ts2 + 60_000)
        excl.recordExperience("u3", "proposal", "ИСКЛЮЧЕНО-902", "Обсудить планы", sourceEventId = ev2.id, proposedAt = ts2 + 120_000)
        excl.recordDecision("u3", "Свободное решение", "Не менять", decidedAt = ts2 + 180_000)
        excl.buildDiariesForDate("u3", "2026-12-15")
        assertTrue(excl.review("u3", "day", "2026-12-15", DiaryKind.MY_STORY).text.contains("ИСКЛЮЧЕНО-902"))
        excl.excludeConversation("u3", "conv-excl", "owner_optout")
        excl = service(exclStore)
        excl.buildDiariesForDate("u3", "2026-12-15")
        assertTrue(excl.decisions("u3", query = "ИСКЛЮЧЕНО-902").isEmpty())
        assertTrue(excl.experiences("u3").none { it.topic.contains("ИСКЛЮЧЕНО-902") })
        assertTrue(excl.decisions("u3").any { it.title == "Свободное решение" })
        assertFalse(excl.review("u3", "day", "2026-12-15", DiaryKind.MY_STORY).text.contains("ИСКЛЮЧЕНО-902"))
        assertFalse(excl.review("u3", "day", "2026-12-15", DiaryKind.AFINA_DIARY).text.contains("ИСКЛЮЧЕНО-902"))
        val reingest2 = excl.ingestMessage("u3", "conv-excl", "mx-1", "user",
            "Уникальная метка ИСКЛЮЧЕНО-902: обсудили планы.", ts2)
        assertTrue(excl.shouldSkipMessage("u3", "conv-excl", "mx-1", "Уникальная метка ИСКЛЮЧЕНО-902: обсудили планы."))
        assertFalse(reingest2.created)
        assertTrue(reingest2.reason == "conversation_optout" || reingest2.reason == "tombstoned")
        excl.buildDiariesForDate("u3", "2026-12-15")
        assertFalse(excl.review("u3", "day", "2026-12-15", DiaryKind.MY_STORY).text.contains("ИСКЛЮЧЕНО-902"))
    }

    @Test fun stage25_intentionsOpenQuestionsAndArchiveStayDistinct() {
        val store = MemoryStore()
        val svc = service(store)
        now = ms("2026-12-18T09:00:00Z")
        val q = svc.ingestMessage("u", "conv-1", "m-q", "user", "Я хочу выяснить, почему мастерская пока не открылась.", ms("2026-12-18T09:00:00Z")).event!!
        val intent = svc.ingestMessage("u", "conv-1", "m-p", "user", "Я планирую весной открыть мастерскую.", ms("2026-12-18T09:01:00Z")).event!!
        assertEquals("open_question", q.kind)
        assertEquals("plan", intent.kind)
        assertEquals(listOf(intent.id), svc.timeline("u", kind = "plan").events.map { it.id })
        assertEquals(listOf(q.id), svc.timeline("u", kind = "open_question").events.map { it.id })
        val story = svc.ensureDiariesForDate("u", "2026-12-18").entries.single { it.kind == DiaryKind.MY_STORY }
        assertTrue(story.content.contains("мастерская пока не открылась"))
        assertTrue(story.content.contains("планирую весной открыть мастерскую"))
        // Archive stays searchable only when explicitly requested and never surfaces in context/diaries.
        now = ms("2026-12-18T09:05:00Z")
        assertTrue(svc.archiveEvent("u", intent.id, true))
        assertTrue(svc.timeline("u").events.none { it.id == intent.id })
        assertTrue(svc.timeline("u", includeArchived = true).events.any { it.id == intent.id && it.status == "archived" })
        assertTrue(svc.search("u", "мастерскую", kinds = setOf("event")).isEmpty())
        assertTrue(svc.search("u", "мастерскую", kinds = setOf("event"), includeArchived = true).any { it.id == intent.id })
        assertFalse(svc.context("u", "local", 8000).text.contains("планирую весной"))
        svc.buildDiariesForDate("u", "2026-12-18")
        assertFalse(svc.diaryDay("u", "2026-12-18").entries.single { it.kind == DiaryKind.MY_STORY }.content.contains("планирую весной"))
    }

    @Test fun regression_cloudContextRebuildsOpinionWithoutBlockedSourceDetail() {
        val store = MemoryStore()
        val svc = service(store)
        now = ms("2026-12-17T12:00:00Z")
        fun ev(content: String, day: String, conv: String): String =
            svc.recordEvent("u", input(content, "${day}T10:00:00Z", sourceMessageId = "$conv-$day",
                conversationId = conv, sourceRef = "conversation:$conv")).event!!.id
        val e1 = ev("Уникальная деталь ЗАКРЫТО-555: люблю утренние прогулки.", "2026-12-01", "conv-1")
        val e2 = ev("Подтверждение из второго разговора.", "2026-12-02", "conv-2")
        val e3 = ev("Подтверждение из третьего разговора.", "2026-12-03", "conv-3")
        val e4 = ev("Подтверждение из четвёртого разговора.", "2026-12-04", "conv-4")
        val mention = svc.addMention("u", e1, "retelling", "Пересказ детали ЗАКРЫТО-555", "retell-opinion-1")!!
        val op = svc.recordOpinion("u", "Какой вывод?", "Вывод: деталь ЗАКРЫТО-555 подтверждается.",
            evidence = listOf(e1 to OpinionStance.SUPPORT, mention.id to OpinionStance.SUPPORT,
                e2 to OpinionStance.SUPPORT, e3 to OpinionStance.SUPPORT, e4 to OpinionStance.SUPPORT),
            ownerPosition = "Пока не уверен.", changeCondition = "Новые подтверждённые данные.")
        assertEquals(4, op.supportCount)
        val disagreed = svc.respondOpinion("u", op.id, "disagree", "Я не согласен с таким выводом.", ms("2026-12-17T12:10:00Z"))!!
        assertTrue(disagreed.statement.contains("ЗАКРЫТО-555"))

        // Local use stays fully available.
        val local = svc.opinion("u", disagreed.id, "local")!!
        assertTrue(local.explanation.contains("ЗАКРЫТО-555"))
        assertEquals(4, local.opinion.supportCount)
        assertTrue(svc.context("u", "local", 8000).text.contains("ЗАКРЫТО-555"))

        // One source is closed for cloud: its detail must not survive in the cloud opinion text.
        svc.setSourceCloudAllowed("u", "conversation:conv-1", false)
        val cloud = svc.opinion("u", disagreed.id, "cloud")!!
        assertFalse(cloud.opinion.statement.contains("ЗАКРЫТО-555"))
        assertFalse(cloud.shortText.contains("ЗАКРЫТО-555"))
        assertFalse(cloud.explanation.contains("ЗАКРЫТО-555"))
        assertTrue(cloud.history.none { it.statement.contains("ЗАКРЫТО-555") })
        assertTrue(cloud.evidenceEvents.none { it.first.id == e1 })
        assertEquals(3, cloud.opinion.supportCount)
        val ctxCloud = svc.context("u", "cloud", 8000).text
        assertFalse(ctxCloud.contains("ЗАКРЫТО-555"))
        assertTrue(ctxCloud.contains("Подтверждение из второго разговора"))
        assertTrue(cloud.opinion.statement.isNotBlank())
    }
}
