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
import dev.afina.core.integrations.ModuleData
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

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
            "memory_items", "memory_search", "memory_profile", "memory_project", "memory_why" -> Operation.READ
            "memory_forget", "memory_delete" -> Operation.DELETE
            else -> Operation.WRITE
        }
        val risk = if (tool.name in setOf("memory_forget", "memory_delete")) Risk.HIGH else Risk.LOW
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
            "memory_optout" -> optout(context)
            "memory_correct" -> ToolCallResult(
                true,
                "Скажите исправление в форме «Запомни, что …» или удалите запись в разделе «Память».",
            )
            else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент памяти.")
        }
    }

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
        if (attrs.isNotEmpty()) {
            return ToolCallResult(true, "Что я знаю о вас:\n" + attrs.take(20).joinToString("\n") { "— ${it.value}" })
        }
        // Until extraction builds profile attributes, answer with the facts the
        // owner explicitly remembered (or that were applied from dialogue).
        val remembered = repository.listItems("personal", userId, limit = 10)
            .filter { it.contextAllowed && it.sensitivity != MemorySensitivity.SECRET && it.content.isNotBlank() }
        if (remembered.isEmpty()) return ToolCallResult(true, "Я пока не накопил сведений о вас.")
        return ToolCallResult(true, "Что я помню о вас:\n" +
            remembered.joinToString("\n") { "— ${it.content.take(240)}" })
    }

    private fun projects(userId: String): ToolCallResult {
        val projects = repository.listProjects(userId)
        if (projects.isEmpty()) return ToolCallResult(true, "Активных проектов в памяти нет.")
        return ToolCallResult(true, "Проекты:\n" + projects.take(8).joinToString("\n") {
            "— ${it.name}: ${it.goal.ifBlank { it.description }}"
        })
    }

    private suspend fun why(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty()
            .ifBlank { context.request?.content.orEmpty() }
        val hits = retrieval.search(userId, query, "personal", 3, false)
        if (hits.isEmpty()) return ToolCallResult(true, "Не могу назвать конкретный источник: подходящей записи нет.")
        return ToolCallResult(true, "Ближайшие записи и источники:\n" + hits.joinToString("\n") {
            "— ${it.item.content.take(100)} (источник: ${it.item.sourceId ?: "нет"}, ${java.time.Instant.ofEpochMilli(it.item.updatedAt)})"
        })
    }

    private fun optout(context: ToolCallContext): ToolCallResult {
        context.sessionId?.let { data.putSetting("memory_optout:$it", "1") }
        return ToolCallResult(true, "Хорошо, этот разговор не будет использован для извлечения долговременной памяти.")
    }
}
