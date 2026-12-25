package com.example.merchandisecontrolsplitview.data

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/**
 * Only the baseline selects the active manifest. A partial batch is never a
 * publication. Never use a checkpoint, digest or row count as a substitute
 * for comparing the actual on-disk values.
 */
internal class PreparedManifestActivation(
    private val db: AppDatabase,
    private val stage: AppDatabase,
    private val journal: SyncRecoveryJournal,
    val previous: SyncRecoveryBaseline,
    val next: SyncRecoveryBaseline
) {
    private val activeSql get() = db.openHelper.writableDatabase
    private val stagedSql get() = stage.openHelper.writableDatabase

    // PRAGMA data_version is connection-relative and does not change for
    // writes by this connection. Pair it with total_changes() and a unique
    // TEMP token, always on the SQLite writer. A replacement connection, a
    // concurrent recovery or any intervening write invalidates the proof.
    private data class Stamp(val connection: String, val external: Long, val local: Long)
    private var verified = false
    private var activeStamp: Stamp? = null
    private var stagedStamp: Stamp? = null

    private fun stamp(sql: SupportSQLiteDatabase, initialize: Boolean): Stamp? {
        check(sql.inTransaction())
        if (initialize) {
            sql.execSQL("CREATE TEMP TABLE IF NOT EXISTS mc_activation_guard(id INTEGER PRIMARY KEY, token TEXT NOT NULL)")
            sql.execSQL("INSERT OR REPLACE INTO temp.mc_activation_guard VALUES(1,?)", arrayOf(UUID.randomUUID().toString()))
        } else if (!sql.exists("SELECT 1 FROM sqlite_temp_master WHERE type='table' AND name='mc_activation_guard'")) {
            return null
        }
        val version = sql.query("PRAGMA data_version").use {
            if (!it.moveToFirst() || it.isNull(0)) return null
            it.getLong(0)
        }
        return sql.query("SELECT token, total_changes() FROM temp.mc_activation_guard WHERE id=1").use {
            if (!it.moveToFirst()) null else Stamp(it.getString(0), version, it.getLong(1))
        }
    }

    private fun SupportSQLiteDatabase.exists(statement: String, vararg args: String) =
        query(statement, args).use { it.moveToFirst() }

    // Staging is private to this recovery. Fence even that database against
    // a late mutation. Run the final check while holding both writers.
    private inline fun <T> onStagingWriter(block: (SupportSQLiteDatabase) -> T): T {
        val sql = stagedSql
        sql.beginTransactionNonExclusive()
        try {
            val value = block(sql)
            sql.setTransactionSuccessful()
            return value
        } finally {
            sql.endTransaction()
        }
    }

    // A non-empty outbox, including a retained decision, must still use
    // the original overlay and its transfer/verification of local intent.
    private suspend fun ownsPreparation(): Boolean =
        db.syncRecoveryJournalDao().get() == journal &&
            db.syncRecoveryBaselineDao().get() == previous &&
            !activeSql.exists("SELECT 1 FROM sync_event_outbox LIMIT 1") &&
            !activeSql.exists("SELECT 1 FROM pending_catalog_tombstones LIMIT 1")

    private suspend fun <T> batch(block: suspend () -> T): T {
        val observer = ShopSyncRecoveryTestHooks.activationPhaseTiming
        var began = false
        try {
            return db.withTransaction {
                began = true
                ShopSyncRecoveryTestHooks.observeTiming(observer, "slice_start")
                block()
            }
        } finally {
            if (began) ShopSyncRecoveryTestHooks.observeTiming(observer, "slice_end")
        }
    }

    // The generation/domain/id primary key bounds each insert. No OFFSET
    // scans and no cross-connection ATTACH (which would disable WAL).
    private suspend fun copyManifest(): Boolean {
        var key: Pair<String, String>? = null
        while (true) {
            coroutineContext.ensureActive()
            val after = key
            val copied = batch {
                val sql = activeSql
                if (!ownsPreparation()) return@batch -1
                val range = if (after == null) "" else "AND (domain,remoteId) > (?,?)"
                val args = mutableListOf(next.generationId, previous.generationId)
                if (after != null) args.addAll(listOf(after.first, after.second))
                sql.execSQL("""
                    INSERT INTO sync_recovery_manifest(generationId,domain,remoteId,active,idLine,versionLine,identityLine,payloadDigest)
                    SELECT ?,domain,remoteId,active,idLine,versionLine,identityLine,payloadDigest
                    FROM sync_recovery_manifest WHERE generationId=? $range ORDER BY domain,remoteId LIMIT $BATCH_ROWS
                """.trimIndent(), args.toTypedArray())
                val count = sql.query("SELECT changes()").use { check(it.moveToFirst()); it.getInt(0) }
                if (count == BATCH_ROWS) {
                    key = sql.query("SELECT domain, remoteId FROM sync_recovery_manifest WHERE generationId=? " +
                        "ORDER BY domain DESC, remoteId DESC LIMIT 1", arrayOf(next.generationId)).use {
                        check(it.moveToFirst()); it.getString(0) to it.getString(1)
                    }
                }
                count
            }
            if (copied !in 0..BATCH_ROWS) return false
            if (copied < BATCH_ROWS) return true
            yield()
        }
    }

    private fun equalField(a: Cursor, b: Cursor, index: Int): Boolean {
        val type = a.getType(index)
        if (type != b.getType(index)) return false
        return when (type) {
            Cursor.FIELD_TYPE_NULL -> true
            Cursor.FIELD_TYPE_INTEGER -> a.getLong(index) == b.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> a.getDouble(index).toBits() == b.getDouble(index).toBits()
            Cursor.FIELD_TYPE_STRING -> a.getString(index) == b.getString(index)
            Cursor.FIELD_TYPE_BLOB -> a.getBlob(index).contentEquals(b.getBlob(index))
            else -> false
        }
    }

    private suspend fun equalRows(spec: RecoveryTableSpec): Boolean {
        val manifest = spec.table == "sync_recovery_manifest"
        // This column records the time a remote value actually replaced a
        // physical row. For an untouched row retain its existing, non-null time.
        val appliedColumn = spec.columns.indexOf("lastRemoteAppliedAt")
        val revision = spec.columns.indexOf("localChangeRevision")
        val synced = spec.columns.indexOf("lastSyncedLocalRevision")
        val columns = spec.columns.joinToString(",") {
            if (it == "lastRemoteAppliedAt") "CASE WHEN lastRemoteAppliedAt IS NOT NULL THEN 1 ELSE 0 END"
            else "`$it`"
        }
        val tail = if (manifest) "WHERE generationId=? ORDER BY domain,remoteId" else "ORDER BY rowid"
        val args = if (manifest) arrayOf(next.generationId) else emptyArray()
        val query = "SELECT $columns FROM `${spec.table}` $tail"
        activeSql.query(query, args).use { a ->
            stagedSql.query(query, args).use { b ->
                var rows = 0
                while (a.moveToNext()) {
                    if (rows++ % BATCH_ROWS == 0) coroutineContext.ensureActive()
                    if (!b.moveToNext()) return false
                    if (appliedColumn >= 0 && a.getInt(appliedColumn) != 1) return false
                    if (revision >= 0 && (synced < 0 || a.isNull(revision) || a.isNull(synced) ||
                            a.getLong(revision) != a.getLong(synced))) return false
                    for (i in spec.columns.indices) if (!equalField(a, b, i)) return false
                }
                return !b.moveToNext()
            }
        }
    }

    suspend fun prepare(): Boolean {
        verified = false
        if (previous.generationId == next.generationId ||
            previous.ownerHash != next.ownerHash || previous.storeScope != next.storeScope ||
            previous.deviceId != next.deviceId || previous.shopId != next.shopId ||
            previous.scopeKey != next.scopeKey || previous.scopeKind != next.scopeKind ||
            journal.phase != SyncRecoveryJournalPhases.READY_TO_ACTIVATE ||
            journal.runId != next.generationId || journal.ownerHash != next.ownerHash ||
            journal.storeScope != next.storeScope || journal.deviceId != next.deviceId ||
            journal.shopId != next.shopId || journal.authorizationMode != SyncRecoveryAuthorizationModes.SAME_SCOPE ||
            !activeSql.isWriteAheadLoggingEnabled ||
            !ownsPreparation()) return false
        if (activeSql.exists("SELECT 1 FROM sync_recovery_manifest WHERE generationId=? AND domain LIKE ? LIMIT 1",
                previous.generationId, LOCAL_ACK_BODY_PREFIX + "%") ||
            !activeSql.exists("SELECT 1 FROM sync_recovery_manifest WHERE generationId=? LIMIT 1 OFFSET 4095", previous.generationId) ||
            activeSql.exists("SELECT 1 FROM sync_recovery_manifest WHERE generationId<>? LIMIT 1", previous.generationId)) return false
        ShopSyncRecoveryTestHooks.phase("prepare_manifest")
        if (!copyManifest()) return false
        activeStamp = batch { if (ownsPreparation()) stamp(activeSql, true) else null } ?: return false
        stagedStamp = onStagingWriter { stamp(it, true) } ?: return false
        ShopSyncRecoveryTestHooks.phase("prepare_compare")
        if (stage.syncRecoveryBaselineDao().get() != next ||
            stagedSql.exists("SELECT 1 FROM sync_recovery_manifest WHERE generationId<>? LIMIT 1", next.generationId)) return false
        for (spec in BUSINESS_COPY_ORDER + MANIFEST_TABLE) {
            if (!equalRows(spec)) {
                if (ShopSyncRecoveryTestHooks.activationPhaseTiming != null) {
                    ShopSyncRecoveryTestHooks.phase("different_${spec.table}")
                }
                return false
            }
        }
        ShopSyncRecoveryTestHooks.phase("prepare_fk")
        if (activeSql.exists("PRAGMA foreign_key_check")) return false
        verified = true
        ShopSyncRecoveryTestHooks.phase("prepared")
        return true
    }

    suspend fun canPublish(): Boolean {
        check(activeSql.inTransaction())
        if (!verified || !ownsPreparation() || activeStamp == null || stagedStamp == null ||
            stamp(activeSql, false) != activeStamp) return false
        return onStagingWriter { stamp(it, false) == stagedStamp }
    }

    // Only the just-replaced generation can be removed. Batches that were
    // interrupted before publication remain invisible and force the next
    // recovery down the complete, transactional replacement path.
    suspend fun retirePrevious() {
        while (true) {
            coroutineContext.ensureActive()
            val more = batch {
                val current = db.syncRecoveryJournalDao().get()
                if (current?.phase != SyncRecoveryJournalPhases.ACTIVATED_CLEANUP_PENDING ||
                    current.runId != next.generationId || db.syncRecoveryBaselineDao().get() != next) {
                    return@batch false
                }
                activeSql.compileStatement("""
                    DELETE FROM sync_recovery_manifest WHERE rowid IN
                    (SELECT rowid FROM sync_recovery_manifest WHERE generationId=? LIMIT $BATCH_ROWS)
                """.trimIndent()).use {
                    it.bindString(1, previous.generationId)
                    it.executeUpdateDelete() == BATCH_ROWS
                }
            }
            if (!more) break
            yield()
        }
    }

    private companion object {
        const val BATCH_ROWS = 256
    }
}
