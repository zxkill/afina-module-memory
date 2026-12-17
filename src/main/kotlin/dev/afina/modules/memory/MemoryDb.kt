package dev.afina.modules.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.security.SecureRandom
import java.util.Base64

/**
 * Module-owned memory database. The schema matches the former core tables so
 * one-time migration can copy rows verbatim; after that the module is the only
 * writer.
 */
class MemoryDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, 2) {

    private val rng = SecureRandom()
    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE memory_spaces(space_id TEXT PRIMARY KEY, kind TEXT, owner_user_id TEXT, name TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_records(record_id TEXT PRIMARY KEY, space_id TEXT, owner_user_id TEXT, type TEXT, content BLOB, source TEXT, confidence REAL, created_at INTEGER, updated_at INTEGER, expires_at INTEGER, status TEXT, version INTEGER, record_key TEXT, valid_from INTEGER, valid_to INTEGER, last_verified INTEGER, salience REAL DEFAULT 0.5, sensitivity TEXT DEFAULT 'normal', origin TEXT DEFAULT 'user_stated', context_allowed INTEGER DEFAULT 1, cloud_allowed INTEGER DEFAULT 1, structured BLOB, source_id TEXT)")
        db.execSQL("CREATE INDEX idx_memory_space ON memory_records(space_id, owner_user_id, status)")
        db.execSQL("CREATE TABLE memory_sources(source_id TEXT PRIMARY KEY, user_id TEXT, type TEXT, ref_id TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_evidence(evidence_id TEXT PRIMARY KEY, record_id TEXT, source_id TEXT, message_id TEXT, excerpt BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_revisions(revision_id TEXT PRIMARY KEY, record_id TEXT, version INTEGER, content BLOB, status TEXT, changed_by TEXT, reason BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_relations(relation_id TEXT PRIMARY KEY, from_id TEXT, to_id TEXT, relation TEXT, confidence REAL, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_entities(entity_id TEXT PRIMARY KEY, user_id TEXT, name BLOB, type TEXT, aliases BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_candidates(candidate_id TEXT PRIMARY KEY, job_id TEXT, space_id TEXT, owner_user_id TEXT, type TEXT, record_key TEXT, content BLOB, structured BLOB, source_id TEXT, confidence REAL, salience REAL, sensitivity TEXT, origin TEXT, status TEXT, created_at INTEGER, applied_record_id TEXT)")
        db.execSQL("CREATE TABLE memory_embeddings(record_id TEXT, model TEXT, version TEXT, dim INTEGER, vector BLOB, updated_at INTEGER, PRIMARY KEY(record_id,model))")
        db.execSQL("CREATE TABLE memory_conflicts(conflict_id TEXT PRIMARY KEY, user_id TEXT, record_key TEXT, record_a TEXT, record_b TEXT, status TEXT, created_at INTEGER, resolved_at INTEGER)")
        db.execSQL("CREATE TABLE memory_summaries(summary_id TEXT PRIMARY KEY, conversation_id TEXT, user_id TEXT, content BLOB, created_at INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE profile_attributes(attribute_id TEXT PRIMARY KEY, user_id TEXT, attribute_key TEXT, value BLOB, value_type TEXT, confidence REAL, source_record_id TEXT, status TEXT, version INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE memory_jobs(job_id TEXT PRIMARY KEY, idempotency_key TEXT UNIQUE, type TEXT, user_id TEXT, conversation_id TEXT, status TEXT, priority INTEGER, scheduled_at INTEGER, attempts INTEGER, max_attempts INTEGER, payload BLOB, last_error TEXT, created_at INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE memory_feedback(feedback_id TEXT PRIMARY KEY, record_id TEXT, user_id TEXT, action TEXT, value BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_access_policies(policy_id TEXT PRIMARY KEY, user_id TEXT, space_kind TEXT, category TEXT, context_allowed INTEGER, cloud_allowed INTEGER, auto_extract INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE memory_deletion_records(deletion_id TEXT PRIMARY KEY, user_id TEXT, record_id TEXT, scope TEXT, reason TEXT, record_key TEXT, content_hash TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE projects(project_id TEXT PRIMARY KEY, user_id TEXT, name BLOB, description BLOB, goal BLOB, status TEXT, created_at INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE project_links(link_id TEXT PRIMARY KEY, project_id TEXT, conversation_id TEXT, memory_id TEXT, relation TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_index_terms(record_id TEXT, token TEXT, weight REAL, PRIMARY KEY(record_id,token))")
        db.execSQL("CREATE TABLE memory_attachments(attachment_id TEXT PRIMARY KEY, user_id TEXT, record_id TEXT, name BLOB, mime TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_chronicle(user_id TEXT PRIMARY KEY, payload BLOB, updated_at INTEGER)")
        db.execSQL("CREATE INDEX idx_records_owner ON memory_records(owner_user_id, space_id, status, updated_at)")
        db.execSQL("CREATE INDEX idx_records_key ON memory_records(owner_user_id, space_id, record_key, status)")
        db.execSQL("CREATE INDEX idx_evidence_record ON memory_evidence(record_id)")
        db.execSQL("CREATE INDEX idx_candidates_status ON memory_candidates(owner_user_id, status, created_at)")
        db.execSQL("CREATE INDEX idx_jobs_due ON memory_jobs(status, scheduled_at, priority)")
        db.execSQL("CREATE INDEX idx_index_token ON memory_index_terms(token)")
        db.execSQL("CREATE INDEX idx_profile_user ON profile_attributes(user_id, status)")
        db.execSQL("CREATE INDEX idx_projects_user ON projects(user_id, status)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migrations are additive; keep data and add columns/tables above.
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_chronicle(user_id TEXT PRIMARY KEY, payload BLOB, updated_at INTEGER)")
        }
    }

    fun random(bytes: Int): String {
        val data = ByteArray(bytes)
        rng.nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    /**
     * Copies the legacy core memory tables once. The module then owns the only
     * live copy. Safe to call on every start: the marker prevents re-import.
     */
    fun migrateFromCore() {
        val marker = File(appContext.filesDir, MIGRATION_MARKER)
        if (marker.isFile) return
        try {
            migrateFromCoreInternal(marker)
        } catch (_: Throwable) {
            // A failed legacy import must not block installing the module. The
            // module starts with an empty database; a later export/import can
            // restore the old rows without touching live SQLite locks.
            marker.writeText("skipped:${System.currentTimeMillis()}")
        }
    }

    private fun migrateFromCoreInternal(marker: File) {
        val core = appContext.getDatabasePath("core.db")
        if (!core.isFile) {
            marker.writeText(System.currentTimeMillis().toString())
            return
        }
        // Never attach the live core database: CoreStore keeps it in WAL mode
        // and ATTACH would hit "database is locked". A byte copy of the main
        // file plus its WAL/SHM is a consistent read-only snapshot for the
        // one-time import.
        val snapshotDir = File(appContext.cacheDir, "memory-migration-v3").apply { mkdirs() }
        snapshotDir.listFiles()?.forEach { it.delete() }
        val snapshot = File(snapshotDir, "core.db")
        // The core checkpoints WAL before installing a module, so the main
        // file alone is a consistent snapshot. Copying -wal/-shm from a live
        // database brings SQLite lock state and fails with "database is locked".
        core.copyTo(snapshot, overwrite = true)
        runCatching { writableDatabase.execSQL("DETACH DATABASE legacy") }
        writableDatabase.beginTransaction()
        try {
            writableDatabase.execSQL("ATTACH DATABASE ? AS legacy", arrayOf(snapshot.absolutePath))
            try {
                for (table in LEGACY_TABLES) {
                    if (!legacyHasTable(table)) continue
                    writableDatabase.execSQL(
                        "INSERT OR IGNORE INTO main.$table SELECT * FROM legacy.$table",
                    )
                }
            } finally {
                writableDatabase.execSQL("DETACH DATABASE legacy")
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
            snapshot.delete()
            File(snapshot.path + "-wal").delete()
            File(snapshot.path + "-shm").delete()
        }
        marker.writeText(System.currentTimeMillis().toString())
    }

    private fun legacyHasTable(table: String): Boolean {
        writableDatabase.rawQuery(
            "SELECT 1 FROM legacy.sqlite_master WHERE type='table' AND name=? LIMIT 1",
            arrayOf(table),
        ).use { cursor -> return cursor.moveToFirst() }
    }

    companion object {
        private const val DB_NAME = "afina-memory-v3.db"
        private const val MIGRATION_MARKER = "afina-memory-module-v3.migrated"
        private val LEGACY_TABLES = listOf(
            "memory_spaces", "memory_records", "memory_sources", "memory_evidence",
            "memory_revisions", "memory_relations", "memory_entities", "memory_candidates",
            "memory_embeddings", "memory_conflicts", "memory_summaries", "profile_attributes",
            "memory_jobs", "memory_feedback", "memory_access_policies", "memory_deletion_records",
            "projects", "project_links", "memory_index_terms", "memory_attachments",
        )
    }
}
