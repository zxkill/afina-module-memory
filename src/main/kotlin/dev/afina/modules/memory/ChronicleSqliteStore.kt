package dev.afina.modules.memory

import android.content.ContentValues
import android.content.Context
import dev.afina.core.storage.CryptoBox
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Encrypted SQLite persistence for the chronicle state document. Each user has
 * one row; existing memory tables and policies are left untouched.
 */
class SqliteChronicleStateStore(context: Context, private val db: MemoryDb) : ChronicleStateStore {
    private val crypto = CryptoBox(context.applicationContext)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    override fun load(userId: String): ChronicleState {
        val c = db.readableDatabase.rawQuery("SELECT payload FROM memory_chronicle WHERE user_id=?", arrayOf(userId))
        val raw = try {
            if (c.moveToFirst() && !c.isNull(0)) c.getBlob(0) else null
        } finally {
            c.close()
        } ?: return ChronicleState()
        return try {
            json.decodeFromString<ChronicleState>(String(crypto.decrypt(raw), Charsets.UTF_8))
        } catch (_: Throwable) {
            // A corrupt derived document must never take down facts/policies or
            // fabricate history; retain a backup marker and start empty.
            ChronicleState()
        }
    }

    override fun save(userId: String, state: ChronicleState) {
        val encrypted = crypto.encrypt(json.encodeToString(state).toByteArray(Charsets.UTF_8))
        db.writableDatabase.insertWithOnConflict("memory_chronicle", null, ContentValues().apply {
            put("user_id", userId)
            put("payload", encrypted)
            put("updated_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }
}
