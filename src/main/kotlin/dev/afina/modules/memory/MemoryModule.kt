package dev.afina.modules.memory

import dev.afina.core.integrations.*
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryOrigin
import dev.afina.core.memory.MemoryPrivacyFilter
import dev.afina.core.memory.MemorySensitivity
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.Operation
import dev.afina.core.model.PermissionDecision
import dev.afina.core.model.ResourceRef
import dev.afina.core.model.Risk
import dev.afina.core.security.PermissionManager
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private fun JsonObject.boolArg(name: String): Boolean? =
    stringArg(name)?.trim()?.lowercase()?.let {
        when (it) {
            "true", "1", "yes", "да" -> true
            "false", "0", "no", "нет" -> false
            else -> null
        }
    }

/**
 * Personal memory. The module owns memory policy; the core only routes a call
 * and validates arguments. Extraction stays asynchronous and is not exposed as
 * a tool.
 */
class MemoryModule(
    private val data: ModuleData,
    private val repository: ModuleMemoryRepository,
    private val manager: MemoryManager,
    private val retrieval: MemoryRetrieval,
    private val permissionManager: PermissionManager,
    override val manifest: ModuleManifest,
    private val chronicle: ChronicleService? = null,
) : BuiltinModule {

    override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? {
        val userId = context.userId ?: return PermissionDecision(false, false, "user_required")
        if ("client.direct" in tool.permissions) {
            val level = context.principal.authLevel
            if (context.request != null || context.cloudTarget || context.principal.userId != userId ||
                level !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return PermissionDecision(false, false, "client_required")
            if (tool.name in setOf("memory_edit", "memory_delete") && level != AuthLevel.STRONG) {
                return PermissionDecision(false, false, "step_up_required")
            }
        }
        val action = when (tool.name) {
            "memory_items", "memory_search", "memory_profile", "memory_project", "memory_why",
            "memory_timeline", "memory_review", "memory_diary", "memory_decisions", "memory_experience_log",
            "memory_opinion" -> Operation.READ
            "memory_forget", "memory_delete", "memory_forget_episode" -> Operation.DELETE
            else -> Operation.WRITE
        }
        val risk = if (tool.name in setOf("memory_forget", "memory_delete", "memory_forget_episode")) Risk.HIGH else Risk.LOW
        return permissionManager.check(
            context.principal,
            context.request?.speakerIdentity?.status,
            action,
            ResourceRef("personal_memory", ownerUserId = userId, risk = risk),
        )
    }

    override fun confirmationPrompt(context: ToolCallContext, tool: ToolManifest): String =
        when (tool.name) {
            "memory_forget" -> "Удалить воспоминание${context.args.stringArg("content")?.let { " «${it.take(80)}»" } ?: ""}? Подтвердите на авторизованном клиенте."
            "memory_forget_episode" -> buildString {
                append("Удалить эпизод из истории, обоих дневников, поиска и оснований мнений?")
                context.args.stringArg("query")?.takeIf { it.isNotBlank() }?.let { append(" Запрос: «${it.take(80)}».") }
                append(" Оригинал в другом сервисе или чате не удаляется. Подтвердите на авторизованном клиенте.")
            }
            "memory_remember" -> "Сохранить «${context.args.stringArg("content")?.take(120) ?: "факт"}» в личную память? Подтвердите на авторизованном клиенте."
            else -> "Голосовая операция с личной памятью требует подтверждения на авторизованном клиенте."
        }

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val userId = context.userId ?: return ToolCallResult.failure("permission_denied", "Сначала войдите в аккаунт.")
        return when (tool.name) {
            "memory_items" -> items(context, userId)
            "memory_add" -> remember(context, userId, createOnly = true)
            "memory_edit", "memory_delete" -> change(context, userId, tool.name == "memory_edit")
            "memory_search" -> search(context, userId)
            "memory_write" -> write(context, userId)
            "memory_remember" -> remember(context, userId)
            "memory_forget" -> forget(context, userId)
            "memory_profile" -> profile(userId)
            "memory_project" -> projects(userId)
            "memory_why" -> why(context, userId)
            "memory_optout" -> optout(context, userId)
            "memory_correct" -> memoryCorrect(context, userId)
            "memory_timeline" -> timelineTool(context, userId)
            "memory_review" -> reviewTool(context, userId)
            "memory_diary" -> diaryTool(context, userId)
            "memory_decisions" -> decisionsTool(context, userId)
            "memory_experience_log" -> experienceLogTool(context, userId)
            "memory_opinion" -> opinionTool(context, userId)
            "memory_opinion_update" -> opinionUpdateTool(context, userId)
            "memory_episode_control" -> episodeControlTool(context, userId)
            "memory_forget_episode" -> forgetEpisodeTool(context, userId)
            else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент памяти.")
        }
    }

    // ------------------------------------------------------- existing editor

    private fun items(context: ToolCallContext, userId: String): ToolCallResult {
        val offset = context.args.intArg("offset") ?: 0
        val query = context.args.stringArg("query")?.trim().orEmpty()
        val page = repository.personalPage(userId, query, offset, 21)
        return ToolCallResult(true, "ok", buildJsonObject {
            put("items", buildJsonArray {
                for (item in page.take(20)) add(buildJsonObject {
                    put("id", item.id)
                    put("content", item.content)
                    put("version", item.version)
                    put("origin", item.origin.name)
                    put("type", item.type)
                    put("updatedAt", item.updatedAt)
                })
            })
            if (page.size > 20) put("nextOffset", offset + 20)
        })
    }

    private fun change(context: ToolCallContext, userId: String, edit: Boolean): ToolCallResult {
        val id = context.args.stringArg("id").orEmpty()
        val version = context.args.intArg("version") ?: return ToolCallResult.failure("invalid_args", "Нет версии факта.")
        val content = if (edit) context.args.stringArg("content")?.trim().orEmpty() else null
        if (content != null && (content.length !in 3..2000 || MemoryPrivacyFilter.sensitivityOf(content) == MemorySensitivity.SECRET)) {
            return ToolCallResult.failure("invalid_args", "Проверьте длину факта и уберите секретные данные.")
        }
        if (!manager.changePersonal(userId, id, version, content)) {
            return ToolCallResult.failure("record_changed", "Запись изменилась или недоступна. Обновите список.")
        }
        retrieval.invalidate()
        return ToolCallResult(true, if (edit) "Факт изменён" else "Факт удалён")
    }

    private suspend fun search(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty()
        if (query.isBlank()) return ToolCallResult.failure("invalid_args", "Что найти в памяти?")
        val limit = (context.args.intArg("limit") ?: 5).coerceIn(1, 10)
        val results = retrieval.search(userId, query, "personal", limit, includeFamily = false)
        val visible = if (context.cloudTarget) {
            results.filter {
                CloudTransferPolicy.canSend(repository, userId, it.item) &&
                    MemoryPrivacyFilter.safeForCloud(it.item.content)
            }
        } else {
            results
        }
        if (visible.isEmpty()) return ToolCallResult(true, "no_relevant_memories")
        return ToolCallResult(true, visible.joinToString("\n") { r ->
            "- ${r.item.content.take(220)} (source=${r.item.sourceId ?: "unknown"}, score=${"%.3f".format(r.score)})"
        })
    }

    private fun write(context: ToolCallContext, userId: String): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        if (content.length < 3) return ToolCallResult.failure("invalid_args", "content_required")
        val type = context.args.stringArg("type")?.takeIf { it in setOf("fact", "preference", "project", "goal") } ?: "fact"
        val key = "agent:" + MemoryPrivacyFilter.normalize(content).replace(Regex("\\s+"), "-").take(80)
        val candidate = MemoryCandidate(
            id = "cand_tool_" + UUID.randomUUID().toString().take(10), space = "personal", ownerUserId = userId,
            type = type, recordKey = key, content = content.take(300), structured = null,
            confidence = 0.5f, salience = 0.4f, sensitivity = MemorySensitivity.NORMAL,
            origin = MemoryOrigin.ASSISTANT_INFERENCE, sourceId = "tool:memory_write", createdAt = System.currentTimeMillis(),
        )
        val id = repository.addCandidate(candidate)
        return ToolCallResult(true, "candidate_queued:$id")
    }

    private fun remember(context: ToolCallContext, userId: String, createOnly: Boolean = false): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        val sensitivity = MemoryPrivacyFilter.sensitivityOf(content)
        if (content.length < 3 || sensitivity == MemorySensitivity.SECRET) {
            return ToolCallResult.failure("invalid_args", "Укажите факт от трёх символов без секретных данных.")
        }
        val key = if (createOnly) "manual:" + data.random(16) else "manual:" + content.lowercase().replace('ё', 'е')
            .replace(Regex("[^а-яa-z0-9]+"), "-").trim('-').take(80)
        val applied = manager.apply(userId, MemoryCandidate(
            id = "cand_" + data.random(12), space = "personal", ownerUserId = userId,
            type = "fact", recordKey = key, content = content, structured = null,
            confidence = 1.0f, salience = 0.8f, sensitivity = sensitivity,
            origin = MemoryOrigin.USER_STATED, sourceId = "src_manual", createdAt = System.currentTimeMillis(),
        ), createOnly = createOnly)
        if (applied.recordId == null) return ToolCallResult.failure("not_saved", "Факт не сохранён. Проверьте запись.")
        return ToolCallResult(true, "Запомнил: $content")
    }

    private suspend fun forget(context: ToolCallContext, userId: String): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        if (content.length < 2) return ToolCallResult(true, "Что именно забыть?")
        val hits = retrieval.search(userId, content, "personal", 5, includeFamily = false)
        if (hits.isEmpty()) return ToolCallResult(true, "Не нашёл такую запись. Ничего не удалил.")
        if (hits.size > 1 && hits[0].score - hits[1].score < 0.15) {
            return ToolCallResult(
                true,
                "Нашёл несколько записей: " + hits.take(3).joinToString("; ") { it.item.content.take(80) } + ". Уточните.",
            )
        }
        val item = hits.first().item
        if (item.ownerUserId != userId) return ToolCallResult(true, "Запись принадлежит другому пространству. Ничего не удалил.")
        return if (repository.deleteCascade(item.id, userId)) {
            ToolCallResult(true, "Забыл: ${item.content.take(120)}")
        } else {
            ToolCallResult(true, "Не удалось удалить запись.")
        }
    }

    private fun profile(userId: String): ToolCallResult {
        val attrs = repository.listAttributes(userId)
        val facts = if (attrs.isNotEmpty()) {
            attrs.take(20).joinToString("\n") { "— ${it.value}" }
        } else {
            repository.listItems("personal", userId, limit = 10)
                .filter { it.contextAllowed && it.sensitivity != MemorySensitivity.SECRET && it.content.isNotBlank() && it.origin != MemoryOrigin.ASSISTANT_INFERENCE }
                .joinToString("\n") { "— ${it.content.take(240)}" }
        }
        val opinions = chronicle?.activeOpinions(userId).orEmpty()
            .filter { it.status != "retracted" && it.statement.isNotBlank() }
        val parts = mutableListOf<String>()
        parts += if (facts.isBlank()) "Что известно из твоих слов и подтверждённых данных: пока ничего." else "Что известно из твоих слов и подтверждённых данных:\n$facts"
        if (opinions.isNotEmpty()) {
            parts += "Что я предполагаю (мои оценки, не факты; их можно оспорить):\n" + opinions.take(5).joinToString("\n") { o ->
                "— ${o.statement.take(240)} [версия ${o.version}, ${o.status}]"
            }
        } else {
            parts += "Отдельных предположений или оценок пока нет."
        }
        return ToolCallResult(true, parts.joinToString("\n\n"))
    }

    private fun projects(userId: String): ToolCallResult {
        val projects = repository.listProjects(userId)
        val decisions = chronicle?.decisions(userId, limit = 8).orEmpty()
        val experiences = chronicle?.experiences(userId).orEmpty()
        if (projects.isEmpty() && decisions.isEmpty() && experiences.isEmpty()) {
            return ToolCallResult(true, "Активных проектов в памяти нет.")
        }
        return ToolCallResult(true, buildString {
            if (projects.isNotEmpty()) {
                append("Проекты:\n")
                append(projects.take(8).joinToString("\n") { "— ${it.name}: ${it.goal.ifBlank { it.description }}" })
            }
            if (decisions.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("Решения:\n")
                append(decisions.take(5).joinToString("\n") { "— ${it.title}: ${it.chosenOption}" })
            }
            if (experiences.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("Опыт и проверки:\n")
                append(experiences.take(5).joinToString("\n") { "— ${it.topic.ifBlank { it.content.take(80) }} (${it.state}, ${it.outcome})" })
            }
        })
    }

    private suspend fun why(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty()
            .ifBlank { context.request?.content.orEmpty() }
        val op = chronicle?.activeOpinions(userId).orEmpty().firstOrNull { o ->
            val q = ChronicleHashing.normalizeContent(query)
            q.isNotBlank() && (ChronicleHashing.normalizeContent(o.question).contains(q) ||
                q.contains(ChronicleHashing.normalizeContent(o.question)) ||
                ChronicleHashing.normalizeContent(o.statement).contains(q))
        }
        if (op != null) {
            chronicle?.opinion(userId, op.id, "local", includeHistory = false)?.let { view ->
                return ToolCallResult(true, view.explanation)
            }
        }
        chronicle?.let { c ->
            val timeline = c.timeline(userId, query = query, includeHistorical = true, limit = 5)
            if (timeline.events.isNotEmpty()) {
                val gaps = c.coverage(userId).flatMap { it.gaps }
                return ToolCallResult(true, buildString {
                    append("Доступные источники и даты:\n")
                    append(timeline.events.joinToString("\n") {
                        "— ${it.localDate}: ${it.content.take(160)} (автор: ${it.author.name.lowercase()}, источник: ${it.sourceRef ?: "не указан"}, id=${it.id}, статус=${it.status})"
                    })
                    if (gaps.isNotEmpty()) append("\nПробелы в данных: ${gaps.size}.")
                })
            }
        }
        val hits = retrieval.search(userId, query, "personal", 3, false)
        if (hits.isEmpty()) return ToolCallResult(true, "Не могу назвать конкретный источник: подходящей записи нет.")
        return ToolCallResult(true, "Ближайшие записи и источники:\n" + hits.joinToString("\n") {
            "— ${it.item.content.take(100)} (источник: ${it.item.sourceId ?: "нет"}, ${Instant.ofEpochMilli(it.item.updatedAt)})"
        })
    }

    private fun optout(context: ToolCallContext, userId: String): ToolCallResult {
        val sessionId = context.sessionId ?: context.request?.sessionId
        val conv = sessionId?.let { data.conversationForSession(it, userId, context.request?.deviceId) }
        if (conv != null) chronicle?.excludeConversation(userId, conv, "memory_optout")
        context.sessionId?.let { data.putSetting("memory_optout:$it", "1") }
        if (sessionId != null) data.putSetting("memory_optout:session:$sessionId", "1")
        if (conv != null) data.putSetting("memory_optout:$conv", "1")
        retrieval.invalidate()
        return ToolCallResult(true, "Хорошо, этот разговор не будет использован для долговременной памяти; его вклад в историю, дневники и мнения отозван.")
    }

    private fun memoryCorrect(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty().ifBlank { context.request?.content.orEmpty() }
        val hits = chronicle?.timeline(userId, query = query, limit = 5)?.events.orEmpty()
        if (hits.size == 1) {
            return ToolCallResult(true, "Нашла эпизод ${hits[0].id} от ${hits[0].localDate}: «${hits[0].title}». Чтобы исправить дату или текст, используйте управление историей; ошибка сохранится как прежняя версия.", buildJsonObject {
                put("eventId", hits[0].id); put("date", hits[0].localDate)
            })
        }
        if (hits.size > 1) {
            return ToolCallResult(true, "Нашла несколько эпизодов — уточните, какой исправить:\n" + hits.joinToString("\n") {
                "— id=${it.id}, ${it.localDate}: ${it.title}"
            })
        }
        return ToolCallResult(true, "Скажите исправление в форме «Запомни, что …» или укажите эпизод в разделе «Память».")
    }

    // ------------------------------------------------------------- chronicle

    private fun requireChronicle(): ChronicleService? = chronicle

    private fun timelineJson(events: List<ChronicleEvent>, coverage: List<SourceCoverage>, gaps: List<SourceGap>) = buildJsonObject {
        put("events", buildJsonArray {
            for (e in events) add(buildJsonObject {
                put("id", e.id); put("date", e.localDate); put("eventAt", e.eventAt); put("kind", e.kind)
                put("title", e.title); put("content", e.content); put("author", e.author.name.lowercase())
                put("origin", e.origin); put("status", e.status); put("sourceRef", e.sourceRef ?: "")
                put("projectId", e.projectId ?: ""); put("pinned", e.pinned); put("adviceAllowed", e.adviceAllowed)
                put("validFrom", e.validFrom ?: e.eventAt); put("validTo", e.validTo)
            })
        })
        put("coverage", buildJsonArray {
            for (c in coverage) add(buildJsonObject {
                put("sourceKind", c.sourceKind); put("sourceRef", c.sourceRef)
                put("firstAt", c.firstAt); put("lastAt", c.lastAt); put("lastSuccessAt", c.lastSuccessAt)
                put("gaps", c.gaps.size)
            })
        })
        put("gaps", buildJsonArray { for (g in gaps) add(buildJsonObject {
            put("from", g.from); put("to", g.to); put("reason", g.reason)
        }) })
    }

    private fun timelineTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Хронология недоступна.")
        val query = context.args.stringArg("query")?.trim()?.takeIf { it.isNotBlank() }
            ?: if (context.intent == "memory.timeline") context.request?.content else null
        val res = c.timeline(
            userId = userId,
            date = context.args.stringArg("date")?.trim()?.takeIf { it.isNotBlank() },
            kind = context.args.stringArg("kind")?.trim()?.takeIf { it.isNotBlank() },
            projectId = context.args.stringArg("projectId")?.trim()?.takeIf { it.isNotBlank() },
            query = query,
            includeHistorical = context.args.boolArg("includeHistorical") == true,
            includeArchived = context.args.boolArg("includeArchived") == true,
            limit = (context.args.intArg("limit") ?: 30).coerceIn(1, 100),
        )
        val text = if (res.events.isEmpty()) "В разрешённой истории нет подходящих событий." else buildString {
            append("События (${res.events.size}):\n")
            append(res.events.joinToString("\n") { e ->
                "— ${e.localDate} [${e.kind}; ${e.author.name.lowercase()}; ${e.status}] ${e.title.take(160)} (id=${e.id}${e.sourceRef?.let { ", источник=$it" } ?: ""})"
            })
            val gaps = c.coverage(userId).flatMap { it.gaps }
            if (gaps.isNotEmpty()) append("\nПробелы в данных: ${gaps.size}.")
        }
        return ToolCallResult(true, text, timelineJson(res.events, res.coverage, res.gaps))
    }

    private fun reviewTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Хронология недоступна.")
        val scope = context.args.stringArg("scope")?.lowercase()?.takeIf { it in setOf("day", "week", "month", "year") }
            ?: context.args.stringArg("period")?.lowercase()?.takeIf { it in setOf("day", "week", "month", "year") } ?: "week"
        val date = context.args.stringArg("date")?.trim()?.takeIf { it.isNotBlank() }
        val diaryArg = context.args.stringArg("diary")?.trim()?.lowercase()
        val diary = when (diaryArg) {
            "my_story" -> DiaryKind.MY_STORY
            "afina_diary" -> DiaryKind.AFINA_DIARY
            else -> if (diaryArg == null && context.intent == "memory.review.week") DiaryKind.MY_STORY else null
        }
        val res = c.review(userId, scope, date, diary)
        val dayArray = buildJsonArray {
            for (d in res.days) {
                val entryArray = buildJsonArray {
                    for (e in d.entries) {
                        add(buildJsonObject {
                            put("id", e.id)
                            put("kind", e.kind.wire)
                            put("title", e.title)
                            put("content", e.content)
                            put("userAdditions", e.userAdditions)
                            put("linkedEventIds", buildJsonArray { e.linkedEventIds.forEach { add(JsonPrimitive(it)) } })
                        })
                    }
                }
                add(buildJsonObject {
                    put("date", d.date)
                    put("linkedEventIds", buildJsonArray { d.linkedEventIds.forEach { add(JsonPrimitive(it)) } })
                    put("linkedEvents", buildJsonArray {
                        for (id in d.linkedEventIds) {
                            val ev = c.event(userId, id) ?: continue
                            add(buildJsonObject {
                                put("id", ev.id); put("date", ev.localDate); put("kind", ev.kind)
                                put("title", ev.title); put("author", ev.author.name.lowercase())
                                put("status", ev.status); put("sourceRef", ev.sourceRef ?: "")
                            })
                        }
                    })
                    put("entries", entryArray)
                })
            }
        }
        val gapArray = buildJsonArray {
            for (g in res.gaps) {
                add(buildJsonObject {
                    put("from", g.from)
                    put("to", g.to)
                    put("reason", g.reason)
                })
            }
        }
        val data = buildJsonObject {
            put("scope", res.scope)
            put("start", res.start)
            put("end", res.end)
            put("status", res.status)
            put("text", res.text)
            put("days", dayArray)
            put("gaps", gapArray)
        }
        return ToolCallResult(true, res.text, data)
    }

    private fun diaryTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Дневники недоступны.")
        val date = context.args.stringArg("date")?.trim()?.takeIf { it.isNotBlank() }
            ?: ChronicleDates.localDate(System.currentTimeMillis()).toString()
        val includeHidden = context.args.boolArg("includeHidden") == true
        val diaryArg = context.args.stringArg("diary")?.trim()?.lowercase()
        c.ensureDiariesForDate(userId, date)
        val day = c.diaryDay(userId, date, includeHidden)
        val all = if (diaryArg == "my_story") day.entries.filter { it.kind == DiaryKind.MY_STORY }
        else if (diaryArg == "afina_diary") day.entries.filter { it.kind == DiaryKind.AFINA_DIARY }
        else day.entries
        val text = if (all.isEmpty()) {
            if (!day.hasCoverage) "За $date нет данных: день не покрыт доступными источниками."
            else "За $date записей нет: содержательных событий для дневника нет."
        } else buildString {
            for (e in all) {
                append("${e.title}\n${e.content}\n")
                if (e.userAdditions.isNotBlank()) append("Дополнение владельца: ${e.userAdditions}\n")
                if (e.linkedEventIds.isNotEmpty()) append("Связанные эпизоды: ${e.linkedEventIds.joinToString(", ")}\n")
            }
        }.trim()
        val data = buildJsonObject {
            put("date", date); put("hasCoverage", day.hasCoverage)
            put("entries", buildJsonArray {
                for (e in all) add(buildJsonObject {
                    put("id", e.id); put("kind", e.kind.wire); put("localDate", e.localDate)
                    put("title", e.title); put("content", e.content); put("userAdditions", e.userAdditions)
                    put("hidden", e.hidden); put("version", e.version)
                    put("linkedEventIds", buildJsonArray { e.linkedEventIds.forEach { add(JsonPrimitive(it)) } })
                })
            })
            put("hiddenEntries", buildJsonArray {
                for (e in day.hiddenEntries) add(buildJsonObject { put("id", e.id); put("kind", e.kind.wire); put("title", e.title) })
            })
        }
        return ToolCallResult(true, text, data)
    }

    private fun decisionsTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Решения недоступны.")
        val query = context.args.stringArg("query")?.trim()?.takeIf { it.isNotBlank() }
            ?: if (context.intent == "memory.decisions") context.request?.content else null
        val project = context.args.stringArg("projectId")?.trim()?.takeIf { it.isNotBlank() }
        val decisions = c.decisions(userId, query, project, 10)
        val experiences = c.experiences(userId, project, query)
        val text = buildString {
            if (decisions.isEmpty() && experiences.isEmpty()) append("Решений и связанного опыта пока нет.")
            if (decisions.isNotEmpty()) {
                append("Решения:\n")
                for (d in decisions) {
                    append("— ${d.title}: выбрано «${d.chosenOption}»; ")
                    if (d.alternatives.isNotEmpty()) append("альтернативы: ${d.alternatives.joinToString("; ")}; ")
                    if (d.arguments.isNotEmpty()) append("аргументы: ${d.arguments.joinToString("; ")}; ")
                    if (d.conditionsToRevise.isNotBlank()) append("условия пересмотра: ${d.conditionsToRevise}; ")
                    if (d.verification.isNotBlank()) append("проверка: ${d.verification}; ")
                    append("дата: ${ChronicleDates.localDate(d.decidedAt)}, источник: ${d.sourceEventId ?: "нет"}\n")
                }
            }
            if (experiences.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("Опыт (предложение → ответ → результат):\n")
                for (x in experiences) {
                    append("— ${x.topic.ifBlank { x.content.take(80) }}: ${experienceStateRu(x.state)}, результат: ${experienceOutcomeRu(x.outcome)}, подтверждение: ${x.verification}")
                    append(" (предложено ${ChronicleDates.localDate(x.proposedAt)}${x.respondedAt?.let { ", ответ ${ChronicleDates.localDate(it)}" } ?: ""}${x.resultAt?.let { ", результат ${ChronicleDates.localDate(it)}" } ?: ""}, id=${x.id})\n")
                }
            }
        }.trim()
        val data = buildJsonObject {
            put("decisions", buildJsonArray { for (d in decisions) add(buildJsonObject {
                put("id", d.id); put("title", d.title); put("chosenOption", d.chosenOption)
                put("alternatives", buildJsonArray { d.alternatives.forEach { add(JsonPrimitive(it)) } })
                put("arguments", buildJsonArray { d.arguments.forEach { add(JsonPrimitive(it)) } })
                put("conditionsToRevise", d.conditionsToRevise); put("verification", d.verification)
                put("status", d.status); put("decidedAt", d.decidedAt); put("sourceEventId", d.sourceEventId ?: "")
            }) })
            put("experiences", buildJsonArray { for (x in experiences) add(buildJsonObject {
                put("id", x.id); put("kind", x.kind); put("topic", x.topic); put("content", x.content)
                put("state", x.state); put("outcome", x.outcome); put("verification", x.verification)
                put("proposedAt", x.proposedAt); put("resultAt", x.resultAt)
            }) })
        }
        return ToolCallResult(true, text, data)
    }

    private fun experienceStateRu(state: String) = when (state) {
        "declined" -> "владелец отказался (совет не проверялся)"
        "accepted" -> "владелец согласился"
        "attempted" -> "попытка начата"
        "completed" -> "попытка завершена"
        else -> "предложено"
    }

    private fun experienceOutcomeRu(outcome: String) = when (outcome) {
        "succeeded" -> "получилось"
        "failed" -> "не получилось"
        "mixed" -> "смешанный"
        "not_attempted" -> "не проверялось"
        "unknown" -> "неизвестно"
        else -> "ожидается"
    }

    private fun experienceLogTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Опыт недоступен.")
        return when (context.args.stringArg("action")?.lowercase()) {
            "propose" -> {
                val topic = context.args.stringArg("topic")?.trim().orEmpty()
                val content = context.args.stringArg("content")?.trim().orEmpty()
                if (topic.isBlank() && content.isBlank()) return ToolCallResult.failure("invalid_args", "Нужна тема или содержание предложения.")
                val rec = c.recordExperience(
                    userId, "proposal", topic.ifBlank { content.take(80) }, content.ifBlank { topic },
                    state = "proposed", outcome = "pending", verification = "unverified",
                    projectId = context.args.stringArg("projectId")?.trim()?.takeIf { it.isNotBlank() },
                    sourceEventId = context.args.stringArg("sourceEventId")?.trim()?.takeIf { it.isNotBlank() },
                )
                ToolCallResult(true, "Записала предложение: ${rec.topic} (id=${rec.id})")
            }
            "respond" -> {
                val id = context.args.stringArg("experienceId").orEmpty()
                val accepted = context.args.boolArg("accepted") ?: return ToolCallResult.failure("invalid_args", "Нужно accepted=true/false.")
                val updated = c.respondExperience(userId, id, accepted, context.args.stringArg("content")?.trim().orEmpty())
                    ?: return ToolCallResult.failure("not_found", "Предложение не найдено.")
                ToolCallResult(true, if (accepted) "Владелец согласился на попытку (id=${updated.id})" else "Владелец отказался; совет не считается проверенным (id=${updated.id})")
            }
            "complete" -> {
                val id = context.args.stringArg("experienceId").orEmpty()
                val state = context.args.stringArg("state")?.trim()?.takeIf { it in setOf("attempted", "completed", "superseded") } ?: "completed"
                val outcome = context.args.stringArg("outcome")?.trim()?.takeIf { it in setOf("pending", "succeeded", "failed", "mixed", "unknown") } ?: "unknown"
                val verification = context.args.stringArg("verification")?.trim()?.takeIf { it in setOf("unverified", "owner_reported", "tool_verified") } ?: "owner_reported"
                val updated = c.completeExperience(userId, id, state, outcome, verification, context.args.stringArg("content")?.trim().orEmpty())
                    ?: return ToolCallResult.failure("not_found", "Опыт не найден.")
                ToolCallResult(true, "Результат записан: ${updated.topic} — ${experienceOutcomeRu(updated.outcome)} (${updated.verification}, id=${updated.id})")
            }
            else -> ToolCallResult.failure("invalid_args", "Неизвестное действие с опытом.")
        }
    }

    private fun opinionTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Мнения недоступны.")
        val mode = context.args.stringArg("mode")?.lowercase()
            ?: if (context.intent == "memory.opinion.evolution") "evolution" else "explain"
        val query = context.args.stringArg("query")?.trim()?.takeIf { it.isNotBlank() }
            ?: context.args.stringArg("opinionId")?.trim()?.takeIf { it.isNotBlank() }
            ?: if (context.intent == "memory.opinion.evolution") "" else context.request?.content.orEmpty()
        if (mode == "evolution" && query.isBlank()) {
            val views = c.changedOpinionsSince(userId, System.currentTimeMillis() - 7L * 24 * 3600_000L)
            val text = if (views.isEmpty()) "За последнюю неделю я не пересматривала свои оценки."
            else "За неделю я изменила или пересмотрела оценки:\n" + views.joinToString("\n") { v ->
                "— «${v.opinion.question}»: версия ${v.opinion.version}; причина: ${v.opinion.revisionReason.ifBlank { "пересмотр" }}; сейчас: ${v.shortText.take(200)}"
            }
            return ToolCallResult(true, text, buildJsonObject {
                put("changed", buildJsonArray {
                    for (v in views) add(buildJsonObject {
                        put("id", v.opinion.id); put("question", v.opinion.question); put("version", v.opinion.version)
                        put("status", v.opinion.status); put("revisionReason", v.opinion.revisionReason)
                        put("shortText", v.shortText)
                    })
                })
            })
        }
        if (query.isBlank()) {
            val views = c.activeOpinions(userId).filter { it.status != "retracted" }.mapNotNull { op ->
                c.opinion(userId, op.id, "local", includeHistory = false)
            }
            val text = if (views.isEmpty()) "У меня пока нет сформированных оценок; я опираюсь на факты и эпизоды."
            else "Как я тебя вижу (оценки, не факты; каждую можно оспорить):\n" + views.joinToString("\n") { v ->
                "— ${v.shortText.take(260)} [${v.opinion.status}, версия ${v.opinion.version}, за: ${v.opinion.supportCount}, против: ${v.opinion.opposeCount}]"
            }
            return ToolCallResult(true, text, buildJsonObject {
                put("opinions", buildJsonArray {
                    for (v in views) add(buildJsonObject {
                        put("id", v.opinion.id); put("question", v.opinion.question); put("status", v.opinion.status)
                        put("statement", v.opinion.statement); put("version", v.opinion.version)
                        put("supportCount", v.opinion.supportCount); put("opposeCount", v.opinion.opposeCount)
                        put("alternativeCount", v.opinion.alternativeCount)
                    })
                })
            })
        }
        val view = c.opinion(userId, query, "local", includeHistory = true)
            ?: return ToolCallResult(true, "У меня пока нет сформированной оценки по этому вопросу. Могу обсудить конкретные эпизоды, не делая вывод из одного случая.")
        val text = when (mode) {
            "short" -> view.shortText
            "what_would_change" -> "Что изменит моё мнение: ${view.opinion.changeCondition.ifBlank { "новые подтверждённые данные или исправление обстоятельств" }}. Сейчас: ${view.shortText}"
            "evolution" -> buildString {
                append("История оценки «${view.opinion.question}»:\n")
                val all = (view.history + view.opinion).sortedBy { it.version }
                for (op in all) append("— версия ${op.version} (${ChronicleDates.localDate(op.updatedAt)}): ${op.status}; ${op.revisionReason.ifBlank { "сформирована" }}; ${op.statement.take(160)}\n")
            }
            else -> view.explanation
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("id", view.opinion.id); put("question", view.opinion.question); put("status", view.opinion.status)
            put("statement", view.opinion.statement); put("boundaryNote", view.opinion.boundaryNote)
            put("supportCount", view.opinion.supportCount); put("opposeCount", view.opinion.opposeCount)
            put("alternativeCount", view.opinion.alternativeCount); put("version", view.opinion.version)
            put("revisionReason", view.opinion.revisionReason); put("ownerPosition", view.opinion.ownerPosition)
            put("changeCondition", view.opinion.changeCondition)
            put("evidence", buildJsonArray {
                for ((ev, stance) in view.evidenceEvents) add(buildJsonObject {
                    put("eventId", ev.id); put("date", ev.localDate); put("stance", stance.name.lowercase()); put("title", ev.title)
                })
            })
            put("history", buildJsonArray {
                for (h in view.history) add(buildJsonObject {
                    put("id", h.id); put("version", h.version); put("status", h.status)
                    put("revisionReason", h.revisionReason); put("active", h.active)
                })
            })
        })
    }

    private fun parseEvidence(raw: String?): List<Pair<String, OpinionStance>> =
        raw.orEmpty().split(',', ';', '\n').mapNotNull { part ->
            val bits = part.trim().split(':')
            val id = bits.getOrNull(0)?.trim().orEmpty()
            if (id.isBlank()) return@mapNotNull null
            val stance = when (bits.getOrNull(1)?.trim()?.lowercase()) {
                "oppose", "against", "против" -> OpinionStance.OPPOSE
                "alternative", "альтернатива" -> OpinionStance.ALTERNATIVE
                else -> OpinionStance.SUPPORT
            }
            id to stance
        }

    private fun opinionUpdateTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Мнения недоступны.")
        val action = context.args.stringArg("action")?.lowercase() ?: return ToolCallResult.failure("invalid_args", "Нужно действие.")
        return when (action) {
            "create" -> {
                val question = context.args.stringArg("question")?.trim().orEmpty()
                val statement = context.args.stringArg("statement")?.trim().orEmpty()
                if (question.isBlank() || statement.isBlank()) return ToolCallResult.failure("invalid_args", "Нужны question и statement.")
                val rec = c.recordOpinion(
                    userId, question, statement,
                    scope = context.args.stringArg("scope")?.trim().orEmpty(),
                    evidence = parseEvidence(context.args.stringArg("evidence")),
                    ownerPosition = context.args.stringArg("ownerPosition")?.trim().orEmpty(),
                    changeCondition = context.args.stringArg("changeCondition")?.trim().orEmpty(),
                    topicKey = context.args.stringArg("topicKey")?.trim(),
                    reason = context.args.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() } ?: "formed",
                )
                ToolCallResult(true, "Оценка записана: ${rec.statement}", buildJsonObject { put("opinionId", rec.id); put("status", rec.status); put("version", rec.version) })
            }
            "revise" -> {
                val id = context.args.stringArg("opinionId").orEmpty()
                val reason = context.args.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() } ?: "revised"
                val rec = c.reviseOpinion(
                    userId, id,
                    evidence = context.args.stringArg("evidence")?.let { parseEvidence(it) },
                    statement = context.args.stringArg("statement")?.trim()?.takeIf { it.isNotBlank() },
                    scope = context.args.stringArg("scope")?.trim()?.takeIf { it.isNotBlank() },
                    ownerPosition = context.args.stringArg("ownerPosition")?.trim(),
                    changeCondition = context.args.stringArg("changeCondition")?.trim(),
                    reason = reason,
                ) ?: return ToolCallResult.failure("not_found", "Оценка не найдена.")
                ToolCallResult(true, "Оценка пересмотрена (версия ${rec.version}): ${rec.statement}", buildJsonObject { put("opinionId", rec.id); put("version", rec.version); put("status", rec.status) })
            }
            "respond", "agree", "disagree", "correct" -> {
                val id = context.args.stringArg("opinionId").orEmpty()
                val kind = if (action == "respond") context.args.stringArg("content")?.lowercase()?.let { if ("не соглас" in it || "disagree" in it) "disagree" else if ("ошиб" in it || "исправ" in it) "correct" else "agree" } ?: "agree" else action
                val content = context.args.stringArg("content")?.trim().orEmpty().ifBlank { context.args.stringArg("ownerPosition")?.trim().orEmpty() }
                val rec = c.respondOpinion(userId, id, kind, content) ?: return ToolCallResult.failure("not_found", "Оценка не найдена.")
                ToolCallResult(true, "Ответ на оценку сохранён отдельно; версия ${rec.version}, статус ${rec.status}.", buildJsonObject {
                    put("opinionId", rec.id); put("version", rec.version); put("status", rec.status)
                })
            }
            else -> ToolCallResult.failure("invalid_args", "Неизвестное действие с мнением.")
        }
    }

    private fun episodeControlTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Управление историей недоступно.")
        val action = context.args.stringArg("action")?.lowercase() ?: return ToolCallResult.failure("invalid_args", "Нужно действие.")
        val diary = when (context.args.stringArg("diary")?.lowercase()) {
            "my_story" -> DiaryKind.MY_STORY
            "afina_diary", "afina" -> DiaryKind.AFINA_DIARY
            else -> null
        }
        return when (action) {
            "correct" -> {
                val id = context.args.stringArg("eventId").orEmpty()
                if (id.isBlank()) return ToolCallResult.failure("invalid_args", "Укажите eventId эпизода.")
                val updated = c.correctEpisode(
                    userId, id,
                    newEventAt = context.args.stringArg("eventAt")?.toLongOrNull() ?: context.args.intArg("eventAt")?.toLong(),
                    newContent = context.args.stringArg("content")?.trim()?.takeIf { it.isNotBlank() },
                    newTitle = context.args.stringArg("title")?.trim()?.takeIf { it.isNotBlank() },
                    reason = context.args.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() } ?: "owner_correction",
                ) ?: return ToolCallResult.failure("not_found", "Эпизод не найден.")
                ToolCallResult(true, "Эпизод исправлен; прежняя версия сохранена как ошибочная. Дата: ${updated.localDate}, id=${updated.id}")
            }
            "hide_diary", "show_diary" -> {
                val date = context.args.stringArg("date")?.trim().orEmpty()
                if (date.isBlank()) return ToolCallResult.failure("invalid_args", "Укажите дату.")
                val kind = if (diary == null) return ToolCallResult.failure("invalid_args", "Укажите дневник my_story или afina_diary.") else diary
                c.hideDiaryEntry(userId, date, kind, action == "hide_diary")
                ToolCallResult(true, if (action == "hide_diary") "Запись скрыта только в выбранном дневнике; источник и другая перспектива сохранены." else "Запись снова показывается в выбранном дневнике.")
            }
            "pause_diary", "resume_diary" -> {
                val kind = if (diary == null) return ToolCallResult.failure("invalid_args", "Укажите дневник my_story или afina_diary.") else diary
                c.pauseDiary(userId, kind, action == "pause_diary")
                ToolCallResult(true, if (action == "pause_diary") "Ведение выбранного дневника приостановлено; второй дневник продолжает работать." else "Ведение выбранного дневника возобновлено.")
            }
            "add_diary_note" -> {
                val date = context.args.stringArg("date")?.trim().orEmpty()
                val kind = diary ?: return ToolCallResult.failure("invalid_args", "Укажите дневник.")
                val text = context.args.stringArg("text")?.trim().orEmpty().ifBlank { context.args.stringArg("content")?.trim().orEmpty() }
                if (date.isBlank() || text.isBlank()) return ToolCallResult.failure("invalid_args", "Нужны дата и текст дополнения.")
                val entry = c.appendDiaryAddition(userId, date, kind, text)
                ToolCallResult(true, "Дополнение владельца сохранено; при пересборке оно не потеряется. id=${entry.id}")
            }
            "exclude_advice", "allow_advice" -> {
                val scope = context.args.stringArg("scope")?.trim()?.lowercase()?.takeIf { it in setOf("event", "project", "topic") } ?: "event"
                val target = context.args.stringArg("target")?.trim()?.takeIf { it.isNotBlank() } ?: context.args.stringArg("eventId")?.trim().orEmpty()
                if (target.isBlank()) return ToolCallResult.failure("invalid_args", "Укажите target.")
                c.setAdviceAllowed(userId, scope, target, action == "allow_advice", context.args.stringArg("reason") ?: "owner_choice")
                ToolCallResult(true, if (action == "exclude_advice") "Эпизод остаётся в истории, но исключён из влияния на советы и выводы." else "Влияние на советы снова разрешено.")
            }
            "exclude_proactive" -> {
                val scope = context.args.stringArg("scope")?.trim()?.lowercase()?.takeIf { it in setOf("event", "project", "topic") } ?: "topic"
                val target = context.args.stringArg("target")?.trim()?.takeIf { it.isNotBlank() } ?: context.request?.content?.take(80) ?: ""
                c.setProactiveAllowed(userId, scope, target, false, context.args.stringArg("reason") ?: "owner_choice")
                ToolCallResult(true, "Помечено «не обсуждать это первой»: инициативы по теме исключены, прямой вопрос по-прежнему допустим.")
            }
            "exclude_source_cloud", "allow_source_cloud" -> {
                val target = context.args.stringArg("target")?.trim()?.takeIf { it.isNotBlank() } ?: context.args.stringArg("sourceRef")?.trim().orEmpty()
                if (target.isBlank()) return ToolCallResult.failure("invalid_args", "Укажите источник.")
                c.setSourceCloudAllowed(userId, target, action == "allow_source_cloud", context.args.stringArg("reason") ?: "owner_choice")
                ToolCallResult(true, if (action == "exclude_source_cloud") "Передача этого источника в облако запрещена; выводы перед отправкой будут пересчитаны без него." else "Передача источника в облако снова разрешена.")
            }
            "pin", "archive", "unarchive" -> {
                val id = context.args.stringArg("eventId").orEmpty()
                val ok = when (action) {
                    "pin" -> c.setEventPinned(userId, id, true)
                    "archive" -> c.archiveEvent(userId, id, true)
                    else -> c.archiveEvent(userId, id, false)
                }
                if (!ok) ToolCallResult.failure("not_found", "Эпизод не найден.") else ToolCallResult(true, "Эпизод обновлён.")
            }
            else -> ToolCallResult.failure("invalid_args", "Неизвестное действие управления историей.")
        }
    }

    private fun forgetEpisodeTool(context: ToolCallContext, userId: String): ToolCallResult {
        val c = requireChronicle() ?: return ToolCallResult.failure("timeline_unavailable", "Удаление эпизодов недоступно.")
        val eventId = context.args.stringArg("eventId")?.trim().orEmpty()
        val query = context.args.stringArg("query")?.trim().orEmpty().ifBlank { context.request?.content.orEmpty() }
        if (eventId.isNotBlank()) {
            val res = c.forgetEpisode(userId, eventId, context.args.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() } ?: "owner_forget")
            if (!res.removedEvent) return ToolCallResult.failure("not_found", "Эпизод не найден или уже удалён.")
            return ToolCallResult(true, "Эпизод удалён из истории, обоих дневников, поиска и оснований мнений (дневных фрагментов пересобрано: ${res.removedDiaryFragments}, затронутых мнений: ${res.affectedOpinions.size}). Оригинал в другом сервисе или чате не удаляется.")
        }
        if (query.isBlank()) return ToolCallResult.failure("invalid_args", "Уточните, какой эпизод забыть.")
        val candidates = c.forgetCandidates(userId, query, 5)
        if (candidates.isEmpty()) return ToolCallResult(true, "Не нашла подходящий эпизод. Ничего не удалила.")
        if (candidates.size > 1) {
            val data = buildJsonObject {
                put("ambiguous", true)
                put("candidates", buildJsonArray {
                    for (e in candidates) add(buildJsonObject {
                        put("id", e.id); put("date", e.localDate); put("title", e.title)
                    })
                })
            }
            return ToolCallResult(
                false,
                "Нашла несколько эпизодов — уточните, какой забыть: " + candidates.joinToString("; ") { "id=${it.id} (${it.localDate}) ${it.title.take(80)}" },
                data,
                errorCode = "ambiguous",
            )
        }
        val res = c.forgetEpisode(userId, candidates.single().id, "owner_forget")
        return ToolCallResult(true, "Эпизод удалён из истории, обоих дневников, поиска и оснований мнений. Оригинал в другом сервисе или чате не удаляется.")
    }
}
