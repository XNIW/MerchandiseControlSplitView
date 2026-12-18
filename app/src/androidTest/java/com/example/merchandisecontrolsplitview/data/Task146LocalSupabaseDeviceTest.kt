package com.example.merchandisecontrolsplitview.data

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.merchandisecontrolsplitview.MerchandiseControlApplication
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
import io.github.jan.supabase.realtime.Realtime
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.json.JSONArray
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
        val expectNetworkReconnect = args.getString("task146NetworkReconnect") == "true"
        val saveWhileOffline = args.getString("task146NetworkReconnectWrite") == "true"
        val recoverContext = args.getString("task146ReconnectContextRecovery") == "true"
        val readOnly = args.getString("task146ReadOnly") == "true"
        val specialized = listOf(expectAdminTombstone, expectConditionalConflict, expectNetworkReconnect).count { it }
        check(specialized < 2)
        check(!saveWhileOffline || (expectNetworkReconnect && !readOnly))
        check(!recoverContext || saveWhileOffline)
        check(specialized == 0 || readOnly || saveWhileOffline)
        val secretInput = File(target.filesDir, "task146-supabase-$runId.json")
        val runRoot = File(target.cacheDir, "task146-supabase-${UUID.randomUUID()}")
        val context = T20IsolatedDatabaseContext(target, runRoot)
        var phase = "fixture"
        val timeoutMillis = when {
            expectConditionalConflict || expectNetworkReconnect -> 540_000L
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
                        autoSaveToStorage = expectNetworkReconnect
                        autoSetupPlatform = false
                        sessionManager = MemorySessionManager()
                        codeVerifierCache = MemoryCodeVerifierCache()
                    }
                    install(Postgrest)
                    if (recoverContext) install(Realtime)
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
                    if (expectNetworkReconnect) {
                        phase = "network_reconnect"
                        val observed = withDatabase(context) { db ->
                            val scope = task126ActiveOwnerStoreScope(fixture.owner, fixture.shop)
                            recoverRoom(context, db, reader, client, fixture, scope, prepare = true)
                            verifyValidatedNetworkReconnect(
                                instrumentation, context, fixture, client, catalog, db, scope,
                                File(target.filesDir, "task146-reconnect-$runId"), saveWhileOffline, recoverContext
                            )
                        }
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("task146NetworkReconnectRoom", "PASS")
                            putString("task146NetworkReconnectResult", observed.toString())
                            if (saveWhileOffline) putString("task146NetworkReconnectWrite", "PASS")
                            if (recoverContext) putString("task146ReconnectContextRecovery", "PASS")
                        })
                        return@withTimeout
                    }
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

    private suspend fun verifyValidatedNetworkReconnect(
        instrumentation: Instrumentation,
        context: T20IsolatedDatabaseContext,
        fixture: Fixture,
        client: SupabaseClient,
        catalog: SupabaseCatalogRemoteDataSource,
        database: AppDatabase,
        scope: Task126OwnerStoreScope,
        control: File,
        saveWhileOffline: Boolean,
        recoverContext: Boolean
    ): JSONObject {
        val target = fixture.networkReconnect ?: fail("reconnect_fixture_missing")
        val id = target.productId
        val expected = target.product
        val shopId = fixture.shop.shopId
        probe(expected.barcode.startsWith("ECO-RECONNECT-ANDROID-") && expected.barcode != fixture.seedBarcode,
            "reconnect_target_invalid")
        val origin = Uri.parse(fixture.url)
        val editedName = "Android offline reconnect edit"
        if (saveWhileOffline) {
            probe(expected.barcode.startsWith("ECO-RECONNECT-ANDROID-WRITE-") &&
                origin.host == "10.0.2.2" && origin.port == 65421 && expected.name != editedName,
                "reconnect_write_fixture_invalid")
        }

        fun instant(text: String) = OffsetDateTime.parse(text).toInstant()
        suspend fun fetch() = catalog.fetchCatalogByIds(emptySet(), emptySet(), setOf(id), shopId)
            .getOrThrow().products.singleOrNull() ?: fail("reconnect_target_missing")
        fun publish(name: String, data: JSONObject) {
            val marker = File(control.path + "-$name.json")
            val pending = File(marker.path + ".pending")
            probe(!marker.exists() && pending.createNewFile(), "reconnect_marker_exists")
            pending.writeText(data.toString())
            probe(pending.renameTo(marker), "reconnect_marker_publication_failed")
        }
        suspend fun await(name: String): JSONObject = withTimeout(240_000L) {
            val marker = File(control.path + "-$name.json")
            while (!marker.isFile) delay(150)
            JSONObject(marker.readText()).also { probe(marker.delete(), "reconnect_marker_cleanup_failed") }
        }

        val before = fetch()
        val v0 = before.updatedAt ?: fail("reconnect_v0_missing")
        probe(before.ownerUserId == fixture.owner && before.shopId == shopId && before.deletedAt == null &&
            before.barcode == expected.barcode && before.productName == expected.name &&
            before.retailPrice == expected.price && before.stockQuantity == expected.quantity &&
            instant(v0) == instant(target.updatedAt), "reconnect_initial_remote_mismatch")

        val ref = database.productRemoteRefDao().getByRemoteId(id) ?: fail("reconnect_initial_ref_missing")
        val local = database.productDao().getById(ref.productId) ?: fail("reconnect_initial_room_missing")
        probe(local.productName == expected.name && local.retailPrice == expected.price &&
            local.stockQuantity == expected.quantity, "reconnect_initial_room_mismatch")
        val cursor = database.syncEventWatermarkDao()
        val ledger = database.syncEventApplyStatusDao()
        val baseline = database.syncRecoveryBaselineDao().get() ?: fail("reconnect_baseline_missing")

        val ownedApp = object : MerchandiseControlApplication() {
            fun attach() = attachBaseContext(context)
        }.apply { attach() }
        val appClass = MerchandiseControlApplication::class.java
        fun install(name: String, value: Any) {
            appClass.getDeclaredField(name).apply { isAccessible = true }.set(ownedApp, lazyOf(value))
        }
        fun invoke(name: String) {
            appClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(ownedApp)
        }
        val appScope = appClass.getDeclaredField("appScope").apply { isAccessible = true }.get(ownedApp) as CoroutineScope
        var authManager: SupabaseAuthManager? = null
        var catalogCoordinator: CatalogAutoSyncCoordinator? = null
        var historyCoordinator: HistorySessionPushCoordinator? = null
        var registrationStarted = false
        var contextObserverStarted = false
        try {
            install("database\$delegate", database)
            install("supabaseClient\$delegate", client)
            val auth = ownedApp.authManager.also { authManager = it }
            val tracker = ownedApp.catalogSyncStateTracker
            val repository = ownedApp.repository
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            fun validatedNetwork(): Boolean {
                val network = connectivity.activeNetwork ?: return false
                val capability = connectivity.getNetworkCapabilities(network) ?: return false
                return capability.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capability.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }

            suspend fun awaitNetwork(expectedOnline: Boolean) = withTimeout(75_000L) {
                while (tracker.networkAvailable.value != expectedOnline || validatedNetwork() != expectedOnline) delay(100)
            }
            auth.restoreSession()
            withTimeout(25_000L) {
                while ((auth.state.value as? AuthState.SignedIn)?.userId != fixture.owner) delay(100)
            }
            ownedApp.shopContextRepository.refresh(fixture.owner)
            val shopContext = ownedApp.shopContextRepository.state.value
            if (recoverContext) {
                val identity = auth.localIdentity.value
                probe(identity != null && identity.userId == fixture.owner && auth.isCurrentLocalIdentity(identity),
                    "reconnect_context_identity_not_qualified")
                val device = ownedApp.deviceInstallIdProvider.getOrCreate()
                probe(device == database.syncEventDeviceStateDao().get()?.deviceId, "reconnect_context_device_mismatch")
            }
            probe(shopContext.ownerUserId == fixture.owner && shopContext.activeShopId == shopId &&
                shopContext.syncAllowed, "reconnect_shop_not_ready")
            val bound = repository.resolveBusinessDataScope(scope)
            tracker.updateBusinessDataScopeState(bound)
            probe(tracker.allowsBusinessDataScope(fixture.owner, shopContext.selectedShop), "reconnect_scope_not_ready")
            // Own both authorities before a concurrent system callback can start them.
            // Their initial auth signals are settled before we publish the offline barrier.
            historyCoordinator = ownedApp.historySessionPushCoordinator
            catalogCoordinator = ownedApp.catalogAutoSyncCoordinator
            registrationStarted = true
            instrumentation.runOnMainSync { invoke("registerNetworkAutoSyncTrigger") }
            awaitNetwork(true)

            // Establish the real device heartbeat while online, before the phase
            // where the network callback will carry the only new catalog event.
            val prime = appClass.getDeclaredMethod(
                "registerShopDeviceBestEffort", AuthState::class.java, String::class.java
            ).apply { isAccessible = true }
            instrumentation.runOnMainSync { prime.invoke(ownedApp, auth.state.value, "reconnect_probe_setup") }
            delay(2_000L)
            withTimeout(12_000L) { while (tracker.isSyncing.value) delay(100L) }
            val initialCursor = cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId
                ?: fail("reconnect_initial_cursor_missing")
            val ready = JSONObject().put("pid", android.os.Process.myPid()).put("productId", id)
                .put("updatedAt", v0).put("before", initialCursor).put("localProductId", ref.productId)
            if (recoverContext) ready.put("contextRecovery", true)
            publish("prepared", ready)
            awaitNetwork(false)
            val offlineContextEpoch = if (recoverContext) {
                val contextOwner = ownedApp.shopContextRepository
                withContext(Dispatchers.IO) { contextOwner.refresh(fixture.owner) }
                val offlineContext = contextOwner.state.value
                probe(offlineContext.ownerUserId == fixture.owner && offlineContext.activeShopId == shopId &&
                    offlineContext.localAccessAllowed && !offlineContext.isLoading && !offlineContext.syncAllowed &&
                    offlineContext.selectedShop?.canWrite == true, "reconnect_context_offline_authority_mismatch")
                // The ordinary application observer must publish the qualified local-only
                // scope and later react to the real context retry triggered by the OS callback.
                contextObserverStarted = true
                instrumentation.runOnMainSync { invoke("observeShopContextForRemoteComponents") }
                withTimeout(25_000L) {
                    while (true) {
                        val state = tracker.businessDataScopeState.value
                        val localProof = state.localAccessScope
                        if (state.allowsLocalOperations && state.localWritesAllowed && !state.allowsCloudSync &&
                            localProof != null && Task126OwnerStoreGate.validate(localProof, scope) ==
                            Task126OwnerStoreGateDecision.Allowed) break
                        delay(100)
                    }
                }
                contextOwner.diagnosticShopEpoch()
            } else null
            if (saveWhileOffline) {
                val ackDomain = LOCAL_ACK_BODY_PREFIX + ShopSyncRowDomain.PRODUCTS.wireValue
                val manifest = database.syncRecoveryManifestDao()
                val productRefs = database.productRemoteRefDao()
                val databaseName = database.openHelper.databaseName ?: fail("reconnect_write_database_name_missing")
                probe(context.getDatabasePath(databaseName).isFile, "reconnect_write_database_not_file_backed")
                val revision = ref.localChangeRevision + 1
                val proposed = local.copy(productName = editedName)
                suspend fun requireOfflineTransport() {
                    probe(tracker.networkAvailable.value == false && !validatedNetwork(), "reconnect_write_unexpected_network")
                    val dialed = withContext(Dispatchers.IO) {
                        try {
                            Socket().use { socket ->
                                socket.connect(InetSocketAddress("10.0.2.2", origin.port), 1_500)
                            }
                            true
                        } catch (_: IOException) {
                            false
                        }
                    }
                    probe(!dialed, "reconnect_write_transport_still_reachable")
                }
                suspend fun productIntent(): CatalogIntentProvenance =
                    loadBusinessResolutionSnapshot(database, fixture.owner, scope.storeId)?.intents?.singleOrNull {
                        it.remoteId == id && it.intent?.revision == revision
                    }?.intent ?: fail("reconnect_write_intent_missing")

                requireOfflineTransport()
                probe(ref.localChangeRevision == ref.lastSyncedLocalRevision &&
                    ref.remoteUpdatedAt?.let(::instant) == instant(v0) && !repository.hasCatalogCloudPendingWorkInclusive(), "reconnect_write_baseline_dirty")
                val priorAck = manifest.get(baseline.generationId, ackDomain, id)
                val saveStartedAt = System.currentTimeMillis()
                repository.updateProductFromEditor(local, proposed)
                val dirty = productRefs.getByRemoteId(id) ?: fail("reconnect_write_pending_ref_missing")
                val pending = productIntent()
                probe(database.productDao().getById(ref.productId) == proposed &&
                    dirty.productId == ref.productId && dirty.localChangeRevision == revision &&
                    dirty.lastSyncedLocalRevision == ref.lastSyncedLocalRevision &&
                    dirty.remoteUpdatedAt == ref.remoteUpdatedAt &&
                    pending.parentRevision == ref.localChangeRevision &&
                    pending.intendedFields == listOf("productname") && pending.desired.productName == editedName &&
                    pending.dispatchOperationKeys.isEmpty() && repository.hasCatalogCloudPendingWorkInclusive(),
                    "reconnect_write_dirty_revision_mismatch")
                val saved = JSONObject(ready.toString()).put("pendingRevision", revision)
                    .put("previousAckRevision", dirty.lastSyncedLocalRevision).put("productName", editedName)
                if (recoverContext) {
                    probe(!ownedApp.shopContextRepository.state.value.syncAllowed &&
                        tracker.businessDataScopeState.value.allowsLocalOperations &&
                        tracker.businessDataScopeState.value.localWritesAllowed &&
                        !tracker.businessDataScopeState.value.allowsCloudSync, "reconnect_context_save_not_local_only")
                    saved.put("localOnlyScopeAtSave", true).put("offlineContextEpoch", requireNotNull(offlineContextEpoch))
                        .put("saveStartedAtMs", saveStartedAt)
                }
                publish("offline-saved", saved)

                val outside = await("offline-verified")
                requireOfflineTransport()
                probe(outside.getString("productId") == id && instant(outside.getString("updatedAt")) == instant(v0) &&
                    outside.getString("productName") == expected.name && outside.getInt("newEvents") == 0 &&
                    outside.getLong("scopeWatermark") == initialCursor &&
                    cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId == initialCursor &&
                    database.productDao().getById(ref.productId) == proposed &&
                    productRefs.getByRemoteId(id) == dirty && productIntent() == pending &&
                    manifest.get(baseline.generationId, ackDomain, id) == priorAck,
                    "reconnect_write_changed_remotely_while_offline")
                publish("restore", JSONObject().put("productId", id).put("pendingRevision", revision))
                awaitNetwork(true)
                if (recoverContext) {
                    // No manual retry or reopen after reconnect. The real callback
                    // must recover the context before admitting remote catalog work.
                    withTimeout(75_000L) {
                        while (ownedApp.shopContextRepository.state.value.let { current ->
                                current.ownerUserId != fixture.owner || current.activeShopId != shopId ||
                                    current.isLoading || !current.syncAllowed || !current.localAccessAllowed ||
                                    !tracker.allowsBusinessDataScope(fixture.owner, current.selectedShop)
                            }) delay(100)
                    }
                    probe(ownedApp.shopContextRepository.diagnosticShopEpoch() > requireNotNull(offlineContextEpoch),
                        "reconnect_context_retry_epoch_not_advanced")
                }

                withTimeout(75_000L) {
                    while (productRefs.getByRemoteId(id)?.lastSyncedLocalRevision != revision ||
                        (cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId ?: 0L) <= initialCursor ||
                        tracker.isSyncing.value) {
                        delay(150)
                    }
                }
                val clean = productRefs.getByRemoteId(id) ?: fail("reconnect_write_ack_ref_missing")
                val dispatches = productIntent().dispatchOperationKeys
                val operationKey = dispatches.singleOrNull() ?: fail("reconnect_write_expected_one_operation")
                val finalCursor = cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId
                    ?: fail("reconnect_write_cursor_missing")
                val finalBaseline = database.syncRecoveryBaselineDao().get() ?: fail("reconnect_write_baseline_missing")
                probe(finalBaseline.generationId == baseline.generationId &&
                    clean.productId == ref.productId && clean.localChangeRevision == revision &&
                    clean.lastSyncedLocalRevision == revision && database.productDao().getById(ref.productId) == proposed &&
                    database.syncEventOutboxDao().getByOperationKey(fixture.owner, operationKey) == null &&
                    !repository.hasCatalogCloudPendingWorkInclusive() && database.syncEventOutboxDao()
                        .listPendingPageForScope(fixture.owner, scope.storeId, -1, 0, 1).isEmpty(),
                    "reconnect_write_ack_or_pending_mismatch")

                val upstream = fetch()
                val v1 = upstream.updatedAt ?: fail("reconnect_write_v1_missing")
                probe(upstream.productName == editedName && instant(v1) > instant(v0) &&
                    upstream.copy(productName = before.productName, updatedAt = v0) == before &&
                    clean.remoteUpdatedAt?.let(::instant) == instant(v1) &&
                    clean.lastRemotePayloadFingerprint == fingerprintProductInbound(upstream.copy(updatedAt = clean.remoteUpdatedAt)),
                    "reconnect_write_remote_body_mismatch")

                // The ordinary fenced drain replaces the sparse write ACK with the canonical body.
                val canonicalTime = DateTimeFormatterBuilder().appendInstant(6).toFormatter()
                fun canonicalSpelling(value: String?): String? = value?.let {
                    val formatted = canonicalTime.format(instant(it))
                    probe(instant(formatted) == instant(it), "reconnect_write_timestamp_precision_lost")
                    formatted
                }
                val productDomain = ShopSyncRowDomain.PRODUCTS
                val canonicalRow = upstream.copy(updatedAt = canonicalSpelling(v1),
                    primaryImageUpdatedAt = canonicalSpelling(upstream.primaryImageUpdatedAt))
                val canonicalBody = ShopSyncRows.Products(listOf(canonicalRow))
                    .toManifestRows(baseline.generationId, productDomain).single()
                probe(canonicalBody.active && canonicalBody.payloadDigest != null &&
                    manifest.get(baseline.generationId, productDomain.wireValue, id) == canonicalBody &&
                    manifest.get(baseline.generationId, ackDomain, id) == null, "reconnect_write_canonical_body_mismatch")
                val eventWindow = (ledger.listByStatus(fixture.owner, scope.storeId, SyncEventApplyStatusValues.APPLIED) +
                    ledger.listByStatus(fixture.owner, scope.storeId, SyncEventApplyStatusValues.SKIPPED))
                    .filter { it.eventId > initialCursor }.sortedBy { it.eventId }
                probe(eventWindow.size in 1..2 && eventWindow.last().eventId == finalCursor && eventWindow.all {
                    it.shopId == shopId && it.domain == SyncEventDomains.CATALOG &&
                        Json.decodeFromString<SyncEventEntityIds>(it.entityIdsJson).productIds == listOf(id) &&
                        ((it.status == SyncEventApplyStatusValues.APPLIED && it.reason == SyncEventApplyStatusReasons.APPLIED) ||
                            (it.status == SyncEventApplyStatusValues.SKIPPED && it.reason == SyncEventApplyStatusReasons.SELF_ORIGIN))
                }, "reconnect_write_event_ledger_mismatch")
                val eventReceipts = JSONArray(eventWindow.map {
                    JSONObject().put("id", it.eventId).put("status", it.status).put("reason", it.reason)
                        .put("clientEventId", it.clientEventId ?: JSONObject.NULL)
                })
                return ready.put("after", finalCursor).put("productName", editedName).put("finalUpdatedAt", v1)
                    .put("ackRevision", clean.lastSyncedLocalRevision).put("operationKey", operationKey)
                    .put("sameGeneration", true).put("pendingAfter", false).put("fileBackedRoom", true)
                    .put("canonicalBodyDigest", canonicalBody.payloadDigest).put("sparseAckRetired", true)
                    .put("eventReceipts", eventReceipts).also { result ->
                        if (recoverContext) result.put("localOnlyScopeAtSave", true)
                            .put("offlineContextEpoch", requireNotNull(offlineContextEpoch))
                            .put("contextReadyAfterReconnect", true)
                            .put("recoveredContextEpoch", ownedApp.shopContextRepository.diagnosticShopEpoch())
                    }
            }
            publish("offline", ready)
            val committed = await("remote")
            val eventId = committed.getLong("eventId")
            val winningName = committed.getString("productName")
            val v1 = committed.getString("updatedAt")
            probe(committed.getString("productId") == id && instant(v1) > instant(v0) &&
                winningName != expected.name && eventId > initialCursor, "reconnect_remote_marker_mismatch")
            probe(tracker.networkAvailable.value == false && !validatedNetwork() &&
                database.productDao().getById(ref.productId) == local && ledger.get(fixture.owner, scope.storeId, eventId) == null &&
                cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId == initialCursor, "reconnect_room_changed_offline")
            publish("restore", JSONObject().put("productId", id).put("eventId", eventId))
            awaitNetwork(true)
            val applied = withTimeout(75_000L) {
                while (ledger.get(fixture.owner, scope.storeId, eventId)?.status != SyncEventApplyStatusValues.APPLIED) {
                    delay(150)
                }
                checkNotNull(ledger.get(fixture.owner, scope.storeId, eventId))
            }

            val remote = fetch()
            val finalRoom = database.productDao().getById(ref.productId) ?: fail("reconnect_final_room_missing")
            val finalRef = database.productRemoteRefDao().getByRemoteId(id) ?: fail("reconnect_final_ref_missing")
            val finalCursor = cursor.get(fixture.owner, scope.storeId)?.lastSyncEventId
                ?: fail("reconnect_final_cursor_missing")
            val finalBaseline = database.syncRecoveryBaselineDao().get() ?: fail("reconnect_final_baseline_missing")
            probe(finalBaseline.generationId == baseline.generationId && finalCursor >= eventId &&
                applied.shopId == shopId && applied.domain == SyncEventDomains.CATALOG &&
                Json.decodeFromString<SyncEventEntityIds>(applied.entityIdsJson).productIds == listOf(id),
                "reconnect_event_identity_mismatch")
            probe(remote.productName == winningName && instant(checkNotNull(remote.updatedAt)) == instant(v1) &&
                remote.copy(productName = before.productName, updatedAt = v0) == before &&
                finalRoom.productName == winningName && finalRoom.copy(productName = local.productName) == local &&
                finalRef.productId == ref.productId && instant(checkNotNull(finalRef.remoteUpdatedAt)) == instant(v1),
                "reconnect_readback_mismatch")
            return ready.put("after", finalCursor).put("eventId", eventId)
                .put("finalUpdatedAt", v1).put("productName", winningName)
        } finally {
            try {
                if (registrationStarted) {
                    instrumentation.runOnMainSync { invoke("unregisterNetworkAutoSyncTrigger") }
                }
            } finally {
                if (contextObserverStarted) {
                    appScope.cancel()
                    ownedApp.realtimeSessionSubscriber.shutdown()
                    ownedApp.realtimeRefreshCoordinator.shutdown()
                }
                catalogCoordinator?.shutdown()
                historyCoordinator?.shutdown()
                authManager?.shutdown()
                appScope.cancel()
            }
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

    private suspend fun <T> withDatabase(
        context: T20IsolatedDatabaseContext,
        block: suspend (AppDatabase) -> T
    ): T {
        val database = Room.databaseBuilder(context, AppDatabase::class.java, "task146-live.db")
            .addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray())
            .build()
        try {
            return block(database)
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
        val networkReconnect = data.optJSONObject("networkReconnect")?.let(::ConditionalConflictProduct)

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
