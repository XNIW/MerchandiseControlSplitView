package com.example.merchandisecontrolsplitview.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalCoroutinesApi::class)
class CatalogAutoSyncCoordinatorTest {

    @Test
    fun localReceiptDeferIsIdleAndCoalescesOneRetryWithoutRemoteAdvanceSuccessor() = runTest {
        val shop = selectedShop(SHOP_ID)
        val tracker = CatalogSyncStateTracker(Task126BusinessDataScopeState.ready(
            task126ActiveOwnerStoreScope(USER_ID, shop))).apply { updateNetworkAvailability(true) }
        val priority = OrdinaryNoWorkReceiptPriority()
        val lease = tracker.captureBusinessDataScopeSignal(USER_ID, SHOP_ID).lease
        val attempt = priority.register(lease, tracker, kotlinx.coroutines.Job())
        val writer = priority.reserveWriter(lease.copy(localOnly = true))
        val deferred = runCatching { attempt.checkRequested() }.exceptionOrNull() as OrdinaryNoWorkReceiptDeferred
        priority.releaseWriter(writer)
        priority.retire(attempt)
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false; failDrain = deferred
        }
        val logs = mutableListOf<String>()
        val confirmed = emptySummary(pulledProducts = 7)
        tracker.publishSummary(USER_ID, CatalogSyncFlightOwner.SYNC_EVENTS, confirmed)
        val coordinator = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote043(), FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "synthetic@example.test")),
            selectedShopProvider = { shop }, syncStateTracker = tracker, scope = backgroundScope,
            debounceMs = Long.MAX_VALUE, logger = { logs += it })
        try {
            coordinator.runSyncEventDrainCycle("foreground_interval")
            assertEquals(CatalogSyncStatus.IDLE, tracker.state.value.status)
            assertEquals(confirmed, tracker.lastOutcome.value?.summary)
            assertEquals(1, repository.drainCalls)
            assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
            tracker.finish(CatalogSyncFlightOwner.MANUAL)
            advanceTimeBy(1_001); runCurrent()
            assertEquals(2, repository.drainCalls)
            advanceTimeBy(10_000); runCurrent()
            assertEquals("deferred retry must not recursively rearm", 2, repository.drainCalls)
            assertTrue(logs.none { it.contains("reason=remote_advanced") || it.contains("outcome=fail") })
            repository.failDrain = null
            coordinator.runSyncEventDrainCycle("foreground_interval")
            assertEquals(CatalogSyncStatus.COMPLETED, tracker.state.value.status)
        } finally { coordinator.shutdown() }
    }

    @Test
    fun localPushReceiptDeferRechecksDurablePendingEvenWhenSaveEmitsNoNotification() = runTest {
        val shop = selectedShop(SHOP_ID)
        val tracker = CatalogSyncStateTracker(Task126BusinessDataScopeState.ready(
            task126ActiveOwnerStoreScope(USER_ID, shop))).apply { updateNetworkAvailability(true) }
        val priority = OrdinaryNoWorkReceiptPriority()
        val lease = tracker.captureBusinessDataScopeSignal(USER_ID, SHOP_ID).lease
        val attempt = priority.register(lease, tracker, kotlinx.coroutines.Job())
        val writer = priority.reserveWriter(lease.copy(localOnly = true))
        val deferred = runCatching { attempt.checkRequested() }.exceptionOrNull() as OrdinaryNoWorkReceiptDeferred
        priority.releaseWriter(writer); priority.retire(attempt)
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false; failQuickOnce = deferred
        }
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote043(), FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "synthetic@example.test")),
            selectedShopProvider = { shop }, syncStateTracker = tracker, scope = backgroundScope,
            debounceMs = Long.MAX_VALUE, logger = { logs += it })
        try {
            coordinator.runPushCycle("local_commit")
            assertEquals(CatalogSyncStatus.IDLE, tracker.state.value.status)
            assertNull(tracker.lastOutcome.value)
            assertEquals(1, repository.quickWithEventsCalls)
            // Earlier outbound work is durable; the competing Save failed/no-oped, so no new notify follows.
            repository.hasPendingWork = false
            advanceTimeBy(251); runCurrent()
            assertEquals(1, repository.quickWithEventsCalls)
            assertTrue(logs.any { it.contains("reason=no_pending_catalog_work") && it.contains("local_commit_receipt_deferred") })
            advanceTimeBy(750); runCurrent()
            assertEquals(1, repository.drainCalls)
            assertEquals(CatalogSyncStatus.COMPLETED, tracker.state.value.status)
            advanceTimeBy(10_000); runCurrent()
            assertEquals(1, repository.drainCalls)
            assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
            tracker.finish(CatalogSyncFlightOwner.MANUAL)
        } finally { coordinator.shutdown() }
    }

    @Test
    fun externalCancellationAndRevokedReceiptAreNeverRelabelledAsLocalWriterDefer() = runTest {
        for (revoke in listOf(false, true)) {
            val shop = selectedShop(SHOP_ID)
            val tracker = CatalogSyncStateTracker(Task126BusinessDataScopeState.ready(
                task126ActiveOwnerStoreScope(USER_ID, shop))).apply { updateNetworkAvailability(true) }
            val priority = OrdinaryNoWorkReceiptPriority()
            val lease = tracker.captureBusinessDataScopeSignal(USER_ID, SHOP_ID).lease
            val attempt = priority.register(lease, tracker, kotlinx.coroutines.Job())
            val writer = priority.reserveWriter(lease.copy(localOnly = true))
            val deferred = runCatching { attempt.checkRequested() }.exceptionOrNull() as OrdinaryNoWorkReceiptDeferred
            priority.releaseWriter(writer); priority.retire(attempt)
            if (revoke) tracker.withBusinessDataScopeTransition { }
            val repository = FakeCatalogAutoSyncRepository043().apply {
                shouldBootstrap = false
                failDrain = if (revoke) deferred else CancellationException("external_test_cancellation")
            }
            val logs = mutableListOf<String>()
            val coordinator = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote043(), FakePriceRemote043(),
                syncEventRemote = FakeSyncEventRemote043(),
                authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "synthetic@example.test")),
                selectedShopProvider = { shop }, syncStateTracker = tracker, scope = backgroundScope,
                debounceMs = Long.MAX_VALUE, logger = { logs += it })
            try {
                val error = runCatching { coordinator.runSyncEventDrainCycle("foreground_interval") }.exceptionOrNull()
                if (revoke) {
                    assertNull(error)
                    assertTrue(logs.any { it.contains("business_scope_changed_during_receipt") })
                } else assertTrue(error is CancellationException)
                assertTrue(logs.none { it.contains("outcome=deferred") })
                assertNull(tracker.lastOutcome.value)
                assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
                tracker.finish(CatalogSyncFlightOwner.MANUAL)
                advanceTimeBy(2_000); runCurrent()
                assertEquals(1, repository.drainCalls)
            } finally { coordinator.shutdown() }
        }
    }

    @Test
    fun ordinaryAdvancedWindowGetsOnlyOneFreshSuccessorAfterEitherFlight() = runTest {
        for (push in listOf(false, true)) {
            val pending = emptySummary().copy(syncEventsOrdinaryPending = true)
            val repository = FakeCatalogAutoSyncRepository043().apply {
                shouldBootstrap = false; nextQuickSummary = pending; nextDrainSummary = pending
            }
            val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
            val confirmed = emptySummary(pulledProducts = 7)
            tracker.publishSummary(USER_ID, CatalogSyncFlightOwner.SYNC_EVENTS, confirmed)
            val coordinator = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote043(), FakePriceRemote043(),
                syncEventRemote = FakeSyncEventRemote043(),
                authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "synthetic@example.test")),
                selectedShopProvider = { selectedShop(SHOP_ID) }, syncStateTracker = tracker,
                scope = backgroundScope, debounceMs = Long.MAX_VALUE)
            try {
                if (push) coordinator.runPushCycle("local_commit") else coordinator.runSyncEventDrainCycle("test")
                assertEquals(if (push) 1 else 0, repository.quickWithEventsCalls)
                assertEquals(if (push) 1 else 2, repository.drainCalls)
                assertEquals(confirmed, tracker.lastOutcome.value?.summary)
                assertEquals(CatalogSyncStage.IDLE, tracker.state.value.stage)
                advanceTimeBy(1_000); runCurrent()
                assertEquals("pending successor must yield rather than rearm retries", if (push) 1 else 2, repository.drainCalls)
                assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
                tracker.finish(CatalogSyncFlightOwner.MANUAL)
            } finally { coordinator.shutdown() }
        }
    }

    @Test
    fun ordinaryAdvancedSuccessorRechecksNetworkBackgroundAndOwner() = runTest {
        for (gate in listOf("network", "background", "logout", "account")) {
            val repository = FakeCatalogAutoSyncRepository043().apply {
                shouldBootstrap = false; nextDrainSummary = emptySummary().copy(syncEventsOrdinaryPending = true)
            }
            val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
            val auth = MutableStateFlow<AuthState>(AuthState.SignedIn(USER_ID, "synthetic@example.test"))
            val coordinator = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote043(), FakePriceRemote043(),
                syncEventRemote = FakeSyncEventRemote043(), authFlow = auth,
                selectedShopProvider = { selectedShop(SHOP_ID) }, syncStateTracker = tracker,
                scope = backgroundScope, debounceMs = Long.MAX_VALUE)
            repository.afterDrain = {
                when (gate) {
                    "network" -> tracker.updateNetworkAvailability(false)
                    "background" -> coordinator.onAppBackground()
                    "logout" -> auth.value = AuthState.SignedOut
                    "account" -> auth.value = AuthState.SignedIn("another-account", "other@example.test")
                }
            }
            try {
                coordinator.runSyncEventDrainCycle("test")
                assertEquals(gate, 1, repository.drainCalls)
                assertEquals(null, tracker.lastOutcome.value)
            } finally { coordinator.shutdown() }
        }
    }

    @Test
    fun `efficiency busy local push retries do not request device status`() = runTest {
        assertBusyCycleAvoidsDeviceRequests("catalog_push")
    }

    @Test
    fun `efficiency busy bootstrap retries do not request device status`() = runTest {
        assertBusyCycleAvoidsDeviceRequests("catalog_bootstrap")
    }

    @Test
    fun `efficiency busy event drain retries do not request device status`() = runTest {
        assertBusyCycleAvoidsDeviceRequests("sync_events_drain")
    }

    @Test
    fun `efficiency concurrent signals reserve the flight before slow device authorization`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
        val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
        val statusStarted = CompletableDeferred<Unit>()
        val releaseStatus = CompletableDeferred<Unit>()
        val deviceRemote = FakeShopDeviceRegistrationRemote072("active").apply {
            onStatusSuspendingCall = {
                statusStarted.complete(Unit)
                releaseStatus.await()
            }
        }
        val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote)
        val push = launch { coordinator.runPushCycle("local_catalog_commit") }
        statusStarted.await()
        val bootstrap = launch { coordinator.runBootstrapCycle("foreground") }
        val drain = launch { coordinator.runSyncEventDrainCycle("foreground") }
        runCurrent()
        val deviceCallsWhileSuspended = deviceRemote.statusCalls
        val flightReserved = !tracker.tryBegin(CatalogSyncFlightOwner.MANUAL)
        if (!flightReserved) tracker.finish(CatalogSyncFlightOwner.MANUAL)
        val bootstrapCoalesced = bootstrap.isCompleted
        val drainCoalesced = drain.isCompleted
        val remoteCallsWhileSuspended = repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls
        releaseStatus.complete(Unit)
        push.join()
        bootstrap.join()
        drain.join()
        assertEquals(1, deviceCallsWhileSuspended)
        assertTrue("flight must be reserved while authorization is suspended", flightReserved)
        assertTrue("busy bootstrap must return without waiting for authorization", bootstrapCoalesced)
        assertTrue("busy drain must return without waiting for authorization", drainCoalesced)
        assertEquals(0, remoteCallsWhileSuspended)
        assertEquals(1, repository.quickWithEventsCalls)
        assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
        tracker.finish(CatalogSyncFlightOwner.MANUAL)
        coordinator.shutdown()
    }

    @Test
    fun `efficiency device denial releases every reserved cycle without remote work`() = runTest {
        for (cycle in listOf("catalog_push", "catalog_bootstrap", "sync_events_drain")) {
            val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
            val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
            val deviceRemote = FakeShopDeviceRegistrationRemote072("revoked")
            val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote)

            runEfficiencyCycle(coordinator, cycle)

            assertEquals(1, deviceRemote.statusCalls)
            assertEquals(0, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)
            assertTrue("denial must release $cycle", tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
            tracker.finish(CatalogSyncFlightOwner.MANUAL)
            coordinator.shutdown()
        }
    }

    @Test
    fun `efficiency cancellation during device check releases every reserved cycle`() = runTest {
        for (cycle in listOf("catalog_push", "catalog_bootstrap", "sync_events_drain")) {
            val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
            val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
            val statusStarted = CompletableDeferred<Unit>()
            val deviceRemote = FakeShopDeviceRegistrationRemote072("active").apply {
                onStatusSuspendingCall = {
                    statusStarted.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
            }
            val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote)
            val job = launch { runEfficiencyCycle(coordinator, cycle) }
            statusStarted.await()

            val flightReserved = !tracker.tryBegin(CatalogSyncFlightOwner.MANUAL)
            if (!flightReserved) tracker.finish(CatalogSyncFlightOwner.MANUAL)
            job.cancel()
            job.join()

            assertTrue("authorization must own $cycle", flightReserved)
            assertEquals(0, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)
            assertTrue("cancellation must release $cycle", tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
            tracker.finish(CatalogSyncFlightOwner.MANUAL)
            coordinator.shutdown()
        }
    }

    @Test
    fun `efficiency device check exception releases every reserved cycle`() = runTest {
        for (cycle in listOf("catalog_push", "catalog_bootstrap", "sync_events_drain")) {
            val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
            val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
            val deviceRemote = FakeShopDeviceRegistrationRemote072("active").apply {
                onStatusCall = { error("synthetic_status_failure") }
            }
            val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote)

            assertTrue(runCatching { runEfficiencyCycle(coordinator, cycle) }.isFailure)

            assertEquals(0, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)
            assertTrue("status exception must release $cycle", tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
            tracker.finish(CatalogSyncFlightOwner.MANUAL)
            coordinator.shutdown()
        }
    }

    @Test
    fun `efficiency logout account or shop change during device check fences every reserved cycle`() = runTest {
        for (scopeChange in listOf("logout", "account", "shop")) {
            for (cycle in listOf("catalog_push", "catalog_bootstrap", "sync_events_drain")) {
                val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
                val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
                val auth = MutableStateFlow<AuthState>(AuthState.SignedIn(USER_ID, "user@example.test"))
                var shop = selectedShop(SHOP_ID)
                val deviceRemote = FakeShopDeviceRegistrationRemote072("active").apply {
                    onStatusCall = {
                        when (scopeChange) {
                            "logout" -> auth.value = AuthState.SignedOut
                            "account" -> auth.value = AuthState.SignedIn("synthetic-other-owner", "other@example.test")
                            "shop" -> shop = selectedShop("synthetic-other-shop")
                        }
                    }
                }
                val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote, auth) { shop }

                runEfficiencyCycle(coordinator, cycle)

                assertEquals(1, deviceRemote.statusCalls)
                assertEquals("$scopeChange must fence $cycle", 0, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)
                assertTrue("$scopeChange must release $cycle", tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))
                tracker.finish(CatalogSyncFlightOwner.MANUAL)
                coordinator.shutdown()
            }
        }
    }

    private suspend fun TestScope.assertBusyCycleAvoidsDeviceRequests(cycle: String) {
        val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
        val tracker = CatalogSyncStateTracker().apply { updateNetworkAvailability(true) }
        val deviceRemote = FakeShopDeviceRegistrationRemote072("active")
        val coordinator = efficiencyCoordinator(repository, tracker, deviceRemote)
        assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.MANUAL))

        runEfficiencyCycle(coordinator, cycle)
        advanceTimeBy(2_001L)
        runCurrent()
        println("sync_efficiency scenario=$cycle heldFlightMs=2001 deviceStatusCallsWhileBusy=${deviceRemote.statusCalls}")
        assertEquals("busy $cycle must not make authorization requests", 0, deviceRemote.statusCalls)
        assertEquals(0, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)

        tracker.finish(CatalogSyncFlightOwner.MANUAL)
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals("deferred $cycle must check device status when admitted", 1, deviceRemote.statusCalls)
        assertEquals(1, repository.quickWithEventsCalls + repository.bootstrapCalls + repository.drainCalls)
        coordinator.shutdown()
    }

    private fun TestScope.efficiencyCoordinator(
        repository: FakeCatalogAutoSyncRepository043,
        tracker: CatalogSyncStateTracker,
        deviceRemote: FakeShopDeviceRegistrationRemote072,
        auth: MutableStateFlow<AuthState> = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
        shopProvider: () -> SelectedShop? = { selectedShop(SHOP_ID) }
    ): CatalogAutoSyncCoordinator = CatalogAutoSyncCoordinator(
        repository = repository,
        remote = FakeCatalogRemote043(),
        priceRemote = FakePriceRemote043(),
        syncEventRemote = FakeSyncEventRemote043(),
        deviceAuthorization = ShopDeviceAuthorizationRepository(deviceRemote),
        authFlow = auth,
        selectedShopProvider = shopProvider,
        syncStateTracker = tracker,
        scope = backgroundScope,
        debounceMs = Long.MAX_VALUE
    )

    private suspend fun runEfficiencyCycle(coordinator: CatalogAutoSyncCoordinator, cycle: String) {
        when (cycle) {
            "catalog_push" -> coordinator.runPushCycle("local_catalog_commit")
            "catalog_bootstrap" -> coordinator.runBootstrapCycle("foreground")
            "sync_events_drain" -> coordinator.runSyncEventDrainCycle("foreground")
            else -> error("unknown synthetic cycle")
        }
    }

    @Test
    fun `123 default catalog auto push debounce stays within warm autosync budget`() {
        assertEquals(500L, CatalogAutoSyncCoordinator.DEBOUNCE_MS)
        assertEquals(2_000L, CatalogAutoSyncCoordinator.FOREGROUND_SYNC_EVENT_INTERVAL_MS)
    }

    @Test
    fun `139 checking review and owner or shop mismatch block every automatic catalog path`() = runTest {
        val selectedShop = selectedShop(SHOP_ID)
        val activeScope = task126ActiveOwnerStoreScope(USER_ID, selectedShop)
        val blockedStates = listOf(
            Task126BusinessDataScopeState.checking(),
            Task126BusinessDataScopeState(
                status = Task126BusinessDataScopeStatus.REVIEW_REQUIRED_UNBOUND
            ),
            Task126BusinessDataScopeState.ready(
                Task126OwnerStoreScope(
                    ownerHash = "synthetic-other-owner-hash",
                    storeId = activeScope.storeId,
                    localStoreId = activeScope.localStoreId
                )
            ),
            Task126BusinessDataScopeState.ready(
                Task126OwnerStoreScope(
                    ownerHash = activeScope.ownerHash,
                    storeId = "shop:synthetic-other-shop",
                    localStoreId = null
                )
            )
        )

        blockedStates.forEach { blockedState ->
            val repository = FakeCatalogAutoSyncRepository043().apply {
                shouldBootstrap = false
                hasPendingWork = true
            }
            val tracker = CatalogSyncStateTracker(blockedState)
            val catalogRemote = FakeCatalogRemote043()
            val syncEventRemote = FakeSyncEventRemote043()
            val deviceRemote = FakeShopDeviceRegistrationRemote072(status = "active")
            val logs = mutableListOf<String>()
            val coordinator = CatalogAutoSyncCoordinator(
                repository = repository,
                remote = catalogRemote,
                priceRemote = FakePriceRemote043(),
                syncEventRemote = syncEventRemote,
                deviceAuthorization = ShopDeviceAuthorizationRepository(deviceRemote),
                authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
                selectedShopProvider = { selectedShop },
                syncStateTracker = tracker,
                scope = backgroundScope,
                debounceMs = Long.MAX_VALUE,
                logger = { logs += it }
            )

            coordinator.runBootstrapCycle("auth_signed_in")
            coordinator.runPushCycle("local_catalog_commit")
            coordinator.runSyncEventDrainCycle("foreground")

            assertEquals(0, repository.bootstrapCalls)
            assertEquals(0, repository.pushCalls)
            assertEquals(0, repository.quickWithEventsCalls)
            assertEquals(0, repository.drainCalls)
            assertEquals(0, deviceRemote.statusCalls)
            assertEquals(0, catalogRemote.configurationReads)
            assertEquals(0, syncEventRemote.configurationReads)
            assertEquals(3, logs.count { it.contains("reason=business_scope_blocked") })
            coordinator.shutdown()
        }
    }

    @Test
    fun `139 same owner and shop scope allows bootstrap push drain and device checks`() = runTest {
        val selectedShop = selectedShop(SHOP_ID)
        val activeScope = task126ActiveOwnerStoreScope(USER_ID, selectedShop)
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = true
            hasPendingWork = true
        }
        val tracker = CatalogSyncStateTracker(Task126BusinessDataScopeState.ready(activeScope))
        tracker.updateNetworkAvailability(true)
        val catalogRemote = FakeCatalogRemote043()
        val syncEventRemote = FakeSyncEventRemote043()
        val deviceRemote = FakeShopDeviceRegistrationRemote072(status = "active")
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = catalogRemote,
            priceRemote = FakePriceRemote043(),
            syncEventRemote = syncEventRemote,
            deviceAuthorization = ShopDeviceAuthorizationRepository(deviceRemote),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE
        )

        coordinator.runBootstrapCycle("auth_signed_in")
        repository.shouldBootstrap = false
        coordinator.runPushCycle("local_catalog_commit")
        coordinator.runSyncEventDrainCycle("foreground")

        assertEquals(1, repository.bootstrapCalls)
        assertEquals(0, repository.pushCalls)
        assertEquals(1, repository.quickWithEventsCalls)
        assertEquals(1, repository.drainCalls)
        assertEquals(3, deviceRemote.statusCalls)
        assertTrue(catalogRemote.configurationReads > 0)
        assertTrue(syncEventRemote.configurationReads > 0)
        coordinator.shutdown()
    }

    @Test
    fun `139 scope change during device check blocks catalog remote write`() = runTest {
        val selectedShop = selectedShop(SHOP_ID)
        val tracker = CatalogSyncStateTracker(
            Task126BusinessDataScopeState.ready(
                task126ActiveOwnerStoreScope(USER_ID, selectedShop)
            )
        )
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
        }
        val deviceRemote = FakeShopDeviceRegistrationRemote072(status = "active").apply {
            onStatusCall = {
                tracker.updateBusinessDataScopeState(Task126BusinessDataScopeState.checking())
            }
        }
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            deviceAuthorization = ShopDeviceAuthorizationRepository(deviceRemote),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = logs::add
        )

        coordinator.runPushCycle("local_catalog_commit")

        assertEquals(1, deviceRemote.statusCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("business_scope_changed_during_device_check") })
        coordinator.shutdown()
    }

    @Test
    fun `132 automatic push is blocked by safety guard when signed in and foreground`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043()
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runPushCycle("test")

        assertEquals(0, repository.pushCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertEquals(0, repository.bootstrapCalls)
        assertEquals(false, tracker.isSyncing.value)
        assertTrue(logs.any { it.contains("automatic_push_safety_guard") })
        coordinator.shutdown()
    }

    @Test
    fun `072 revoked device blocks automatic local push before remote writes`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            deviceAuthorization = ShopDeviceAuthorizationRepository(
                FakeShopDeviceRegistrationRemote072(status = "revoked")
            ),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runPushCycle("local_commit")

        assertEquals(0, repository.pushCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertEquals(CatalogSyncStage.DEVICE_STATUS, tracker.state.value.stage)
        assertEquals(CatalogSyncStatus.FAILED, tracker.state.value.status)
        assertTrue(logs.any { it.contains("blocked_by_device_status") && it.contains("status=revoked") })
        coordinator.shutdown()
    }

    @Test
    fun `136 local push retries after transient device status cancellation`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val deviceRemote = FakeShopDeviceRegistrationRemote072(status = "active").apply {
            nextStatus = Result.failure(CancellationException("cancelled"))
        }
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            deviceAuthorization = ShopDeviceAuthorizationRepository(deviceRemote),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        coordinator.runPushCycle("local_commit")

        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("blocked_by_device_status") && it.contains("status=network_error") })
        assertTrue(logs.any { it.contains("queued_after_device_status") })

        advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_BUSY_MS + 2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        coordinator.shutdown()
    }

    @Test
    fun `136 local push suppresses persistent retryable device status loop`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            deviceAuthorization = ShopDeviceAuthorizationRepository(
                FakeShopDeviceRegistrationRemote072(status = "network_error")
            ),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        coordinator.runPushCycle("local_commit")
        repeat(CatalogAutoSyncCoordinator.RETRY_AFTER_DEVICE_STATUS_MAX_ATTEMPTS + 2) {
            advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_DEVICE_STATUS_MAX_MS + 10L)
            runCurrent()
        }

        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("cycle=catalog_push outcome=device_status_retry_suppressed") })
        coordinator.shutdown()
    }

    @Test
    fun `136 local push retries after guarded write cancellation inside push`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            failQuickOnce = CancellationException("cancelled")
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        coordinator.runPushCycle("local_commit")

        assertEquals(1, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("queued_after_retryable_cancellation") })

        advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_BUSY_MS + 2L)
        advanceUntilIdle()

        assertEquals(2, repository.quickWithEventsCalls)
        coordinator.shutdown()
    }

    @Test
    fun `043 auto push skips while a manual catalog flight owns the tracker`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043()
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE
        )

        tracker.tryBegin(CatalogSyncFlightOwner.MANUAL)
        coordinator.runPushCycle("manual_busy")

        assertEquals(0, repository.pushCalls)
        assertEquals(null, tracker.lastOutcome.value)
        tracker.finish(CatalogSyncFlightOwner.MANUAL)
        coordinator.shutdown()
    }

    @Test
    fun `132 local push waits while sync event drain owns tracker then retries`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.SYNC_EVENTS))
        coordinator.runPushCycle("local_commit")

        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("cycle=catalog_push outcome=skip reason=sync_busy") })

        tracker.finish(CatalogSyncFlightOwner.SYNC_EVENTS)
        advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_BUSY_MS + 2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        coordinator.shutdown()
    }

    @Test
    fun `136 generic local catalog change waits while sync event drain owns tracker then retries`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        assertTrue(tracker.tryBegin(CatalogSyncFlightOwner.SYNC_EVENTS))
        coordinator.onLocalCatalogChanged()
        coordinator.runPushCycle("local_catalog_commit")

        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("cycle=catalog_push outcome=skip reason=sync_busy") })

        tracker.finish(CatalogSyncFlightOwner.SYNC_EVENTS)
        advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_BUSY_MS + 2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        coordinator.shutdown()
    }

    @Test
    fun `132D local dirty push schedules final sync event drain`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L
        )
        runCurrent()

        coordinator.runPushCycle("local_commit")
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        assertEquals(1, repository.drainCalls)
        coordinator.shutdown()
    }

    @Test
    fun `132 sync event drain yields to catalog bootstrap when bootstrap is required`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = true
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runSyncEventDrainCycle("foreground")

        assertEquals(0, repository.drainCalls)
        assertEquals(false, tracker.isSyncing.value)
        assertTrue(logs.any { it.contains("cycle=sync_events_drain outcome=skip reason=bootstrap_required") })
        coordinator.shutdown()
    }

    @Test
    fun `132 auto push with sync events is blocked before repository calls`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            nextQuickSummary = emptySummary(pushedProducts = 1).copy(
                manualFullSyncRequired = true,
                syncEventsGapDetected = true,
                syncEventsTooLarge = true,
                syncEventOutboxRetried = 1,
                syncEventOutboxPending = 2
            )
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runPushCycle("sync_events")

        assertEquals(0, repository.pushCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertEquals(null, tracker.lastOutcome.value?.source)
        assertTrue(logs.any { it.contains("automatic_push_safety_guard") })
        coordinator.shutdown()
    }

    @Test
    fun `139 quick push gap closes scope and does not enqueue another drain`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            nextQuickSummary = emptySummary(pushedProducts = 1).copy(
                manualFullSyncRequired = true,
                syncEventsGapDetected = true
            )
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L
        )

        coordinator.runPushCycle("local_commit")
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        assertEquals(0, repository.drainCalls)
        assertEquals(
            Task126BusinessDataScopeStatus.ERROR_RECOVERABLE,
            tracker.businessDataScopeState.value.status
        )
        assertEquals(CatalogSyncStatus.FAILED, tracker.state.value.status)
        coordinator.shutdown()
    }

    @Test
    fun `061 sync event drain publishes summary outcome`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            nextDrainSummary = emptySummary(pulledProducts = 1).copy(
                manualFullSyncRequired = true,
                syncEventsFetched = 3,
                syncEventsProcessed = 2,
                syncEventsGapDetected = true,
                syncEventOutboxRetried = 1,
                syncEventOutboxPending = 1
            )
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val recoveryTriggers = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            onRecoveryRequired = { recoveryTriggers += it },
            logger = { logs += it }
        )

        coordinator.runSyncEventDrainCycle("test")

        assertEquals(1, repository.drainCalls)
        assertEquals(CatalogSyncFlightOwner.SYNC_EVENTS, tracker.lastOutcome.value?.source)
        assertEquals(USER_ID, tracker.lastOutcome.value?.ownerUserId)
        assertEquals(true, tracker.lastOutcome.value?.summary?.manualFullSyncRequired)
        assertTrue(logs.any { it.contains("manualFullSyncRequired=true") })
        assertTrue(logs.any { it.contains("syncEventsGapDetected=true") })
        assertTrue(logs.any { it.contains("syncEventOutboxRetried=1") })
        assertTrue(logs.any { it.contains("outboxPending=1") })
        assertEquals(
            Task126BusinessDataScopeStatus.ERROR_RECOVERABLE,
            tracker.businessDataScopeState.value.status
        )
        assertEquals("sync_recovery_required", tracker.businessDataScopeState.value.errorCode)
        assertEquals(listOf("sync_events_drain"), recoveryTriggers)
        assertEquals(CatalogSyncStatus.FAILED, tracker.state.value.status)
        assertTrue(logs.any { it.contains("outcome=blocked_recovery_required") })
        coordinator.shutdown()
    }

    @Test
    fun `139 dirty local event blocks completion without forcing destructive recovery`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            nextDrainSummary = emptySummary().copy(syncEventsSkippedDirtyLocal = 1)
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runSyncEventDrainCycle("dirty_local")

        assertEquals(CatalogSyncStatus.FAILED, tracker.state.value.status)
        assertEquals(Task126BusinessDataScopeStatus.UNMANAGED_ALLOWED, tracker.businessDataScopeState.value.status)
        assertTrue(logs.any { it.contains("outcome=blocked_dirty_local") })
        coordinator.shutdown()
    }

    @Test
    fun `132D foreground runs pull only reconcile when local baseline is already usable`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = false
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            logger = { logs += it }
        )

        coordinator.runBootstrapCycle("foreground")

        assertEquals(1, repository.bootstrapCalls)
        assertEquals(0, repository.pushCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertEquals(CatalogSyncFlightOwner.BOOTSTRAP, tracker.lastOutcome.value?.source)
        assertEquals(USER_ID, tracker.lastOutcome.value?.ownerUserId)
        assertTrue(logs.any { it.contains("bootstrapRequired=false") && it.contains("pullOnly=true") })
        coordinator.shutdown()
    }

    @Test
    fun `139 sync event gap persists fail closed without ordinary bootstrap loop`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            nextDrainSummary = emptySummary().copy(manualFullSyncRequired = true)
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L
        )

        runCurrent()
        coordinator.runSyncEventDrainCycle("test")
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(1, repository.drainCalls)
        assertEquals(0, repository.bootstrapCalls)
        assertEquals(
            Task126BusinessDataScopeStatus.ERROR_RECOVERABLE,
            tracker.businessDataScopeState.value.status
        )

        coordinator.onNetworkAvailable()
        coordinator.onAppForeground()
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(1, repository.drainCalls)
        assertEquals(0, repository.bootstrapCalls)
        coordinator.shutdown()
    }

    @Test
    fun `139 bounded rpc poll runs near two second cadence and stops in background`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            foregroundSyncEventIntervalMs = 10L
        )

        runCurrent()
        advanceTimeBy(2L)
        advanceUntilIdle()
        repository.drainCalls = 0

        coordinator.onAppForeground()
        advanceTimeBy(35L)
        runCurrent()

        assertTrue(repository.drainCalls in 3..5)
        coordinator.onAppBackground()
        val callsAtBackground = repository.drainCalls
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(callsAtBackground, repository.drainCalls)
        coordinator.shutdown()
    }

    @Test
    fun `139 bounded rpc poll requires verified network and resolved shop`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply { shouldBootstrap = false }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(false)
        var currentShop: SelectedShop? = null
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { currentShop },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            foregroundSyncEventIntervalMs = 10L
        )

        runCurrent()
        coordinator.onAppForeground()
        advanceTimeBy(25L)
        runCurrent()
        assertEquals(0, repository.drainCalls)

        currentShop = selectedShop(SHOP_ID)
        advanceTimeBy(25L)
        runCurrent()
        assertEquals(0, repository.drainCalls)

        tracker.updateNetworkAvailability(true)
        coordinator.onNetworkAvailable()
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(1, repository.drainCalls)
        coordinator.shutdown()
    }

    @Test
    fun `139 bounded rpc poll backs off after transport failures`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            failDrain = IllegalStateException("fixture_transport_failure")
        }
        val tracker = CatalogSyncStateTracker()
        tracker.updateNetworkAvailability(true)
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            selectedShopProvider = { selectedShop(SHOP_ID) },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            foregroundSyncEventIntervalMs = 10L,
            foregroundSyncEventMaxBackoffMs = 40L,
            logger = { logs += it }
        )

        runCurrent()
        coordinator.onAppForeground()
        advanceTimeBy(35L)
        runCurrent()

        assertTrue(repository.drainCalls in 2..3)
        assertTrue(logs.any { it.contains("nextPollMs=20") })
        assertTrue(logs.any { it.contains("nextPollMs=40") })
        coordinator.shutdown()
    }

    @Test
    fun `139 automatic login scope pulls before pending local catalog push`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )

        coordinator.onLocalProductChanged(42L)
        coordinator.runBootstrapCycle("device_active_direct")

        assertEquals(1, repository.bootstrapCalls)
        assertEquals(0, repository.quickWithEventsCalls)
        assertTrue(logs.any { it.contains("cycle=catalog_bootstrap outcome=ok") })

        advanceTimeBy(CatalogAutoSyncCoordinator.RETRY_AFTER_BUSY_MS + 2L)
        advanceUntilIdle()

        assertEquals(1, repository.quickWithEventsCalls)
        coordinator.shutdown()
    }

    @Test
    fun `136 automatic bootstrap defers during local push quiet window`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = true
            clearPendingOnPush = true
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 10_000L,
            logger = { logs += it }
        )

        coordinator.runPushCycle("local_catalog_commit")
        coordinator.runBootstrapCycle("auth_signed_in_retry_after_busy")

        assertEquals(1, repository.quickWithEventsCalls)
        assertEquals(0, repository.bootstrapCalls)
        assertTrue(logs.any { it.contains("deferred_after_recent_local_push") })
        coordinator.shutdown()
    }

    @Test
    fun `132 guarded auto push failure path does not touch repository or publish outcome`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            failQuick = IllegalStateException("quick failed")
        }
        val tracker = CatalogSyncStateTracker()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE
        )

        coordinator.runPushCycle("failure")

        assertEquals(0, repository.quickWithEventsCalls)
        assertEquals(null, tracker.lastOutcome.value)
        assertEquals(false, tracker.isSyncing.value)
        coordinator.shutdown()
    }

    @Test
    fun `043 bootstrap pull is process scoped by user and retry guard`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043()
        val tracker = CatalogSyncStateTracker()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = Long.MAX_VALUE,
            bootstrapRetryGuardMs = Long.MAX_VALUE
        )

        coordinator.runBootstrapCycle("first")
        coordinator.runBootstrapCycle("second")

        assertEquals(1, repository.bootstrapCalls)
        assertEquals(0, repository.pushCalls)
        coordinator.shutdown()
    }

    @Test
    fun `132 network available does not schedule automatic push while guard is active`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043()
        val tracker = CatalogSyncStateTracker()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            bootstrapRetryGuardMs = Long.MAX_VALUE
        )
        runCurrent()
        advanceTimeBy(2L)
        advanceUntilIdle()
        repository.pushCalls = 0
        repository.bootstrapCalls = 0

        coordinator.onNetworkAvailable()
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(0, repository.pushCalls)
        assertTrue(repository.bootstrapCalls in 0..1)
        assertEquals(false, tracker.isSyncing.value)
        coordinator.shutdown()
    }

    @Test
    fun pendingOfflineCatalogSaveResumesOnceWhenContextRecoveryOwnsReconnect() = runTest {
        val shop = selectedShop(SHOP_ID)
        val ready = Task126BusinessDataScopeState.ready(task126ActiveOwnerStoreScope(USER_ID, shop))
        val tracker = CatalogSyncStateTracker(ready).apply { updateNetworkAvailability(true) }
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = false
            clearPendingOnPush = true
        }
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            syncEventRemote = FakeSyncEventRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, null)),
            selectedShopProvider = { shop },
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )
        try {
            runCurrent()
            advanceTimeBy(2_000L); runCurrent()
            check(!repository.hasPendingWork)
            val initialWrites = repository.quickWithEventsCalls + repository.pushCalls

            tracker.updateNetworkAvailability(false)
            tracker.updateBusinessDataScopeState(ready.copy(
                status = Task126BusinessDataScopeStatus.ERROR_RECOVERABLE,
                errorCode = "shop_context_unavailable",
                localAccessScope = ready.boundScope
            ))
            assertTrue(tracker.businessDataScopeState.value.allowsLocalOperations)
            assertEquals(false, tracker.businessDataScopeState.value.allowsCloudSync)
            repository.hasPendingWork = true
            coordinator.onLocalProductChanged(7L)
            advanceTimeBy(2_000L); runCurrent()
            assertTrue(repository.hasPendingWork)
            assertEquals(initialWrites, repository.quickWithEventsCalls + repository.pushCalls)
            assertTrue(logs.any { it.contains("cycle=catalog_push") && it.contains("business_scope_blocked") })

            // The application's network callback exits after starting context recovery.
            // Its successful publication invokes onShopContextChanged, not onNetworkAvailable.
            tracker.updateNetworkAvailability(true)
            advanceTimeBy(2_000L); runCurrent()
            assertEquals(initialWrites, repository.quickWithEventsCalls + repository.pushCalls)
            tracker.updateBusinessDataScopeState(ready)
            repeat(3) { coordinator.onShopContextChanged() }
            advanceTimeBy(3_000L); runCurrent()
            assertEquals("Retained offline Save must be dispatched exactly once on context readiness", initialWrites + 1,
                repository.quickWithEventsCalls + repository.pushCalls)
            assertEquals(false, repository.hasPendingWork)

            repeat(3) { coordinator.onShopContextChanged() }
            advanceTimeBy(3_000L); runCurrent()
            assertEquals("Repeated ready signals must not duplicate the acknowledged Save", initialWrites + 1,
                repository.quickWithEventsCalls + repository.pushCalls)
            assertEquals(false, repository.hasPendingWork)
        } finally { coordinator.shutdown() }
    }

    @Test
    fun `132 generic local catalog change pushes when baseline is usable and pending work exists`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
        }
        val tracker = CatalogSyncStateTracker()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L
        )
        runCurrent()
        advanceTimeBy(2L)
        advanceUntilIdle()
        repository.pushCalls = 0

        coordinator.onLocalCatalogChanged()
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(1, repository.pushCalls)
        assertEquals(false, tracker.isSyncing.value)
        coordinator.shutdown()
    }

    @Test
    fun `132 local catalog change is blocked when bootstrap is required`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043()
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )
        runCurrent()
        advanceTimeBy(2L)
        advanceUntilIdle()
        repository.pushCalls = 0
        repository.bootstrapCalls = 0

        coordinator.onLocalCatalogChanged()
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(0, repository.pushCalls)
        assertTrue(logs.any { it.contains("policy=bootstrap_required") })
        assertEquals(false, tracker.isSyncing.value)
        coordinator.shutdown()
    }

    @Test
    fun `132 local catalog change is skipped when no pending catalog work exists`() = runTest {
        val repository = FakeCatalogAutoSyncRepository043().apply {
            shouldBootstrap = false
            hasPendingWork = false
        }
        val tracker = CatalogSyncStateTracker()
        val logs = mutableListOf<String>()
        val coordinator = CatalogAutoSyncCoordinator(
            repository = repository,
            remote = FakeCatalogRemote043(),
            priceRemote = FakePriceRemote043(),
            authFlow = MutableStateFlow(AuthState.SignedIn(USER_ID, "user@example.test")),
            syncStateTracker = tracker,
            scope = backgroundScope,
            debounceMs = 1L,
            logger = { logs += it }
        )
        runCurrent()
        advanceTimeBy(2L)
        advanceUntilIdle()
        repository.pushCalls = 0
        repository.bootstrapCalls = 0

        coordinator.onLocalCatalogChanged()
        advanceTimeBy(2L)
        advanceUntilIdle()

        assertEquals(0, repository.pushCalls)
        assertTrue(logs.any { it.contains("reason=no_pending_catalog_work") })
        assertEquals(false, tracker.isSyncing.value)
        coordinator.shutdown()
    }

    private class FakeCatalogAutoSyncRepository043 : CatalogAutoSyncRepository {
        var pushCalls = 0
        var quickWithEventsCalls = 0
        var drainCalls = 0
        var bootstrapCalls = 0
        var shouldBootstrap = true
        var hasPendingWork = true
        var nextQuickSummary: CatalogSyncSummary = emptySummary(pushedProducts = 1, pushedProductPrices = 1)
        var nextDrainSummary: CatalogSyncSummary = emptySummary(pulledProducts = 1)
        var failQuick: Throwable? = null
        var failQuickOnce: Throwable? = null
        var failDrain: Throwable? = null
        var clearPendingOnPush = false
        var afterDrain: () -> Unit = {}

        override suspend fun shouldRunCatalogBootstrap(ownerUserId: String): Boolean = shouldBootstrap

        override suspend fun hasCatalogCloudPendingWorkInclusive(): Boolean = hasPendingWork

        override suspend fun pushDirtyCatalogDeltaToRemote(
            remote: CatalogRemoteDataSource,
            priceRemote: ProductPriceRemoteDataSource,
            ownerUserId: String,
            progressReporter: CatalogSyncProgressReporter
        ): Result<CatalogSyncSummary> {
            pushCalls++
            progressReporter.onProgress(CatalogSyncProgressState.running(CatalogSyncStage.PUSH_PRODUCTS))
            if (clearPendingOnPush) hasPendingWork = false
            return Result.success(emptySummary(pushedProducts = 1, pushedProductPrices = 1))
        }

        override suspend fun syncCatalogQuickWithEvents(
            remote: CatalogRemoteDataSource,
            priceRemote: ProductPriceRemoteDataSource,
            syncEventRemote: SyncEventRemoteDataSource,
            ownerUserId: String,
            progressReporter: CatalogSyncProgressReporter,
            sessionRemote: SessionBackupRemoteDataSource?
        ): Result<CatalogSyncSummary> {
            quickWithEventsCalls++
            progressReporter.onProgress(CatalogSyncProgressState.running(CatalogSyncStage.PUSH_PRODUCTS))
            failQuickOnce?.let {
                failQuickOnce = null
                return Result.failure(it)
            }
            failQuick?.let { return Result.failure(it) }
            if (clearPendingOnPush) hasPendingWork = false
            return Result.success(nextQuickSummary)
        }

        override suspend fun drainSyncEventsFromRemote(
            remote: CatalogRemoteDataSource,
            priceRemote: ProductPriceRemoteDataSource,
            syncEventRemote: SyncEventRemoteDataSource,
            ownerUserId: String,
            progressReporter: CatalogSyncProgressReporter,
            sessionRemote: SessionBackupRemoteDataSource?
        ): Result<CatalogSyncSummary> {
            drainCalls++
            progressReporter.onProgress(CatalogSyncProgressState.running(CatalogSyncStage.SYNC_EVENTS_DRAIN))
            failDrain?.let { return Result.failure(it) }
            afterDrain()
            return Result.success(nextDrainSummary)
        }

        override suspend fun pullCatalogBootstrapFromRemote(
            remote: CatalogRemoteDataSource,
            priceRemote: ProductPriceRemoteDataSource,
            progressReporter: CatalogSyncProgressReporter
        ): Result<CatalogSyncSummary> {
            bootstrapCalls++
            progressReporter.onProgress(CatalogSyncProgressState.running(CatalogSyncStage.PULL_CATALOG))
            return Result.success(emptySummary(pulledProducts = 1, pulledProductPrices = 1))
        }
    }

    private class FakeCatalogRemote043(
        private val configured: Boolean = true
    ) : CatalogRemoteDataSource {
        var configurationReads = 0

        override val isConfigured: Boolean
            get() {
                configurationReads += 1
                return configured
            }

        override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>): Result<Unit> = Result.success(Unit)
        override suspend fun upsertCategories(rows: List<InventoryCategoryRow>): Result<Unit> = Result.success(Unit)
        override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> = Result.success(Unit)
        override suspend fun fetchCatalog(): Result<InventoryCatalogFetchBundle> =
            Result.success(InventoryCatalogFetchBundle(emptyList(), emptyList(), emptyList()))
        override suspend fun fetchCatalogByIds(
            supplierIds: Set<String>,
            categoryIds: Set<String>,
            productIds: Set<String>
        ): Result<InventoryCatalogFetchBundle> =
            Result.success(InventoryCatalogFetchBundle(emptyList(), emptyList(), emptyList()))
        override suspend fun markSupplierTombstoned(patch: CatalogTombstonePatch): Result<Unit> = Result.success(Unit)
        override suspend fun markCategoryTombstoned(patch: CatalogTombstonePatch): Result<Unit> = Result.success(Unit)
        override suspend fun markProductTombstoned(patch: CatalogTombstonePatch): Result<Unit> = Result.success(Unit)
    }

    private class FakePriceRemote043(
        override val isConfigured: Boolean = true
    ) : ProductPriceRemoteDataSource {
        override suspend fun upsertProductPrices(rows: List<InventoryProductPriceRow>): Result<Unit> = Result.success(Unit)
        override suspend fun fetchProductPrices(): Result<List<InventoryProductPriceRow>> = Result.success(emptyList())
        override suspend fun fetchProductPricesByIds(remoteIds: Set<String>): Result<List<InventoryProductPriceRow>> =
            Result.success(emptyList())
    }

    private class FakeSyncEventRemote043(
        private val configured: Boolean = true
    ) : SyncEventRemoteDataSource {
        var configurationReads = 0

        override val isConfigured: Boolean
            get() {
                configurationReads += 1
                return configured
            }

        override suspend fun checkCapabilities(ownerUserId: String): Result<SyncEventRemoteCapabilities> =
            Result.success(
                SyncEventRemoteCapabilities(
                    syncEventsAvailable = true,
                    recordSyncEventAvailable = true,
                    realtimeSyncEventsAvailable = true
                )
            )

        override suspend fun recordSyncEvent(params: SyncEventRecordRpcParams): Result<SyncEventRemoteRow> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun fetchSyncEventsAfter(
            ownerUserId: String,
            storeId: String?,
            afterId: Long,
            limit: Long
        ): Result<List<SyncEventRemoteRow>> =
            Result.success(emptyList())
    }

    private class FakeShopDeviceRegistrationRemote072(
        private val status: String
    ) : ShopDeviceRegistrationRemote {
        override val isConfigured: Boolean = true
        var nextStatus: Result<ShopDeviceAuthorizationSnapshot>? = null
        var onStatusCall: (() -> Unit)? = null
        var onStatusSuspendingCall: (suspend () -> Unit)? = null
        var statusCalls = 0

        override suspend fun registerCurrentOwnerDevice(reason: String): Result<ShopDeviceRegistrationResult> =
            Result.success(ShopDeviceRegistrationResult(ok = true, code = "success"))

        override suspend fun currentOwnerDeviceStatus(reason: String): Result<ShopDeviceAuthorizationSnapshot> {
            statusCalls += 1
            onStatusCall?.invoke()
            onStatusSuspendingCall?.invoke()
            return nextStatus?.also { nextStatus = null } ?: Result.success(
                ShopDeviceAuthorizationSnapshot(
                    status = status,
                    code = if (status == "active") "success" else status,
                    canWrite = status == "active",
                    serverTime = "2026-06-19T00:00:00Z",
                    lastSeenAt = "2026-06-19T00:00:00Z",
                    reasonCode = status,
                    recommendedAction = if (status == "active") "allow" else "contact_shop_admin",
                    checkedAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    private companion object {
        const val USER_ID = "00000000-0000-4000-8000-000000000043"
        const val SHOP_ID = "00000000-0000-4000-8000-000000000139"

        fun selectedShop(shopId: String): SelectedShop =
            SelectedShop(
                shopId = shopId,
                code = "synthetic-shop",
                name = "Synthetic shop",
                role = "owner",
                status = "active",
                canWrite = true
            )

        fun emptySummary(
            pushedProducts: Int = 0,
            pulledProducts: Int = 0,
            pushedProductPrices: Int = 0,
            pulledProductPrices: Int = 0
        ): CatalogSyncSummary =
            CatalogSyncSummary(
                pushedSuppliers = 0,
                pushedCategories = 0,
                pushedProducts = pushedProducts,
                pulledSuppliers = 0,
                pulledCategories = 0,
                pulledProducts = pulledProducts,
                pushedProductPrices = pushedProductPrices,
                pulledProductPrices = pulledProductPrices,
                deferredProductPricesNoProductRef = 0,
                skippedProductPricesPullNoProductRef = 0,
                priceSyncFailed = false
            )
    }
}
