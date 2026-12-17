package dev.afina.modules.memory

import dev.afina.core.integrations.ModuleData
import dev.afina.core.memory.ContextBundle
import dev.afina.core.memory.ContextItem
import dev.afina.core.memory.MemoryPrivacyFilter
import dev.afina.core.memory.MemorySensitivity
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.Role

/**
 * Module-owned context builder. The core passes a request; the module decides
 * what memory, profile, projects and summaries are safe to expose.
 */
class MemoryContext(
    private val data: ModuleData,
    private val repo: ModuleMemoryRepository,
    private val retrieval: MemoryRetrieval,
    private val chronicle: ChronicleService? = null,
) {
    suspend fun build(
        request: CoreRequest,
        purpose: String = "dialog",
        maxChars: Int = 2400,
        now: Long = System.currentTimeMillis(),
    ): ContextBundle {
        val principal = request.principal
        if (principal.role == Role.GUEST) return ContextBundle("", emptyList(), listOf("guest"))
        if (principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) {
            return ContextBundle("", emptyList(), listOf("identity_assurance"))
        }
        val userId = principal.userId ?: return ContextBundle("", emptyList(), listOf("no_user"))
        val excluded = mutableListOf<String>()
        val items = mutableListOf<ContextItem>()
        val seen = mutableSetOf<String>()
        val normalCloud = repo.getPolicy(userId, "personal", "NORMAL").second
        val dialogueCloud = repo.getPolicy(userId, "personal", "DIALOGUE").second && normalCloud
        val projectCloud = repo.getPolicy(userId, "personal", "PROJECT").second && normalCloud
        val profileCloud = normalCloud
        val conv = data.conversationForSession(request.sessionId, userId, request.deviceId)
        val recentDialogue = conv?.let { data.recentMessages(it, userId, 6) } ?: emptyList()

        fun cloudAllowed(space: String, sensitivity: MemorySensitivity, sourceId: String?): Boolean {
            if (purpose != "cloud") return true
            val p = repo.getPolicy(userId, space, sensitivity.name)
            if (!p.first || !p.second) return false
            if (sensitivity != MemorySensitivity.NORMAL) return false
            if (space == "personal" && sourceId != null) {
                val source = repo.getItem(sourceId) ?: return false
                if (source.ownerUserId != null && source.ownerUserId != userId) return false
                if (!source.contextAllowed || !source.cloudAllowed) return false
                if (source.sensitivity != MemorySensitivity.NORMAL) return false
                val sp = repo.getPolicy(userId, source.space, source.sensitivity.name)
                if (!sp.first || !sp.second) return false
            }
            return true
        }

        if (conv != null && data.setting("memory_optout:$conv") != "1") {
            for ((role, text) in recentDialogue) {
                if (text.isBlank()) continue
                if (purpose == "cloud" && (!dialogueCloud || !MemoryPrivacyFilter.safeForCloud(text))) {
                    excluded += "dialogue_cloud_disabled"
                    continue
                }
                val safe = if (purpose == "cloud") MemoryPrivacyFilter.redact(text) else text
                val who = if (role == "user") "Пользователь" else "Помощник"
                items += ContextItem("recent:${items.size}", "$who: ${safe.take(400)}",
                    "dialogue:$role", now, 0.9f, "recent_dialogue")
            }
        } else if (conv != null) {
            excluded += "dialogue_optout"
        }

        val memories = retrieval.search(userId, request.content, "personal", 8, includeFamily = true, now = now)
        for (r in memories) {
            val m = r.item
            if (!m.contextAllowed) { excluded += "context_disabled:${m.id}"; continue }
            if (purpose == "cloud" && (!m.cloudAllowed || !cloudAllowed(m.space, m.sensitivity, m.id))) {
                excluded += "cloud_disabled:${m.id}"
                continue
            }
            if (m.space == "personal" && m.ownerUserId != userId) { excluded += "owner_mismatch:${m.id}"; continue }
            if (m.sensitivity == MemorySensitivity.SECRET) { excluded += "secret:${m.id}"; continue }
            if (purpose == "cloud" && !MemoryPrivacyFilter.safeForCloud(m.content)) {
                excluded += "memory_sensitive:${m.id}"
                continue
            }
            if (seen.add("mem:${m.id}")) {
                items += ContextItem(m.id, m.content.take(400),
                    "memory:${m.recordKey}:${m.sourceId ?: "unknown"}", m.updatedAt, m.confidence, r.reason)
            }
        }

        for (a in repo.listAttributes(userId).take(12)) {
            if (purpose == "cloud") {
                if (!profileCloud || a.confidence < 0.55f) { excluded += "profile_cloud_disabled:${a.id}"; continue }
                val source = a.sourceRecordId?.let { repo.getItem(it) }
                if (source == null) { excluded += "profile_source_missing:${a.id}"; continue }
                if (!source.contextAllowed || !source.cloudAllowed || source.sensitivity != MemorySensitivity.NORMAL) {
                    excluded += "profile_source_policy:${a.id}"
                    continue
                }
                if (!MemoryPrivacyFilter.safeForCloud("${a.key}: ${a.value}")) {
                    excluded += "profile_sensitive:${a.id}"
                    continue
                }
                val sp = repo.getPolicy(userId, source.space, source.sensitivity.name)
                if (!sp.first || !sp.second) { excluded += "profile_policy:${a.id}"; continue }
            }
            if (seen.add("profile:${a.key}:${a.value}")) {
                items += ContextItem(a.id, "${a.key}: ${a.value}".take(300),
                    "profile:${a.sourceRecordId ?: "unknown"}", now, a.confidence, "profile")
            }
        }

        for (p in repo.listProjects(userId).filter { it.status == "active" }.take(4)) {
            if (purpose == "cloud") {
                if (!projectCloud) { excluded += "project_cloud_disabled:${p.id}"; continue }
                val sourceId = repo.projectSourceRecord(p.id)
                if (sourceId == null) { excluded += "project_source_missing:${p.id}"; continue }
                val source = repo.getItem(sourceId)
                if (source == null || !source.contextAllowed || !source.cloudAllowed ||
                    source.sensitivity != MemorySensitivity.NORMAL) {
                    excluded += "project_source_policy:${p.id}"
                    continue
                }
                val sp = repo.getPolicy(userId, source.space, source.sensitivity.name)
                if (!sp.first || !sp.second) { excluded += "project_policy:${p.id}"; continue }
                if (!MemoryPrivacyFilter.safeForCloud("${p.name} ${p.goal} ${p.description}")) {
                    excluded += "project_sensitive:${p.id}"
                    continue
                }
            }
            if (seen.add("project:${p.id}")) {
                items += ContextItem(p.id, "Проект «${p.name}»: ${p.goal} ${p.description}".take(400),
                    "project", p.updatedAt, 0.8f, "active_project")
            }
        }

        for (s in repo.listSummariesDetailed(userId, 2)) {
            val convId = s.first
            if (purpose == "cloud" && (!dialogueCloud || data.setting("memory_optout:$convId") == "1")) {
                excluded += "summary_cloud_disabled:$convId"
                continue
            }
            if (purpose == "cloud" && !MemoryPrivacyFilter.safeForCloud(s.third)) {
                excluded += "summary_sensitive:$convId"
                continue
            }
            if (seen.add("summary:${s.second}")) {
                items += ContextItem(s.second, s.third.take(500), "summary", now, 0.75f, "conversation_summary")
            }
        }

        if (chronicle != null) {
            val chron = chronicle.context(userId, purpose, maxChars, now)
            if (chron.text.isNotBlank()) {
                for ((idx, line) in chron.text.lines().filter { it.isNotBlank() }.take(12).withIndex()) {
                    if (purpose == "cloud") {
                        if (!MemoryPrivacyFilter.safeForCloud(line)) {
                            excluded += "chronicle_sensitive"
                            continue
                        }
                    }
                    val block = (if (purpose == "cloud") MemoryPrivacyFilter.redact(line) else line).take(400)
                    if (seen.add("chronicle:$block")) {
                        items += ContextItem("chron:$idx", block, "chronicle", now, 0.7f, "chronicle")
                    }
                }
            }
        }

        if (items.isEmpty()) {
            android.util.Log.d("AfinaMemory", "context items=0 excluded=${excluded.size} purpose=$purpose")
            return ContextBundle("", emptyList(), excluded)
        }
        val text = StringBuilder()
        for (item in items) {
            val block = "[${item.id.take(24)}] ${item.text}\n"
            if (text.length + block.length > maxChars) break
            text.append(block)
        }
        android.util.Log.d("AfinaMemory",
            "context items=${items.size} chars=${text.length} excluded=${excluded.size} purpose=$purpose")
        return ContextBundle(text.toString(), items, excluded, maxChars)
    }
}
