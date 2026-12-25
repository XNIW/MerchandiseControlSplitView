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

    // Keep ownership checks constant per slice. The complete intent proof
    // follows the last slice, under the same change fence as physical rows.
    private suspend fun ownsPreparation(): Boolean =
        db.syncRecoveryJournalDao().get() == journal &&
            db.syncRecoveryBaselineDao().get() == previous &&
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

    // A bounded set of single, undispatched edit revisions can be left in
    // place only if staging still contains their exact, versioned base.
    // The full transaction validates ledger lineage and appends the transfer.
    // Seals, decisions, additional edits and incomplete bases use the overlay.
    private suspend fun pendingEdits(): Map<Long, Set<String>>? {
        val owner = activeSql.query("SELECT ownerUserId FROM sync_event_outbox LIMIT 1").use {
            if (!it.moveToFirst()) return emptyMap()
            it.getString(0)
        }
        if (task126OwnerHash(owner) != previous.ownerHash ||
            activeSql.exists("SELECT 1 FROM sync_event_outbox LIMIT 1 OFFSET 64") ||
            activeSql.exists("""SELECT 1 FROM sync_event_outbox WHERE eventType<>? OR ownerUserId<>?
                OR storeScope<>? OR length(CAST(metadataJson AS BLOB)) NOT BETWEEN 1 AND 16384 LIMIT 1""",
                BUSINESS_RESOLUTION_EVENT, owner, previous.storeScope)) return null
        val entries = readLocalBusinessEntries(db, owner, previous.storeScope)
        if (entries.size != db.syncEventOutboxDao().countAll()) return null
        val edits = mutableMapOf<Long, Set<String>>()
        for (entry in entries) {
            val record = BusinessResolutionLedger.decode(entry)
            val intent = record.intent ?: return null
            val base = intent.provenBase ?: return null
            val id = record.productId ?: return null
            if (id in edits || record.generationId != previous.generationId ||
                record.scope.shop != previous.shopId || record.scope.device != previous.deviceId ||
                record.kind != "intent_provenance" || intent.priorResolutionIds.isNotEmpty() ||
                intent.dispatchOperationKeys.isNotEmpty() || intent.supersedesProvenanceId != null ||
                intent.parentRevision + 1 != intent.revision || base.deletedAt != null) return null
            val ref = db.productRemoteRefDao().getByProductId(id) ?: return null
            val remoteRef = stage.productRemoteRefDao().getByProductId(id) ?: return null
            val source = stage.productDao().getById(id) ?: return null
            val local = db.productDao().getById(id) ?: return null
            if (ref.remoteId != record.remoteId || ref.remoteUpdatedAt != base.updatedAt ||
                ref.lastRemotePayloadFingerprint != fingerprintProductInbound(base) ||
                ref.localChangeRevision != intent.revision || ref.lastSyncedLocalRevision != intent.parentRevision ||
                ref.localChangedFields != intent.intendedFields.sorted().joinToString(",") ||
                remoteRef.localChangeRevision != remoteRef.lastSyncedLocalRevision || remoteRef.localChangedFields != null ||
                local != intent.desired.product()) return null
            val fields = mutableSetOf<String>()
            for (field in intent.intendedFields) {
                val column = when (field) {
                    "barcode" -> "barcode".takeIf { source.barcode == base.barcode }
                    "productname" -> "productName".takeIf { source.productName == base.productName }
                    "secondproductname" -> "secondProductName".takeIf { source.secondProductName == base.secondProductName }
                    "itemnumber" -> "itemNumber".takeIf { source.itemNumber == base.itemNumber }
                    "purchaseprice" -> "purchasePrice".takeIf { source.purchasePrice == base.purchasePrice }
                    "retailprice" -> "retailPrice".takeIf { source.retailPrice == base.retailPrice }
                    "stockquantity" -> "stockQuantity".takeIf { source.stockQuantity == base.stockQuantity }
                    else -> null
                } ?: return null
                fields += column
            }
            edits[id] = fields
        }
        return edits
    }

    private suspend fun equalRows(spec: RecoveryTableSpec, edits: Map<Long, Set<String>>): Boolean {
        val product = spec.table == "products"
        val productRef = spec.table == "product_remote_refs"
        val key = spec.columns.indexOf(if (productRef) "productId" else "id")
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
                    val dirty = if ((product || productRef) && edits.isNotEmpty()) edits[a.getLong(key)] else null
                    if (dirty != null && productRef) {
                        // Only the pending revision and its mask may differ.
                        // Both stores still have to agree on the synced revision,
                        // reference identity, fingerprint and server timestamp.
                        for (i in spec.columns.indices) {
                            if (i != revision && spec.columns[i] != "localChangedFields" && !equalField(a, b, i)) return false
                        }
                    } else {
                        if (revision >= 0 && (synced < 0 || a.isNull(revision) || a.isNull(synced) ||
                                a.getLong(revision) != a.getLong(synced))) return false
                        for (i in spec.columns.indices) {
                            if (dirty?.contains(spec.columns[i]) != true && !equalField(a, b, i)) return false
                        }
                    }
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
        val edits = pendingEdits() ?: return false
        if (edits.isNotEmpty()) ShopSyncRecoveryTestHooks.phase("verified_local_edits")
        for (spec in BUSINESS_COPY_ORDER + MANIFEST_TABLE) {
            if (!equalRows(spec, edits)) {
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
