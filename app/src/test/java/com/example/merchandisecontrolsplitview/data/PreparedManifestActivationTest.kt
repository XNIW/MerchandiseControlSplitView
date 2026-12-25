package com.example.merchandisecontrolsplitview.data

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PreparedManifestActivationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val activeName = "live-${UUID.randomUUID()}.db"
    private val stageName = "staging-${UUID.randomUUID()}.db"
    private lateinit var active: AppDatabase
    private lateinit var staging: AppDatabase
    private val old = SyncRecoveryBaseline(generationId = "previous", ownerHash = task126OwnerHash("owner"),
        storeScope = "shop:shop", shopId = "shop", deviceId = "device", scopeKind = "shop",
        scopeKey = "shop", checkpointJson = "a", activatedAtMs = 1L)
    private val next = old.copy(generationId = "next", checkpointJson = "b", activatedAtMs = 2L)
    private val journal = SyncRecoveryJournal(ownerHash = old.ownerHash, storeScope = old.storeScope,
        shopId = old.shopId, deviceId = old.deviceId, authorizationMode = SyncRecoveryAuthorizationModes.SAME_SCOPE,
        runId = next.generationId, phase = SyncRecoveryJournalPhases.READY_TO_ACTIVATE, reason = "test",
        blockingEventId = null, attemptCount = 1, createdAtMs = 1L, updatedAtMs = 2L, nextRetryAtMs = null)
    private fun open(name: String) = Room.databaseBuilder(app, AppDatabase::class.java, name)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).allowMainThreadQueries()
        .addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray()).build()

    private fun candidate() = PreparedManifestActivation(active, staging, journal, old, next)

    @Before
    fun setup() = runBlocking {
        active = open(activeName)
        staging = open(stageName)
        for ((db, generation) in listOf(active to old, staging to next)) {
            db.withTransaction {
                db.syncRecoveryBaselineDao().upsert(generation)
                val sql = db.openHelper.writableDatabase
                sql.execSQL("INSERT INTO products(id, barcode, productName, retailPrice) VALUES(1,'0000123','test',1200)")
                sql.execSQL("""
                    WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<4101)
                    INSERT INTO sync_recovery_manifest(generationId,domain,remoteId,active,idLine,versionLine)
                    SELECT ?, 'products', CAST(i AS TEXT), 1, 'id', 'v' FROM n
                """.trimIndent(), arrayOf(generation.generationId))
            }
        }
        active.syncRecoveryJournalDao().upsert(journal)
    }

    @After
    fun cleanup() {
        ShopSyncRecoveryTestHooks.reset()
        if (::staging.isInitialized) staging.close()
        if (::active.isInitialized) active.close()
        app.deleteDatabase(activeName)
        app.deleteDatabase(stageName)
    }

    private fun count(id: String) = active.openHelper.readableDatabase.query(
        "SELECT count(*) FROM sync_recovery_manifest WHERE generationId=?", arrayOf(id)).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private suspend fun edit(queued: Boolean = true, sent: Boolean = false) {
        val scope = BusinessResolutionScope("owner", "shop:shop", "shop", "local", 1, 23, 1, "device")
        val base = InventoryProductRow("remote", scope.owner, scope.shop, "0000123", productName = "test",
            retailPrice = 1200.0, updatedAt = "2026-10-24T11:00:00.002123Z")
        val clean = ProductRemoteRef(productId = 1, remoteId = base.id, lastRemoteAppliedAt = 1L,
            lastRemotePayloadFingerprint = fingerprintProductInbound(base), remoteUpdatedAt = base.updatedAt)
        staging.productRemoteRefDao().insert(clean)
        active.productRemoteRefDao().insert(clean.copy(localChangeRevision = 1, localChangedFields = "retailprice"))
        val desired = requireNotNull(active.productDao().getById(1)).copy(retailPrice = 1650.0)
        active.productDao().update(desired)
        val entry = BusinessResolutionRecord(kind = "intent_provenance", recordId = "pending", scope = scope,
            generationId = old.generationId, checkpointDigest = "test", productId = 1, remoteId = base.id,
            intent = CatalogIntentProvenance(1, 0, CatalogProductSnapshot.from(desired), listOf("retailprice"),
                base, emptyList(), if (sent) listOf("business-write-v1:" + "a".repeat(64)) else emptyList()))
        if (queued) active.syncEventOutboxDao().insert(BusinessResolutionLedger.entry(entry, 1L))
    }

    @Test
    fun undispatchedPriceCanBeKeptUntilACompetingRevisionArrives() = runBlocking {
        edit()
        val proof = candidate()
        assertTrue(proof.prepare())
        active.withTransaction { assertTrue(proof.canPublish()) }
        active.productRemoteRefDao().incrementLocalRevision(1)
        active.withTransaction { assertFalse(proof.canPublish()) }
        assertEquals(1650.0, active.productDao().getById(1)?.retailPrice)
        assertEquals(1, active.syncEventOutboxDao().countAll())
        assertEquals(old, active.syncRecoveryBaselineDao().get())
    }

    @Test
    fun changedStagedPriceInvalidatesTheUnsentBaseEvenIfFingerprintLooksUnchanged() = runBlocking {
        edit()
        staging.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1750 WHERE id=1")
        assertFalse(candidate().prepare())
        assertEquals(1650.0, active.productDao().getById(1)?.retailPrice)
    }

    @Test
    fun aChangeOutsideTheDeclaredMaskCannotBeRetained() = runBlocking {
        edit()
        staging.openHelper.writableDatabase.execSQL("UPDATE products SET productName='new' WHERE id=1")
        assertFalse(candidate().prepare())
    }

    @Test
    fun aDispatchOrAnUnprovenRevisionRequiresOverlay() = runBlocking {
        edit(sent = true)
        assertFalse(candidate().prepare())
    }

    @Test
    fun missingProvenanceCannotRetainADirtyProduct() = runBlocking {
        edit(queued = false)
        assertFalse(candidate().prepare())
    }

    @Test
    fun exactCopyCanSwitchAndOnlyRetiresTheOldManifest() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        assertEquals(4101, count(old.generationId))
        active.withTransaction {
            assertTrue(proof.canPublish())
            active.syncRecoveryBaselineDao().upsert(next)
            active.syncRecoveryJournalDao().upsert(journal.copy(phase = SyncRecoveryJournalPhases.ACTIVATED_CLEANUP_PENDING))
        }
        proof.retirePrevious()
        assertEquals(0, count(old.generationId))
        assertEquals(4101, count(next.generationId))
        assertEquals(next, active.syncRecoveryBaselineDao().get())
    }

    @Test
    fun interveningEditOnWriterInvalidatesProofEvenAfterAba() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        active.withTransaction {
            active.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1300")
            active.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1200")
        }
        active.withTransaction { assertFalse(proof.canPublish()) }
        assertEquals(old, active.syncRecoveryBaselineDao().get())
    }

    @Test
    fun editFromSecondConnectionIsRetained() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        val peer = open(activeName)
        try {
            peer.withTransaction { peer.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1300") }
        } finally { peer.close() }
        active.withTransaction { assertFalse(proof.canPublish()) }
        assertEquals(old, active.syncRecoveryBaselineDao().get())
        assertEquals(1300.0, active.productDao().findByBarcode("0000123")?.retailPrice)
    }

    @Test
    fun changedStagingOrPhysicalDataAtSameCountIsRejected() = runBlocking {
        staging.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1500")
        val proof = candidate()
        assertFalse(proof.prepare())
        active.withTransaction { assertFalse(proof.canPublish()) }
        assertEquals(old, active.syncRecoveryBaselineDao().get())
    }

    @Test
    fun stagingChangedAfterComparisonCannotPublish() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        staging.openHelper.writableDatabase.execSQL("UPDATE products SET retailPrice=1900")
        active.withTransaction { assertFalse(proof.canPublish()) }
    }

    @Test
    fun interruptionAndReopenLeaveOnlyPreviousBaselineAuthoritative() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        active.close()
        active = open(activeName)
        active.withTransaction { assertFalse(candidate().canPublish()) }
        assertEquals(old, active.syncRecoveryBaselineDao().get())
        assertEquals(4101, count(old.generationId))
        assertEquals(1200.0, active.productDao().findByBarcode("0000123")?.retailPrice)
        assertFalse(candidate().prepare())
    }

    @Test
    fun interruptionAfterFirstBatchKeepsOldRowsAndNeverPublishesThePrefix() = runBlocking {
        val proof = candidate()
        val attempt = launch {
            ShopSyncRecoveryTestHooks.activationPhaseTiming = { event, _ ->
                if (event == "slice_end") cancel()
            }
            proof.prepare()
        }
        attempt.join()
        ShopSyncRecoveryTestHooks.activationPhaseTiming = null
        assertTrue(attempt.isCancelled)
        active.withTransaction { assertFalse(proof.canPublish()) }
        active.close()
        active = open(activeName)
        assertEquals(old, active.syncRecoveryBaselineDao().get())
        assertEquals(journal, active.syncRecoveryJournalDao().get())
        assertEquals(4101, count(old.generationId))
        assertTrue(count(next.generationId) in 1 until 4101)
        assertFalse(candidate().prepare())
        assertEquals(1200.0, active.productDao().findByBarcode("0000123")?.retailPrice)
    }

    @Test
    fun differentGenerationOrJournalOrTombstoneCannotReuseProof() = runBlocking {
        val proof = candidate()
        assertTrue(proof.prepare())
        active.syncRecoveryJournalDao().upsert(journal.copy(runId = "other"))
        active.withTransaction { assertFalse(proof.canPublish()) }
        active.syncRecoveryJournalDao().upsert(journal)
        active.syncRecoveryBaselineDao().upsert(old.copy(checkpointJson = "edited"))
        active.withTransaction { assertFalse(proof.canPublish()) }
        active.syncRecoveryBaselineDao().upsert(old)
        active.openHelper.writableDatabase.execSQL("""
            INSERT INTO pending_catalog_tombstones(entityType,remoteId,enqueuedAtMs,attemptCount)
            VALUES('PRODUCT','held',100,0)
        """.trimIndent())
        active.withTransaction { assertFalse(proof.canPublish()) }
        assertEquals(old, active.syncRecoveryBaselineDao().get())
    }
}
