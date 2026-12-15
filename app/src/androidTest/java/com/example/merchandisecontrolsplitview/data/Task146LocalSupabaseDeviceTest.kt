package com.example.merchandisecontrolsplitview.data

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.logging.LogLevel
import io.github.jan.supabase.postgrest.Postgrest
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real Supabase and Room. The separated test runner does not launch ordinary app auth or UI. */
@RunWith(AndroidJUnit4::class)
class Task146LocalSupabaseDeviceTest {
    @OptIn(SupabaseInternal::class)
    @Test
    fun recoverAndSyncCatalogWithLocalSession(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires the owned Supabase fixture", args.getString("task146LocalSupabase") == "true")
        check(instrumentation is MobileSyncPerformanceTestRunner)
        val target = instrumentation.targetContext
        check(target.applicationContext.javaClass == Application::class.java)
        val runId = args.getString("task146RunId").orEmpty()
        check(Regex("[a-z0-9-]{1,24}").matches(runId))
        val expectAdminTombstone = args.getString("task146AdminTombstone") == "true"
        val expectConditionalConflict = args.getString("task146ConditionalConflict") == "true"
        check(!expectAdminTombstone || !expectConditionalConflict)
        check(!(expectAdminTombstone || expectConditionalConflict) ||
            args.getString("task146ReadOnly") == "true")
        val secretInput = File(target.filesDir, "task146-supabase-$runId.json")
        val runRoot = File(target.cacheDir, "task146-supabase-${UUID.randomUUID()}")
        val context = T20IsolatedDatabaseContext(target, runRoot)
        var phase = "fixture"
        val timeoutMillis = when {
            expectConditionalConflict -> 540_000L
            expectAdminTombstone -> 420_000L
            else -> 150_000L
        }
        try {
            withTimeout(timeoutMillis) {
                val fixture = try {
                    Fixture(JSONObject(secretInput.readText()))
                } finally {
                    check(!secretInput.exists() || secretInput.delete())
                }
                val client = createSupabaseClient(fixture.url, fixture.anonKey) {
                    defaultLogLevel = LogLevel.NONE
                    requestTimeout = 12.seconds
                    install(Auth) {
                        autoLoadFromStorage = false
                        autoSaveToStorage = false
                        autoSetupPlatform = false
                        sessionManager = MemorySessionManager()
                        codeVerifierCache = MemoryCodeVerifierCache()
                    }
                    install(Postgrest)
                }
                try {
                    phase = "email_sign_in"
                    client.auth.signInWith(Email) {
                        email = fixture.email
                        password = fixture.password
                    }
                    check(client.auth.currentUserOrNull()?.id == fixture.owner)
                    val reader = SupabaseShopSyncReadRemoteDataSource(client)
                    val catalog = SupabaseCatalogRemoteDataSource(client)
                    if (expectConditionalConflict) {
                        phase = "native_conditional_conflict"
                        val control = File(target.filesDir, "task146-conflict-$runId")
                        val observed = verifyNativeConditionalConflict(catalog, fixture, control)
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("task146ConditionalConflict", "PASS")
                            putString("task146ConditionalConflictResult", observed.toString())
                        })
                        return@withTimeout
                    }
                    val prices = SupabaseProductPriceRemoteDataSource(client)
                    val events = SupabaseSyncEventRemoteDataSource(client)
                    val scope = task126ActiveOwnerStoreScope(fixture.owner, fixture.shop)
                    var androidRemoteId: String? = null
                    withDatabase(context) { db ->
                        phase = "recover_canonical_room"
                        recoverRoom(context, db, reader, client, fixture, scope, prepare = true)
                        phase = "catalog_read_room"
                        val (repository, tracker) = qualifiedRepository(db, reader, scope)
                        val seeded = requireNotNull(repository.findProductByBarcode(fixture.seedBarcode))
                        check(seeded.retailPrice == fixture.seedPrice && seeded.stockQuantity == fixture.seedQuantity)
                        check(seeded.supplierId != null && seeded.categoryId != null)
                        fixture.peer?.let { expected ->
                            val shared = requireNotNull(repository.findProductByBarcode(expected.barcode))
                            check(shared.productName == expected.name && shared.retailPrice == expected.price)
                            check(shared.stockQuantity == expected.quantity)
                        }

                        phase = "foreign_shop_access"
                        val foreign = catalog.fetchCatalog(fixture.foreignShop).getOrThrow()
                        check(foreign.products.isEmpty() && foreign.suppliers.isEmpty() && foreign.categories.isEmpty())

                        if (expectAdminTombstone) {
                            phase = "admin_tombstone"
                            val control = File(target.filesDir, "task146-tombstone-$runId")
                            val observed = verifyAdminTombstone(db, repository, fixture, scope.storeId, control) {
                                tracker.withBusinessDataScopeFlight(fixture.owner, fixture.shop) {
                                    repository.drainSyncEventsFromRemote(
                                        catalog, prices, events, fixture.owner, CatalogSyncProgressReporter { }, fixture.shop
                                    ).getOrThrow()
                                }
                            }
                            instrumentation.sendStatus(2, Bundle().apply {
                                putString("task146AdminTombstone", "PASS")
                                putString("task146AdminTombstoneResult", observed.toString())
                            })
                        }

                        if (args.getString("task146ReadOnly") != "true") {
                            phase = "save_without_transport"
                            val barcode = "ECO1215-ANDROID-$runId"
                            check(repository.findProductByBarcode(barcode) == null)
                            val localId = repository.addProductAndReturnId(Product(
                                barcode = barcode, productName = "Android cross-platform",
                                retailPrice = 8711.0, stockQuantity = 4.125,
                                categoryId = seeded.categoryId, supplierId = seeded.supplierId
                            ))
                            val pending = requireNotNull(db.productRemoteRefDao().getByProductId(localId))
                            check(pending.lastRemoteAppliedAt == null)
                            androidRemoteId = pending.remoteId
                            check(catalog.fetchCatalogByIds(emptySet(), emptySet(), setOf(pending.remoteId), fixture.shop.shopId)
                                .getOrThrow().products.isEmpty())
                        }
                    }

                    androidRemoteId?.let { remoteId ->
                        withDatabase(context) { db ->
                            phase = "reopen_pending_room"
                            val pending = requireNotNull(db.productRemoteRefDao().getByRemoteId(remoteId))
                            check(pending.lastRemoteAppliedAt == null)
                            val (repository, tracker) = qualifiedRepository(db, reader, scope)
                            val progress = CatalogSyncProgressReporter { }
                            phase = "publish_and_reconcile"
                            val first = tracker.withBusinessDataScopeFlight(fixture.owner, fixture.shop) {
                                repository.syncCatalogQuickWithEvents(
                                    catalog, prices, events, fixture.owner, progress, null, fixture.shop
                                ).getOrThrow()
                            }
                            check(!first.priceSyncFailed)
                            val expectWidening = args.getString("task146ExpectScopeWidening") == "true"
                            check(first.manualFullSyncRequired == expectWidening)
                            if (expectWidening) {
                                phase = "conservative_scope_recovery"
                                val before = requireNotNull(db.syncRecoveryBaselineDao().get())
                                val journal = requireNotNull(db.syncRecoveryJournalDao().get())
                                check(journal.reason == SyncEventApplyStatusReasons.SCOPE_MISMATCH)
                                check(journal.authorizationMode == SyncRecoveryAuthorizationModes.SAME_SCOPE)
                                check(first.syncEventsWatermarkBefore == first.syncEventsWatermarkAfter)
                                recoverRoom(context, db, reader, client, fixture, scope, prepare = false)
                                val after = requireNotNull(db.syncRecoveryBaselineDao().get())
                                check(after.generationId != before.generationId)
                                check(decodeRecoveryCheckpointJson(after.checkpointJson).scope.kind ==
                                    ShopSyncScopeKinds.AUTHORIZED_SHOP_PLUS_LEGACY)
                            }
                            val acknowledged = requireNotNull(db.productRemoteRefDao().getByRemoteId(remoteId))
                            check(acknowledged.localChangeRevision == acknowledged.lastSyncedLocalRevision)
                            check(db.productRemoteRefDao().isProductCloudConfirmationCandidate(acknowledged.productId))
                            val (currentRepository, currentTracker) = qualifiedRepository(db, reader, scope)
                            val replay = currentTracker.withBusinessDataScopeFlight(fixture.owner, fixture.shop) {
                                currentRepository.syncCatalogQuickWithEvents(
                                    catalog, prices, events, fixture.owner, progress, null, fixture.shop
                                ).getOrThrow()
                            }
                            check(!replay.manualFullSyncRequired && !replay.syncEventsGapDetected)
                            check(replay.pushedProducts == 0 && replay.pushedProductPrices == 0)
                            phase = "remote_readback"
                            val row = catalog.fetchCatalogByIds(emptySet(), emptySet(), setOf(remoteId), fixture.shop.shopId)
                                .getOrThrow().products.single()
                            check(row.productName == "Android cross-platform" && row.retailPrice == 8711.0)
                            check(row.stockQuantity == 4.125 && row.supplierId != null && row.categoryId != null)
                            instrumentation.sendStatus(2, Bundle().apply {
                                putString("task146AndroidProductId", remoteId)
                                putString("task146AndroidBarcode", row.barcode)
                            })
                        }
                    }
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("task146LocalSupabase", "PASS")
                        putBoolean("task146PeerVerified", fixture.peer != null)
                        putLong("task146ElapsedMs", SystemClock.elapsedRealtime() - fixture.startedAt)
                    })
                } finally {
                    client.close()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val code = when (error) {
                is ProbeFailure -> error.code
                is ShopSyncContractException -> error.code
                else -> error.javaClass.simpleName
            }.takeIf { it.matches(Regex("[A-Za-z0-9_]{1,100}")) } ?: "redacted"
            throw AssertionError("TASK146 local Supabase phase=$phase code=$code")
        }
    }

    private suspend fun verifyNativeConditionalConflict(
        catalog: SupabaseCatalogRemoteDataSource,
        fixture: Fixture,
        control: File
    ): JSONObject {
        val conflict = fixture.conditionalConflict ?: fail("conflict_fixture_missing")
        val id = conflict.productId
        val product = conflict.product
        val shopId = fixture.shop.shopId
        probe(product.barcode.startsWith("ECO1215-NATIVE-CONFLICT-") && product.barcode != fixture.seedBarcode,
            "conflict_target_invalid")

        fun instant(text: String) = OffsetDateTime.parse(text).toInstant()
        suspend fun fetch() = catalog.fetchCatalogByIds(emptySet(), emptySet(), setOf(id), shopId)
            .getOrThrow().products.singleOrNull() ?: fail("conflict_target_missing")

        fun publish(name: String, data: JSONObject) {
            val marker = File(control.path + "-$name.json")
            val pending = File(marker.path + ".pending")
            probe(!marker.exists() && pending.createNewFile(), "conflict_marker_exists")
            pending.writeText(data.toString())
            probe(pending.renameTo(marker), "conflict_marker_publication_failed")
        }

        suspend fun await(name: String): JSONObject = withTimeout(240_000L) {
            val marker = File(control.path + "-$name.json")
            while (!marker.isFile) delay(200)
            JSONObject(marker.readText()).also { probe(marker.delete(), "conflict_marker_cleanup_failed") }
        }

        fun revision(row: InventoryProductRow) = JSONObject().put("productId", row.id)
            .put("updatedAt", row.updatedAt).put("productName", row.productName)

        val before = fetch()
        val v0 = before.updatedAt ?: fail("conflict_initial_version_missing")
        probe(before.id == id && before.ownerUserId == fixture.owner && before.shopId == shopId &&
            before.deletedAt == null && before.barcode == product.barcode && before.productName == product.name &&
            before.retailPrice == product.price && before.stockQuantity == product.quantity &&
            instant(v0) == instant(conflict.updatedAt), "conflict_initial_row_mismatch")
        publish("android-ready", revision(before))

        val iosReady = await("ios-ready")
        probe(iosReady.getString("productId") == id && iosReady.getString("productName") == product.name &&
            instant(iosReady.getString("updatedAt")) == instant(v0), "conflict_ios_initial_version_mismatch")

        val winningName = "Android conditional winner"
        val committed = catalog.patchProductConditionally(
            id, fixture.owner, shopId,
            InventoryProductPatch(setOf("productname"), productName = winningName),
            expectedUpdatedAt = v0, expectedDeletedAt = before.deletedAt
        ).getOrThrow().singleOrNull() ?: fail("conflict_android_affected_rows_not_one")
        val v1 = committed.updatedAt ?: fail("conflict_committed_version_missing")
        probe(committed.productName == winningName && instant(v1) > instant(v0) &&
            committed.copy(productName = before.productName, updatedAt = v0) == before,
            "conflict_android_committed_row_mismatch")
        publish("android-committed", revision(committed))

        val rejected = await("ios-rejected")
        probe(rejected.getString("productId") == id && rejected.getInt("affectedRows") == 0 &&
            instant(rejected.getString("attemptedUpdatedAt")) == instant(v0) &&
            instant(rejected.getString("updatedAt")) == instant(v1) &&
            rejected.getString("productName") == winningName, "conflict_ios_rejection_mismatch")
        val after = fetch()
        probe(after == committed, "conflict_final_android_readback_mismatch")
        return revision(after).put("initialUpdatedAt", v0).put("androidAffectedRows", 1)
            .put("iosAffectedRows", rejected.getInt("affectedRows"))
    }

    private suspend fun verifyAdminTombstone(
        db: AppDatabase,
        repository: DefaultInventoryRepository,
        fixture: Fixture,
        store: String,
        control: File,
        drain: suspend () -> CatalogSyncSummary
    ): JSONObject {
        val target = fixture.adminTombstone ?: fail("admin_tombstone_fixture_missing")
        val product = target.product
        probe(product.barcode.startsWith("ECO1215-ADMIN-TOMBSTONE-") && product.barcode != fixture.seedBarcode,
            "admin_tombstone_target_invalid")
        val local = repository.findProductByBarcode(product.barcode) ?: fail("admin_tombstone_initial_product_missing")
        probe(local.productName == product.name && local.retailPrice == product.price && local.stockQuantity == product.quantity,
            "admin_tombstone_initial_product_mismatch")
        probe(db.productRemoteRefDao().getByRemoteId(target.productId)?.productId == local.id,
            "admin_tombstone_initial_ref_mismatch")
        val baseline = db.syncRecoveryBaselineDao().get() ?: fail("admin_tombstone_initial_receipt_missing")
        val generation = baseline.generationId
        val manifest = db.syncRecoveryManifestDao()
        val domain = ShopSyncRowDomain.PRODUCTS.wireValue
        val original = manifest.get(generation, domain, target.productId) ?: fail("admin_tombstone_initial_manifest_missing")
        probe(original.active && original.payloadDigest != null, "admin_tombstone_initial_manifest_inactive")
        val watermarks = db.syncEventWatermarkDao()
        val before = watermarks.get(fixture.owner, store)?.lastSyncEventId ?: fail("admin_tombstone_initial_cursor_missing")
        val anchor = repository.findProductByBarcode(fixture.seedBarcode)
        val ready = File(control.path + "-ready.json")
        val ack = File(control.path + "-archived.json")
        val pending = File(control.path + "-ready.pending")
        probe(!ready.exists() && !ack.exists() && pending.createNewFile(), "admin_tombstone_control_exists")
        val witness = JSONObject().put("productId", target.productId).put("barcode", product.barcode)
            .put("localProductId", local.id).put("generation", generation).put("before", before)
            .put("pid", android.os.Process.myPid())
        pending.writeText(witness.toString())
        probe(pending.renameTo(ready), "admin_tombstone_ready_publication_failed")
        val archived = withTimeout(300_000L) {
            while (!ack.isFile) delay(200L)
            JSONObject(ack.readText()).also { probe(ack.delete(), "admin_tombstone_control_cleanup_failed") }
        }
        val eventId = archived.getLong("eventId")
        probe(archived.getString("productId") == target.productId && eventId > before,
            "admin_tombstone_event_mismatch")
        probe(db.syncRecoveryBaselineDao().get() == baseline && watermarks.get(fixture.owner, store)?.lastSyncEventId == before &&
            db.productDao().getById(local.id) == local, "admin_tombstone_local_state_changed_before_drain")
        val ledger = db.syncEventApplyStatusDao()
        probe(ledger.get(fixture.owner, store, eventId) == null, "admin_tombstone_already_applied")

        val applied = drain()
        val after = watermarks.get(fixture.owner, store)?.lastSyncEventId ?: fail("admin_tombstone_cursor_missing")
        probe(!applied.manualFullSyncRequired && !applied.syncEventsGapDetected && !applied.fullCatalogFetch &&
            applied.syncEventsProcessed > 0 && applied.syncEventsWatermarkBefore == before &&
            applied.syncEventsWatermarkAfter == after && after >= eventId, "admin_tombstone_ordinary_drain_failed")
        val published = db.syncRecoveryBaselineDao().get() ?: fail("admin_tombstone_receipt_missing")
        val checkpoint = decodeRecoveryCheckpointJson(published.checkpointJson)
        probe(published.generationId == generation && checkpoint.scope == decodeRecoveryCheckpointJson(baseline.checkpointJson).scope &&
            checkpoint.syncEvents.maxId == after.toString() && db.syncRecoveryJournalDao().get() == null,
            "admin_tombstone_receipt_changed_generation_or_scope")
        db.withTransaction { validateShopSyncActiveReceipt(db, generation, checkpoint) }
        probe(db.productDao().getById(local.id) == null && db.productRemoteRefDao().getByRemoteId(target.productId) == null &&
            repository.findProductByBarcode(product.barcode) == null && repository.findProductByBarcode(fixture.seedBarcode) == anchor,
            "admin_tombstone_room_catalog_mismatch")
        val tombstone = manifest.get(generation, domain, target.productId) ?: fail("admin_tombstone_manifest_missing")
        val version = tombstone.versionLine.split('\u001f')
        fun instant(text: String) = OffsetDateTime.parse(text).toInstant()
        probe(!tombstone.active && tombstone.payloadDigest == null && tombstone.identityLine == original.identityLine &&
            version.size == 7 && version[0] == target.productId && version.drop(3).all { it == "-" } &&
            instant(version[1]) == instant(archived.getString("updatedAt")) &&
            instant(version[2]) == instant(archived.getString("deletedAt")), "admin_tombstone_manifest_mismatch")
        val status = ledger.get(fixture.owner, store, eventId) ?: fail("admin_tombstone_apply_status_missing")
        probe(status.status == SyncEventApplyStatusValues.APPLIED && status.shopId == fixture.shop.shopId &&
            status.domain == SyncEventDomains.CATALOG &&
            Json.decodeFromString<SyncEventEntityIds>(status.entityIdsJson).productIds == listOf(target.productId),
            "admin_tombstone_apply_status_mismatch")

        val replay = drain()
        probe(!replay.manualFullSyncRequired && !replay.syncEventsGapDetected && !replay.syncEventsOrdinaryPending &&
            replay.syncEventsProcessed == 0 && replay.syncEventsFetched == 0 && replay.targetedProductsFetched == 0 &&
            replay.syncEventsWatermarkBefore == after && replay.syncEventsWatermarkAfter == after &&
            manifest.get(generation, domain, target.productId) == tombstone && ledger.get(fixture.owner, store, eventId) == status,
            "admin_tombstone_replay_not_noop")
        return witness.put("eventId", eventId).put("after", after).put("tombstoneDeletedAt", version[2])
            .put("tombstoneUpdatedAt", version[1]).put("applyStatus", status.status).put("replayEvents", replay.syncEventsProcessed)
    }

    private suspend fun recoverRoom(
        context: T20IsolatedDatabaseContext,
        db: AppDatabase,
        reader: SupabaseShopSyncReadRemoteDataSource,
        client: SupabaseClient,
        fixture: Fixture,
        scope: Task126OwnerStoreScope,
        prepare: Boolean
    ) {
        val deviceProvider = DeviceInstallIdProvider(db.syncEventDeviceStateDao())
        val device = deviceProvider.getOrCreate()
        val registration = ShopDeviceRegistrationRemoteDataSource(client, deviceProvider)
        if (prepare) {
            val now = System.currentTimeMillis()
            db.syncRecoveryJournalDao().upsert(SyncRecoveryJournal(
                ownerHash = scope.ownerHash,
                storeScope = scope.storeId,
                shopId = fixture.shop.shopId,
                deviceId = device,
                authorizationMode = SyncRecoveryAuthorizationModes.MISMATCH_REPLACE_CONFIRMED,
                phase = SyncRecoveryJournalPhases.REQUIRED,
                reason = SYNC_RECOVERY_REASON_MISMATCH_REPLACE_CONFIRMED,
                blockingEventId = null,
                attemptCount = 0,
                createdAtMs = now,
                updatedAtMs = now,
                nextRetryAtMs = now
            ))
        }

        val recovery = ShopSyncRecoveryCoordinator(
            context, db, DefaultInventoryRepository(db, shopSyncReadRemoteDataSource = reader), reader,
            registerDeviceForRecovery = { registration.registerShopDeviceForShop(it, "task146-local") },
            scopeStillValid = { owner, shop ->
                owner == client.auth.currentUserOrNull()?.id && shop == fixture.shop.shopId
            },
            activationBoundary = { it() }
        ).recover(fixture.owner, fixture.shop, scope)
        when (recovery) {
            is ShopSyncRecoveryResult.Activated -> {
                db.withTransaction {
                    validateShopSyncActiveReceipt(db, recovery.generationId, recovery.checkpoint)
                }
                check(db.syncRecoveryJournalDao().get() == null)
            }
            is ShopSyncRecoveryResult.Rejected -> fail(recovery.code)
            is ShopSyncRecoveryResult.RetryRequired -> fail(recovery.code)
        }
    }

    private suspend fun withDatabase(
        context: T20IsolatedDatabaseContext,
        block: suspend (AppDatabase) -> Unit
    ) {
        val database = Room.databaseBuilder(context, AppDatabase::class.java, "task146-live.db")
            .addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray())
            .build()
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    private suspend fun qualifiedRepository(
        database: AppDatabase,
        reader: SupabaseShopSyncReadRemoteDataSource,
        scope: Task126OwnerStoreScope
    ): Pair<DefaultInventoryRepository, CatalogSyncStateTracker> {
        val state = DefaultInventoryRepository(database, shopSyncReadRemoteDataSource = reader)
            .resolveBusinessDataScope(scope)
        check(state.status == Task126BusinessDataScopeStatus.READY)
        val tracker = CatalogSyncStateTracker(state)
        return DefaultInventoryRepository(database, tracker, reader) to tracker
    }

    private class Fixture(data: JSONObject) {
        val startedAt: Long = SystemClock.elapsedRealtime()
        val url: String = data.getString("url")
        val anonKey: String = data.getString("anonKey")
        val email: String = data.getString("email")
        val password: String = data.getString("password")
        val owner: String = UUID.fromString(data.getString("owner")).toString()
        val shop = SelectedShop(
            UUID.fromString(data.getString("shop")).toString(), null, "Owned TASK-146 test",
            "shop_owner", "active", true
        )
        val foreignShop: String = UUID.fromString(data.getString("foreignShop")).toString()
        val seedBarcode: String = data.getString("seedBarcode")
        val seedPrice: Double = data.getDouble("seedPrice")
        val seedQuantity: Double = data.getDouble("seedQuantity")
        val peer = data.optJSONObject("peer")?.let(::PeerProduct)
        val adminTombstone = data.optJSONObject("adminTombstone")?.let(::AdminTombstoneProduct)
        val conditionalConflict = data.optJSONObject("conditionalConflict")?.let(::ConditionalConflictProduct)

        init {
            val origin = Uri.parse(url)
            check(origin.scheme == "http" && origin.host in setOf("127.0.0.1", "10.0.2.2"))
            check(origin.port in 1024..65535 && origin.userInfo == null && origin.path.isNullOrEmpty())
            check(origin.query == null && origin.fragment == null && foreignShop != shop.shopId)
            val jwt = anonKey.split('.')
            check(anonKey.startsWith("sb_publishable_") ||
                (jwt.size == 3 && JSONObject(
                    Base64.decode(jwt[1], Base64.URL_SAFE or Base64.NO_WRAP).decodeToString()
                ).optString("role") == "anon"))
        }
    }

    private class PeerProduct(data: JSONObject) {
        val barcode: String = data.getString("barcode")
        val name: String = data.getString("name")
        val price: Double = data.getDouble("price")
        val quantity: Double = data.getDouble("quantity")
    }

    private class AdminTombstoneProduct(data: JSONObject) {
        val productId = UUID.fromString(data.getString("productId")).toString()
        val product = PeerProduct(data)
    }

    private class ConditionalConflictProduct(data: JSONObject) {
        val productId = UUID.fromString(data.getString("productId")).toString()
        val product = PeerProduct(data)
        val updatedAt: String = data.getString("updatedAt")
    }

    private fun probe(condition: Boolean, code: String) {
        if (!condition) fail(code)
    }

    private fun fail(code: String): Nothing = throw ProbeFailure(code)
    private class ProbeFailure(val code: String) : IllegalStateException()
}
