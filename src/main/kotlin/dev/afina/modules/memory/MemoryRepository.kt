package dev.afina.modules.memory

import android.content.ContentValues
import android.content.Context
import dev.afina.core.memory.*
import dev.afina.core.storage.CryptoBox
import java.security.MessageDigest

/**
 * CORE-002 encrypted memory repository. All sensitive text written here is
 * AES-GCM encrypted before it reaches SQLite; searchable tokens are one-way
 * hashes and never contain the plaintext.
 */
class ModuleMemoryRepository(private val context: Context, private val store: MemoryDb) {
    private val crypto = CryptoBox(context.applicationContext)

    // ------------------------------------------------------------- sources

    fun addSource(userId: String?, type: String, refId: String?): String {
        val id = "src_" + store.random(12)
        store.writableDatabase.insertOrThrow("memory_sources", null, ContentValues().apply {
            put("source_id", id); put("user_id", userId); put("type", type)
            put("ref_id", refId); put("created_at", System.currentTimeMillis())
        })
        return id
    }

    fun addEvidence(recordId: String, sourceId: String?, messageId: String?, excerpt: String) {
        store.writableDatabase.insert("memory_evidence", null, ContentValues().apply {
            put("evidence_id", "evd_" + store.random(12)); put("record_id", recordId)
            put("source_id", sourceId); put("message_id", messageId)
            put("excerpt", crypto.encrypt(excerpt.take(1000).toByteArray(Charsets.UTF_8)))
            put("created_at", System.currentTimeMillis())
        })
    }

    // ------------------------------------------------------------ records

    @Volatile private var rev: Long = 0L
    fun revision(): Long = rev
    private fun bump() { rev++ }

    fun listCandidates(userId: String, limit: Int = 100): List<MemoryCandidate> {
        val c = store.readableDatabase.rawQuery(
            "SELECT candidate_id,space_id,owner_user_id,type,record_key,content,structured,source_id,confidence,salience,sensitivity,origin,created_at FROM memory_candidates WHERE owner_user_id=? AND status='pending' ORDER BY created_at DESC LIMIT ?",
            arrayOf(userId, limit.toString()),
        )
        val out = mutableListOf<MemoryCandidate>()
        while (c.moveToNext()) {
            val content = try { String(crypto.decrypt(c.getBlob(5)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            val structured = if (c.isNull(6)) null else try { String(crypto.decrypt(c.getBlob(6)), Charsets.UTF_8) } catch (_: Throwable) { null }
            out += MemoryCandidate(
                id = c.getString(0), space = spaceKind(c.getString(1)), ownerUserId = if (c.isNull(2)) null else c.getString(2),
                type = c.getString(3), recordKey = c.getString(4), content = content, structured = structured,
                confidence = c.getFloat(8), salience = c.getFloat(9),
                sensitivity = try { MemorySensitivity.valueOf(c.getString(10)) } catch (_: Throwable) { MemorySensitivity.NORMAL },
                origin = try { MemoryOrigin.valueOf(c.getString(11)) } catch (_: Throwable) { MemoryOrigin.ASSISTANT_INFERENCE },
                sourceId = c.getString(7), createdAt = c.getLong(12),
            )
        }
        c.close(); return out
    }

    fun getCandidate(candidateId: String, userId: String): MemoryCandidate? =
        listCandidates(userId, 500).firstOrNull { it.id == candidateId }

    fun deleteCandidate(candidateId: String, userId: String): Boolean =
        store.writableDatabase.delete("memory_candidates", "candidate_id=? AND owner_user_id=?", arrayOf(candidateId, userId)) > 0

    fun addCandidate(candidate: MemoryCandidate, jobId: String? = null, status: String = "pending"): String {
        val id = "cand_" + store.random(12)
        store.writableDatabase.insertOrThrow("memory_candidates", null, ContentValues().apply {
            put("candidate_id", id); put("job_id", jobId); put("space_id", spaceId(candidate.space, candidate.ownerUserId))
            put("owner_user_id", candidate.ownerUserId); put("type", candidate.type); put("record_key", candidate.recordKey)
            put("content", crypto.encrypt(candidate.content.toByteArray(Charsets.UTF_8)))
            put("structured", candidate.structured?.let { crypto.encrypt(it.toByteArray(Charsets.UTF_8)) })
            put("source_id", candidate.sourceId); put("confidence", candidate.confidence)
            put("salience", candidate.salience); put("sensitivity", candidate.sensitivity.name)
            put("origin", candidate.origin.name); put("status", status); put("created_at", candidate.createdAt)
        })
        bump()
        return id
    }

    fun insertItem(item: MemoryItem): String {
        val id = item.id.ifBlank { "mem_" + store.random(12) }
        store.writableDatabase.insertOrThrow("memory_records", null, ContentValues().apply {
            put("record_id", id); put("space_id", spaceId(item.space, item.ownerUserId))
            put("owner_user_id", item.ownerUserId); put("type", item.type)
            put("content", crypto.encrypt(item.content.toByteArray(Charsets.UTF_8)))
            put("source", item.sourceId ?: "memory"); put("confidence", item.confidence)
            put("created_at", item.createdAt); put("updated_at", item.updatedAt)
            if (item.validTo == null) putNull("expires_at") else put("expires_at", item.validTo)
            put("status", item.status.name); put("version", item.version)
            put("record_key", item.recordKey); if (item.validFrom == null) putNull("valid_from") else put("valid_from", item.validFrom)
            if (item.validTo == null) putNull("valid_to") else put("valid_to", item.validTo)
            if (item.lastVerified == null) putNull("last_verified") else put("last_verified", item.lastVerified)
            put("salience", item.salience); put("sensitivity", item.sensitivity.name)
            put("origin", item.origin.name)
            put("context_allowed", if (item.contextAllowed) 1 else 0)
            put("cloud_allowed", if (item.cloudAllowed) 1 else 0)
            put("source_id", item.sourceId)
        })
        bump()
        return id
    }

    fun updateItem(item: MemoryItem) {
        store.writableDatabase.update("memory_records", ContentValues().apply {
            put("content", crypto.encrypt(item.content.toByteArray(Charsets.UTF_8)))
            put("updated_at", item.updatedAt); put("status", item.status.name)
            put("version", item.version); put("confidence", item.confidence)
            put("salience", item.salience); put("sensitivity", item.sensitivity.name)
            put("origin", item.origin.name)
            if (item.validTo == null) putNull("valid_to") else put("valid_to", item.validTo)
            put("last_verified", item.lastVerified)
            put("context_allowed", if (item.contextAllowed) 1 else 0)
            put("cloud_allowed", if (item.cloudAllowed) 1 else 0)
        }, "record_id=?", arrayOf(item.id))
        bump()
    }

    fun listItems(
        space: String,
        ownerUserId: String?,
        statuses: Set<MemoryStatus> = setOf(MemoryStatus.ACTIVE),
        limit: Int = 500,
        includeDeleted: Boolean = false,
        offset: Int = 0,
    ): List<MemoryItem> {
        val ownerClause = if (ownerUserId == null) "owner_user_id IS NULL" else "owner_user_id=?"
        val args = mutableListOf<String>()
        args += spaceId(space, ownerUserId)
        if (ownerUserId != null) args += ownerUserId
        val statusClause = if (statuses.isEmpty()) "1=1" else statuses.joinToString(",") { "?" }
        if (statuses.isNotEmpty()) statuses.forEach { args += it.name }
        if (!includeDeleted) {
            // statuses already exclude deleted by default
        }
        val c = store.readableDatabase.rawQuery(
            "SELECT record_id,space_id,owner_user_id,type,content,source,confidence,created_at,updated_at," +
                "expires_at,status,version,record_key,valid_from,valid_to,last_verified,salience,sensitivity," +
                "origin,context_allowed,cloud_allowed,source_id FROM memory_records " +
                "WHERE space_id=? AND $ownerClause AND status IN ($statusClause) AND (expires_at IS NULL OR expires_at > ?) " +
                "ORDER BY updated_at DESC, record_id DESC LIMIT ? OFFSET ?",
            (args + System.currentTimeMillis().toString() + limit.toString() + offset.toString()).toTypedArray(),
        )
        val out = mutableListOf<MemoryItem>()
        while (c.moveToNext()) out += readItem(c)
        c.close()
        return out
    }

    /** Filter decrypted text in bounded batches. Never store a plaintext search index. */
    fun personalPage(userId: String, query: String, offset: Int, limit: Int): List<MemoryItem> {
        val result = mutableListOf<MemoryItem>()
        var skip = offset
        var position = 0
        do {
            val batch = listItems("personal", userId, limit = 64, offset = position)
            for (item in batch) {
                if (item.sensitivity == MemorySensitivity.SECRET || item.content.isBlank() ||
                    !item.content.contains(query, ignoreCase = true)) continue
                if (skip > 0) { skip--; continue }
                result.add(item)
                if (result.size == limit) return result
            }
            position += batch.size
        } while (batch.size == 64)
        return result
    }

    /** Check ownership and version under the same write lock as the mutation. */
    fun changePersonal(userId: String, id: String, version: Int, replacement: String?): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val item = getItem(id) ?: return false
            val now = System.currentTimeMillis()
            if (item.ownerUserId != userId || item.space != "personal" || item.version != version ||
                item.status != MemoryStatus.ACTIVE || item.sensitivity == MemorySensitivity.SECRET ||
                item.content.isBlank() || (item.validTo ?: Long.MAX_VALUE) <= now) return false
            if (replacement == null) {
                if (!deleteCascade(id, userId)) return false
            } else {
                val sensitivity = MemoryPrivacyFilter.sensitivityOf(replacement)
                if (sensitivity == MemorySensitivity.SECRET) return false
                addRevision(item, userId, "manual_edit")
                updateItem(item.copy(content = replacement, version = version + 1, updatedAt = now,
                    lastVerified = now, origin = MemoryOrigin.USER_STATED,
                    sensitivity = if (item.sensitivity == MemorySensitivity.NORMAL) sensitivity else item.sensitivity,
                    cloudAllowed = item.cloudAllowed && sensitivity == MemorySensitivity.NORMAL))
                if (item.recordKey.startsWith("manual:")) {
                    db.update("memory_records", ContentValues().apply { put("record_key", "manual:$id") },
                        "record_id=?", arrayOf(id))
                }
                db.delete("memory_embeddings", "record_id=?", arrayOf(id))
                db.delete("profile_attributes", "source_record_id=?", arrayOf(id))
                index(id, replacement)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        bump()
        return true
    }

    fun findActiveByKey(space: String, ownerUserId: String?, key: String): MemoryItem? {
        val ownerClause = if (ownerUserId == null) "owner_user_id IS NULL" else "owner_user_id=?"
        val args = mutableListOf(spaceId(space, ownerUserId))
        if (ownerUserId != null) args += ownerUserId
        args += key
        val c = store.readableDatabase.rawQuery(
            "SELECT record_id,space_id,owner_user_id,type,content,source,confidence,created_at,updated_at," +
                "expires_at,status,version,record_key,valid_from,valid_to,last_verified,salience,sensitivity," +
                "origin,context_allowed,cloud_allowed,source_id FROM memory_records " +
                "WHERE space_id=? AND $ownerClause AND record_key=? AND status IN ('ACTIVE','DISPUTED') " +
                "ORDER BY updated_at DESC LIMIT 1",
            args.toTypedArray(),
        )
        val item = try { if (c.moveToFirst()) readItem(c) else null } finally { c.close() }
        return item
    }

    fun getItem(id: String): MemoryItem? {
        val c = store.readableDatabase.rawQuery(
            "SELECT record_id,space_id,owner_user_id,type,content,source,confidence,created_at,updated_at," +
                "expires_at,status,version,record_key,valid_from,valid_to,last_verified,salience,sensitivity," +
                "origin,context_allowed,cloud_allowed,source_id FROM memory_records WHERE record_id=?",
            arrayOf(id),
        )
        return try { if (c.moveToFirst()) readItem(c) else null } finally { c.close() }
    }

    fun addRevision(item: MemoryItem, changedBy: String, reason: String) {
        store.writableDatabase.insert("memory_revisions", null, ContentValues().apply {
            put("revision_id", "rev_" + store.random(12)); put("record_id", item.id)
            put("version", item.version); put("content", crypto.encrypt(item.content.toByteArray(Charsets.UTF_8)))
            put("status", item.status.name); put("changed_by", changedBy)
            put("reason", crypto.encrypt(reason.take(500).toByteArray(Charsets.UTF_8)))
            put("created_at", System.currentTimeMillis())
        })
    }

    fun addConflict(userId: String, key: String, a: String, b: String): String {
        val id = "cfl_" + store.random(12)
        store.writableDatabase.insertOrThrow("memory_conflicts", null, ContentValues().apply {
            put("conflict_id", id); put("user_id", userId); put("record_key", key)
            put("record_a", a); put("record_b", b); put("status", "open")
            put("created_at", System.currentTimeMillis())
        })
        return id
    }

    fun listConflicts(userId: String, limit: Int = 50): List<Map<String, String>> {
        val c = store.readableDatabase.rawQuery(
            "SELECT conflict_id,record_key,record_a,record_b,status FROM memory_conflicts WHERE user_id=? ORDER BY created_at DESC LIMIT ?",
            arrayOf(userId, limit.toString()),
        )
        val out = mutableListOf<Map<String, String>>()
        while (c.moveToNext()) out += mapOf(
            "id" to c.getString(0), "key" to c.getString(1), "a" to c.getString(2),
            "b" to c.getString(3), "status" to c.getString(4),
        )
        c.close(); return out
    }

    fun getConflict(userId: String, id: String): Map<String, String>? {
        val c = store.readableDatabase.rawQuery(
            "SELECT conflict_id,record_key,record_a,record_b,status FROM memory_conflicts WHERE conflict_id=? AND user_id=?",
            arrayOf(id, userId),
        )
        val out = if (c.moveToFirst()) mapOf(
            "id" to c.getString(0), "key" to c.getString(1), "a" to c.getString(2),
            "b" to c.getString(3), "status" to c.getString(4),
        ) else null
        c.close(); return out
    }

    fun resolveConflict(id: String, status: String) {
        store.writableDatabase.execSQL("UPDATE memory_conflicts SET status=?, resolved_at=? WHERE conflict_id=?",
            arrayOf(status, System.currentTimeMillis(), id))
    }

    fun deleteCascade(recordId: String, userId: String): Boolean {
        val item = getItem(recordId) ?: return false
        if (item.ownerUserId != null && item.ownerUserId != userId) return false
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val keyHash = hash(item.recordKey)
            val contentHash = hash(item.content)
            db.insert("memory_deletion_records", null, ContentValues().apply {
                put("deletion_id", "del_" + store.random(12)); put("user_id", userId)
                put("record_id", recordId); put("scope", item.space); put("reason", "user_delete")
                put("record_key", item.recordKey); put("content_hash", contentHash)
                put("created_at", System.currentTimeMillis())
            })
            db.delete("memory_evidence", "record_id=?", arrayOf(recordId))
            db.delete("memory_revisions", "record_id=?", arrayOf(recordId))
            db.delete("memory_embeddings", "record_id=?", arrayOf(recordId))
            db.delete("memory_index_terms", "record_id=?", arrayOf(recordId))
            db.delete("project_links", "memory_id=?", arrayOf(recordId))
            db.delete("profile_attributes", "source_record_id=?", arrayOf(recordId))
            db.delete("memory_records", "record_id=?", arrayOf(recordId))
            db.setTransactionSuccessful()
            bump()
            return true
        } finally { db.endTransaction() }
    }

    fun optOutConversation(userId: String, conversationId: String): Int {
        val db = store.writableDatabase
        val sourceIds = mutableListOf<String>()
        db.rawQuery("SELECT source_id FROM memory_sources WHERE user_id=? AND type='conversation' AND ref_id=?",
            arrayOf(userId, conversationId)).use { c -> while (c.moveToNext()) sourceIds += c.getString(0) }
        val recordIds = mutableListOf<String>()
        for (sid in sourceIds) {
            db.rawQuery("SELECT record_id FROM memory_records WHERE owner_user_id=? AND source_id=?",
                arrayOf(userId, sid)).use { c -> while (c.moveToNext()) recordIds += c.getString(0) }
        }
        var removed = 0
        for (rid in recordIds) if (deleteCascade(rid, userId)) removed++
        db.delete("memory_summaries", "conversation_id=? AND user_id=?", arrayOf(conversationId, userId))
        db.delete("memory_sources", "user_id=? AND type='conversation' AND ref_id=?", arrayOf(userId, conversationId))
        db.delete("memory_candidates", "owner_user_id=? AND source_id LIKE ?", arrayOf(userId, "%$conversationId%"))
        db.execSQL(
            "UPDATE memory_jobs SET status='done', last_error='opted_out', updated_at=? " +
                "WHERE user_id=? AND conversation_id=? AND status IN ('scheduled','running')",
            arrayOf(System.currentTimeMillis(), userId, conversationId),
        )
        bump()
        return removed
    }

    fun isTombstoned(userId: String, key: String, content: String): Boolean {
        val c = store.readableDatabase.rawQuery(
            "SELECT 1 FROM memory_deletion_records WHERE user_id=? AND (record_key=? OR content_hash=?) LIMIT 1",
            arrayOf(userId, key, hash(content)),
        )
        return try { c.moveToFirst() } finally { c.close() }
    }

    // ----------------------------------------------------------- indexing

    fun index(recordId: String, content: String) {
        val db = store.writableDatabase
        db.delete("memory_index_terms", "record_id=?", arrayOf(recordId))
        val tokens = tokenize(content).distinct()
        for (t in tokens) {
            db.insertWithOnConflict("memory_index_terms", null, ContentValues().apply {
                put("record_id", recordId); put("token", hashToken(t)); put("weight", 1.0)
            }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun searchTokens(userId: String?, space: String, query: String, limit: Int = 20): List<String> {
        val tokens = tokenize(query).distinct().take(12)
        if (tokens.isEmpty()) return emptyList()
        val placeholders = tokens.joinToString(",") { "?" }
        val owner = if (space == "personal") userId else null
        val args = mutableListOf<String?>()
        args += spaceId(space, owner)
        val ownerClause = if (owner == null) "r.owner_user_id IS NULL" else "r.owner_user_id=?".also { args += owner }
        tokens.forEach { args += hashToken(it) }
        args += limit.toString()
        val c = store.readableDatabase.rawQuery(
            "SELECT r.record_id,COUNT(*) AS hits FROM memory_index_terms i " +
                "JOIN memory_records r ON r.record_id=i.record_id " +
                "WHERE r.space_id=? AND $ownerClause AND r.status IN ('ACTIVE','DISPUTED') " +
                "AND i.token IN ($placeholders) GROUP BY r.record_id ORDER BY hits DESC LIMIT ?",
            args.toTypedArray(),
        )
        val out = mutableListOf<String>()
        while (c.moveToNext()) out += c.getString(0)
        c.close(); return out
    }

    fun indexIfCurrent(item: MemoryItem, model: String, version: String, vector: FloatArray) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val current = getItem(item.id) ?: return
            if (current.version != item.version || current.content != item.content) return
            putEmbedding(item.id, model, version, vector)
            index(item.id, item.content)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun putEmbedding(recordId: String, model: String, version: String, vector: FloatArray) {
        val bytes = java.nio.ByteBuffer.allocate(vector.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (v in vector) bytes.putFloat(v)
        store.writableDatabase.insertWithOnConflict("memory_embeddings", null, ContentValues().apply {
            put("record_id", recordId); put("model", model); put("version", version)
            put("dim", vector.size); put("vector", crypto.encrypt(bytes.array()))
            put("updated_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
        bump()
    }

    fun embeddings(userId: String?, space: String, model: String): List<Pair<String, FloatArray>> {
        val ownerClause = if (userId == null) "r.owner_user_id IS NULL" else "r.owner_user_id=?"
        val args = mutableListOf(spaceId(space, userId))
        if (userId != null) args += userId
        args += model
        val c = store.readableDatabase.rawQuery(
            "SELECT e.record_id,e.vector FROM memory_embeddings e JOIN memory_records r ON r.record_id=e.record_id " +
                "WHERE r.space_id=? AND $ownerClause AND r.status='ACTIVE' AND e.model=?",
            args.toTypedArray(),
        )
        val out = mutableListOf<Pair<String, FloatArray>>()
        while (c.moveToNext()) {
            val raw = try { crypto.decrypt(c.getBlob(1)) } catch (_: Throwable) { null } ?: continue
            val bb = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val v = FloatArray(raw.size / 4) { bb.float }
            out += c.getString(0) to v
        }
        c.close(); return out
    }

    fun countEmbeddings(model: String): Int {
        val c = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM memory_embeddings WHERE model=?", arrayOf(model))
        val n = try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
        return n
    }

    fun countJobs(): Int {
        val c = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM memory_jobs WHERE status IN ('scheduled','running')", null)
        val n = try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
        return n
    }

    // --------------------------------------------------------------- jobs

    fun enqueueJob(
        idempotencyKey: String, type: String, userId: String, conversationId: String?,
        scheduledAt: Long, priority: Int = 5, payload: String = "{}",
    ): String? {
        val id = "job_" + store.random(12)
        return try {
            store.writableDatabase.insertOrThrow("memory_jobs", null, ContentValues().apply {
                put("job_id", id); put("idempotency_key", idempotencyKey); put("type", type)
                put("user_id", userId); put("conversation_id", conversationId)
                put("status", "scheduled"); put("priority", priority); put("scheduled_at", scheduledAt)
                put("attempts", 0); put("max_attempts", 3)
                put("payload", crypto.encrypt(payload.toByteArray(Charsets.UTF_8)))
                put("created_at", System.currentTimeMillis()); put("updated_at", System.currentTimeMillis())
            })
            id
        } catch (_: Throwable) { null }
    }

    fun dueJobs(now: Long, limit: Int = 5): List<Map<String, Any?>> {
        val c = store.readableDatabase.rawQuery(
            "SELECT job_id,type,user_id,conversation_id,payload,attempts,max_attempts FROM memory_jobs " +
                "WHERE status='scheduled' AND scheduled_at<=? ORDER BY priority,scheduled_at LIMIT ?",
            arrayOf(now.toString(), limit.toString()),
        )
        val out = mutableListOf<Map<String, Any?>>()
        while (c.moveToNext()) {
            val payload = if (c.isNull(4)) "{}" else try { String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8) } catch (_: Throwable) { "{}" }
            out += mapOf(
                "jobId" to c.getString(0), "type" to c.getString(1), "userId" to c.getString(2),
                "conversationId" to if (c.isNull(3)) null else c.getString(3),
                "payload" to payload, "attempts" to c.getInt(5), "maxAttempts" to c.getInt(6),
            )
        }
        c.close(); return out
    }

    fun markJob(jobId: String, status: String, error: String? = null) {
        store.writableDatabase.execSQL(
            "UPDATE memory_jobs SET status=?, attempts=attempts+CASE WHEN ?='failed' THEN 1 ELSE 0 END, " +
                "updated_at=?, last_error=? WHERE job_id=?",
            arrayOf(status, status, System.currentTimeMillis(), error?.take(500), jobId),
        )
    }

    fun retryJob(jobId: String, nextAt: Long, error: String) {
        store.writableDatabase.execSQL(
            "UPDATE memory_jobs SET status='scheduled', attempts=attempts+1, scheduled_at=?, updated_at=?, last_error=? WHERE job_id=?",
            arrayOf(nextAt, System.currentTimeMillis(), error.take(500), jobId),
        )
    }

    // ------------------------------------------------------------ profiles

    fun upsertAttribute(attr: ProfileAttribute) {
        val existing = store.readableDatabase.rawQuery(
            "SELECT attribute_id,version FROM profile_attributes WHERE user_id=? AND attribute_key=? AND status='active' LIMIT 1",
            arrayOf(attr.userId, attr.key),
        )
        val id: String
        val version: Int
        try {
            if (existing.moveToFirst()) { id = existing.getString(0); version = maxOf(existing.getInt(1) + 1, attr.version) }
            else { id = attr.id; version = attr.version }
        } finally { existing.close() }
        store.writableDatabase.insertWithOnConflict("profile_attributes", null, ContentValues().apply {
            put("attribute_id", id); put("user_id", attr.userId); put("attribute_key", attr.key)
            put("value", crypto.encrypt(attr.value.toByteArray(Charsets.UTF_8)))
            put("value_type", attr.valueType); put("confidence", attr.confidence)
            put("source_record_id", attr.sourceRecordId); put("status", attr.status)
            put("version", version); put("updated_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listAttributes(userId: String): List<ProfileAttribute> {
        val c = store.readableDatabase.rawQuery(
            "SELECT attribute_id,user_id,attribute_key,value,value_type,confidence,source_record_id,status,version " +
                "FROM profile_attributes WHERE user_id=? AND status='active' ORDER BY attribute_key",
            arrayOf(userId),
        )
        val out = mutableListOf<ProfileAttribute>()
        while (c.moveToNext()) out += ProfileAttribute(
            c.getString(0), c.getString(1), c.getString(2),
            String(crypto.decrypt(c.getBlob(3)), Charsets.UTF_8), c.getString(4),
            c.getFloat(5), if (c.isNull(6)) null else c.getString(6), c.getString(7), c.getInt(8),
        )
        c.close(); return out
    }

    // ------------------------------------------------------------ projects

    fun upsertProject(project: ProjectItem): String {
        val id = listProjects(project.userId).firstOrNull { it.name.equals(project.name, ignoreCase = true) }?.id ?: project.id
        store.writableDatabase.insertWithOnConflict("projects", null, ContentValues().apply {
            put("project_id", id); put("user_id", project.userId)
            put("name", crypto.encrypt(project.name.toByteArray(Charsets.UTF_8)))
            put("description", crypto.encrypt(project.description.toByteArray(Charsets.UTF_8)))
            put("goal", crypto.encrypt(project.goal.toByteArray(Charsets.UTF_8)))
            put("status", project.status); put("created_at", project.createdAt)
            put("updated_at", project.updatedAt)
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
        return id
    }

    fun projectSourceRecord(projectId: String): String? {
        val c = store.readableDatabase.rawQuery(
            "SELECT memory_id FROM project_links WHERE project_id=? AND memory_id IS NOT NULL ORDER BY created_at DESC LIMIT 1",
            arrayOf(projectId),
        )
        return try { if (c.moveToFirst()) c.getString(0) else null } finally { c.close() }
    }

    fun listProjects(userId: String): List<ProjectItem> {
        val c = store.readableDatabase.rawQuery(
            "SELECT project_id,user_id,name,description,goal,status,created_at,updated_at FROM projects WHERE user_id=? ORDER BY updated_at DESC",
            arrayOf(userId),
        )
        val out = mutableListOf<ProjectItem>()
        while (c.moveToNext()) out += ProjectItem(
            c.getString(0), c.getString(1),
            String(crypto.decrypt(c.getBlob(2)), Charsets.UTF_8),
            String(crypto.decrypt(c.getBlob(3)), Charsets.UTF_8),
            String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8),
            c.getString(5), c.getLong(6), c.getLong(7),
        )
        c.close(); return out
    }

    fun linkProject(projectId: String, conversationId: String?, memoryId: String?, relation: String) {
        store.writableDatabase.insert("project_links", null, ContentValues().apply {
            put("link_id", "pl_" + store.random(12)); put("project_id", projectId)
            put("conversation_id", conversationId); put("memory_id", memoryId)
            put("relation", relation); put("created_at", System.currentTimeMillis())
        })
    }

    fun saveSummary(conversationId: String, userId: String, content: String) {
        store.writableDatabase.insertWithOnConflict("memory_summaries", null, ContentValues().apply {
            put("summary_id", "sum_" + store.random(12)); put("conversation_id", conversationId)
            put("user_id", userId); put("content", crypto.encrypt(content.toByteArray(Charsets.UTF_8)))
            put("created_at", System.currentTimeMillis()); put("updated_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listSummaries(userId: String, limit: Int = 5): List<Pair<String, String>> {
        val c = store.readableDatabase.rawQuery(
            "SELECT summary_id,content FROM memory_summaries WHERE user_id=? ORDER BY updated_at DESC LIMIT ?",
            arrayOf(userId, limit.toString()),
        )
        val out = mutableListOf<Pair<String, String>>()
        while (c.moveToNext()) {
            val text = try { String(crypto.decrypt(c.getBlob(1)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            out += c.getString(0) to text
        }
        c.close(); return out
    }

    /** Summary id, conversation id and decrypted text for policy-aware context. */
    fun listSummariesDetailed(userId: String, limit: Int = 5): List<Triple<String, String, String>> {
        val c = store.readableDatabase.rawQuery(
            "SELECT conversation_id,summary_id,content FROM memory_summaries WHERE user_id=? ORDER BY updated_at DESC LIMIT ?",
            arrayOf(userId, limit.toString()),
        )
        val out = mutableListOf<Triple<String, String, String>>()
        while (c.moveToNext()) {
            val text = try { String(crypto.decrypt(c.getBlob(2)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            out += Triple(c.getString(0), c.getString(1), text)
        }
        c.close(); return out
    }

    // ------------------------------------------------------------- policy

    fun getPolicy(userId: String, space: String, category: String): Triple<Boolean, Boolean, Boolean> {
        val c = store.readableDatabase.rawQuery(
            "SELECT context_allowed,cloud_allowed,auto_extract FROM memory_access_policies WHERE user_id=? AND space_kind=? AND category=?",
            arrayOf(userId, space, category),
        )
        return try {
            if (c.moveToFirst()) Triple(c.getInt(0) != 0, c.getInt(1) != 0, c.getInt(2) != 0)
            else when (category) {
                "HEALTH", "FINANCIAL", "ADDRESS", "DOCUMENT", "THIRD_PARTY", "MINOR", "SECRET" ->
                    Triple(true, false, false)
                else -> Triple(true, true, true)
            }
        } finally { c.close() }
    }

    fun setPolicy(userId: String, space: String, category: String, contextAllowed: Boolean, cloudAllowed: Boolean, autoExtract: Boolean) {
        val existing = store.readableDatabase.rawQuery(
            "SELECT policy_id FROM memory_access_policies WHERE user_id=? AND space_kind=? AND category=? LIMIT 1",
            arrayOf(userId, space, category),
        )
        val id = try { if (existing.moveToFirst()) existing.getString(0) else "pol_" + store.random(12) } finally { existing.close() }
        store.writableDatabase.insertWithOnConflict("memory_access_policies", null, ContentValues().apply {
            put("policy_id", id); put("user_id", userId)
            put("space_kind", space); put("category", category)
            put("context_allowed", if (contextAllowed) 1 else 0)
            put("cloud_allowed", if (cloudAllowed) 1 else 0)
            put("auto_extract", if (autoExtract) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ------------------------------------------------------------ helpers

    private fun readItem(c: android.database.Cursor): MemoryItem {
        val content = try { String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8) } catch (_: Throwable) { "" }
        return MemoryItem(
            id = c.getString(0), space = spaceKind(c.getString(1)), ownerUserId = if (c.isNull(2)) null else c.getString(2),
            type = c.getString(3), content = content,
            sourceId = if (c.isNull(21)) null else c.getString(21),
            confidence = c.getFloat(6), createdAt = c.getLong(7), updatedAt = c.getLong(8),
            validTo = if (c.isNull(9)) null else c.getLong(9),
            status = try { MemoryStatus.valueOf(c.getString(10)) } catch (_: Throwable) { MemoryStatus.ACTIVE },
            version = c.getInt(11), recordKey = c.getString(12) ?: "",
            validFrom = if (c.isNull(13)) null else c.getLong(13),
            lastVerified = if (c.isNull(15)) null else c.getLong(15),
            salience = c.getFloat(16),
            sensitivity = try { MemorySensitivity.valueOf(c.getString(17)) } catch (_: Throwable) { MemorySensitivity.NORMAL },
            origin = try { MemoryOrigin.valueOf(c.getString(18)) } catch (_: Throwable) { MemoryOrigin.USER_STATED },
            contextAllowed = c.getInt(19) != 0, cloudAllowed = c.getInt(20) != 0,
        )
    }

    private fun spaceId(space: String, owner: String?): String =
        if (space == "personal") "personal:${owner ?: "unknown"}" else space

    private fun spaceKind(id: String): String = if (id.startsWith("personal:")) "personal" else id

    private fun tokenize(text: String): List<String> =
        Regex("[а-яёa-z0-9]{3,}").findAll(text.lowercase().replace('ё', 'е')).map { it.value }.toList()

    private fun hashToken(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
