package com.example.merchandisecontrolsplitview

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.example.merchandisecontrolsplitview.data.CatalogSyncStateTracker
import com.example.merchandisecontrolsplitview.data.AuthState
import com.example.merchandisecontrolsplitview.data.LinkedShop
import com.example.merchandisecontrolsplitview.data.LinkedShopRemoteDataSource
import com.example.merchandisecontrolsplitview.data.SelectedShopStore
import com.example.merchandisecontrolsplitview.data.ShopContextRepository
import com.example.merchandisecontrolsplitview.data.SupabaseAuthManager
import com.example.merchandisecontrolsplitview.data.HistorySessionBackupPushSummary
import com.example.merchandisecontrolsplitview.data.HistorySessionPushCoordinator
import com.example.merchandisecontrolsplitview.data.InventoryRepository
import com.example.merchandisecontrolsplitview.data.RemoteSessionBatchResult
import com.example.merchandisecontrolsplitview.data.SelectedShop
import com.example.merchandisecontrolsplitview.data.SessionBackupRemoteDataSource
import com.example.merchandisecontrolsplitview.data.SessionCloudSessionFlightOwner
import com.example.merchandisecontrolsplitview.data.SyncEventOutboxDao
import com.example.merchandisecontrolsplitview.data.SyncEventRecordRpcParams
import com.example.merchandisecontrolsplitview.data.SyncEventRemoteDataSource
import com.example.merchandisecontrolsplitview.data.SyncEventRemoteRow
import com.example.merchandisecontrolsplitview.data.Task126BusinessDataScopeState
import com.example.merchandisecontrolsplitview.data.Task126BusinessDataScopeStatus
import com.example.merchandisecontrolsplitview.data.task126ActiveOwnerStoreScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ApplicationDefaultNetworkTest {
    @Test
    fun lossOfReplacementDefaultNetworkClearsOnlineState() = withCallback { callback, tracker, validated ->
        val replacement = mockk<Network>()
        callback.onAvailable(replacement)
        callback.onCapabilitiesChanged(replacement, validated)
        assertEquals(true, tracker.networkAvailable.value)

        callback.onLost(replacement)
        assertEquals(false, tracker.networkAvailable.value)
    }

    @Test
    fun unvalidatedReplacementDefaultNetworkClearsOnlineState() = withCallback { callback, tracker, _ ->
        val replacement = mockk<Network>()
        val unvalidated = mockk<NetworkCapabilities>()
        every { unvalidated.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { unvalidated.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false

        callback.onAvailable(replacement)
        callback.onCapabilitiesChanged(replacement, unvalidated)
        assertEquals(false, tracker.networkAvailable.value)
    }

    @Test
    fun validatedReplacementRecoversContextOnlyOnceDespiteRepeatedCallbacksAndOldNetworkLoss() = runBlocking {
        val owner = "00000000-0000-4000-8000-000000000047"
        val shopId = "00000000-0000-4000-8000-000000000048"
        val shop = LinkedShop(shopId, null, "synthetic shop", "owner", "active", selectable = true, canWrite = true)
        val refreshCalls = AtomicInteger()
        val retryStarted = CompletableDeferred<Unit>()
        val allowRetry = CompletableDeferred<Unit>()
        val context = ShopContextRepository(
            remote = object : LinkedShopRemoteDataSource {
                override val isConfigured = true
                override suspend fun fetchLinkedShops(): Result<List<LinkedShop>> = when (refreshCalls.incrementAndGet()) {
                    1 -> Result.success(listOf(shop))
                    2 -> Result.failure(IOException("synthetic offline"))
                    3 -> {
                        retryStarted.complete(Unit)
                        allowRetry.await()
                        Result.success(listOf(shop))
                    }
                    else -> error("duplicate shop context refresh")
                }
            },
            selectedShopStore = object : SelectedShopStore {
                private var selected: String? = null
                override fun getSelectedShopId(ownerUserId: String) = selected
                override fun setSelectedShopId(ownerUserId: String, shopId: String) { selected = shopId }
                override fun clearSelectedShopId(ownerUserId: String) { selected = null }
            },
            currentOwnerUserId = { owner }
        )
        context.refresh(owner)
        assertTrue(context.state.value.syncAllowed)
        val auth = SupabaseAuthManager(client = null, googleWebClientId = "synthetic-test")
        @Suppress("UNCHECKED_CAST")
        val authState = SupabaseAuthManager::class.java.getDeclaredField("_state")
            .apply { isAccessible = true }.get(auth) as MutableStateFlow<AuthState>
        authState.value = AuthState.SignedIn(owner, null)
        val initial = mockk<Network>()
        val replacement = mockk<Network>()
        val validated = mockk<NetworkCapabilities>()
        val unvalidated = mockk<NetworkCapabilities>()
        every { validated.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { validated.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns true
        every { unvalidated.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { unvalidated.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false
        val recordedCallback = slot<ConnectivityManager.NetworkCallback>()
        val connectivity = mockk<ConnectivityManager>()
        every { connectivity.activeNetwork } returns initial
        every { connectivity.getNetworkCapabilities(initial) } returns validated
        every { connectivity.registerDefaultNetworkCallback(capture(recordedCallback)) } returns Unit
        every { connectivity.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) } returns Unit
        val app = object : MerchandiseControlApplication() {
            override fun getSystemService(name: String): Any = when (name) {
                Context.CONNECTIVITY_SERVICE -> connectivity
                else -> error("Unexpected system service $name")
            }
        }
        val tracker = CatalogSyncStateTracker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        fun setApplicationField(name: String, value: Any) {
            MerchandiseControlApplication::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.set(app, value)
        }
        fun invokeApplicationMethod(name: String) {
            MerchandiseControlApplication::class.java.getDeclaredMethod(name)
                .apply { isAccessible = true }.invoke(app)
        }
        try {
            setApplicationField("appScope", scope)
            setApplicationField("catalogSyncStateTracker\$delegate", lazyOf(tracker))
            setApplicationField("authManager\$delegate", lazyOf(auth))
            setApplicationField("shopContextRepository\$delegate", lazyOf(context))
            invokeApplicationMethod("registerNetworkAutoSyncTrigger")
            val callback = recordedCallback.captured
            assertEquals(true, tracker.networkAvailable.value)
            callback.onAvailable(replacement)
            callback.onCapabilitiesChanged(replacement, unvalidated)
            assertEquals(false, tracker.networkAvailable.value)
            context.refresh(owner)
            assertTrue(context.state.value.localAccessAllowed)
            assertFalse(context.state.value.syncAllowed)
            assertEquals(shopId, context.state.value.activeShopId)

            callback.onCapabilitiesChanged(replacement, validated)
            withTimeout(5_000) { retryStarted.await() }
            assertEquals(true, tracker.networkAvailable.value)
            assertTrue(context.state.value.isLoading)
            repeat(3) { callback.onCapabilitiesChanged(replacement, validated) }
            callback.onLost(initial)
            callback.onCapabilitiesChanged(replacement, validated)
            assertEquals(true, tracker.networkAvailable.value)
            assertEquals(3, refreshCalls.get())

            allowRetry.complete(Unit)
            withTimeout(5_000) { context.state.first { !it.isLoading && it.syncAllowed } }
            repeat(3) { callback.onCapabilitiesChanged(replacement, validated) }
            assertEquals(true, tracker.networkAvailable.value)
            assertEquals(shopId, context.state.value.activeShopId)
            assertEquals(3, refreshCalls.get())
        } finally {
            allowRetry.complete(Unit)
            invokeApplicationMethod("unregisterNetworkAutoSyncTrigger")
            scope.cancel()
            auth.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pendingOfflineHistorySaveIsAcknowledgedOnceAfterContextRecovery() = runTest {
        val owner = "00000000-0000-4000-8000-000000000131"
        val shop = SelectedShop("00000000-0000-4000-8000-000000000731", null, "synthetic shop", "owner", "active", true)
        val sessionId = "00000000-0000-4000-8000-000000000132"
        val ready = Task126BusinessDataScopeState.ready(task126ActiveOwnerStoreScope(owner, shop))
        val tracker = CatalogSyncStateTracker(ready).apply { updateNetworkAvailability(true) }
        val repository = mockk<InventoryRepository>()
        val events = mockk<SyncEventRemoteDataSource>()
        val recorded = mutableListOf<SyncEventRecordRpcParams>()
        val remote = mockk<SessionBackupRemoteDataSource>()
        every { remote.isConfigured } returns true
        every { events.isConfigured } returns true
        coEvery { events.recordSyncEvent(any()) } coAnswers {
            recorded += firstArg<SyncEventRecordRpcParams>()
            Result.success(mockk<SyncEventRemoteRow>())
        }
        val outbox = mockk<SyncEventOutboxDao>()
        var pending = emptyList<Long>()
        coEvery { repository.bootstrapHistorySessionsFromRemote(any(), shop) } returns
            Result.success(RemoteSessionBatchResult(0, 0, 0, 0, 0))
        coEvery { repository.getPendingHistorySessionPushUids() } answers { pending }
        coEvery { repository.pushHistorySessionsToRemote(any(), owner, setOf(7L), shop) } coAnswers {
            pending = emptyList()
            Result.success(HistorySessionBackupPushSummary(uploaded = 1, skippedAlreadySynced = 0,
                attempted = 1, remoteIds = listOf(sessionId)))
        }
        val coordinator = HistorySessionPushCoordinator(
            repository = repository, remote = remote, syncEventRemote = events,
            syncEventOutboxDao = outbox, authFlow = MutableStateFlow(AuthState.SignedIn(owner, null)),
            selectedShopProvider = { shop }, flightOwner = SessionCloudSessionFlightOwner(),
            syncStateTracker = tracker, scope = backgroundScope, debounceMs = 1L
        )
        try {
            runCurrent()
            advanceTimeBy(2_000L); runCurrent()
            tracker.updateNetworkAvailability(false)
            tracker.updateBusinessDataScopeState(ready.copy(
                status = Task126BusinessDataScopeStatus.ERROR_RECOVERABLE,
                errorCode = "shop_context_unavailable",
                localAccessScope = ready.boundScope
            ))
            assertTrue(tracker.businessDataScopeState.value.allowsLocalOperations)
            pending = listOf(7L)
            coordinator.onLocalHistorySessionChanged(7L)
            advanceTimeBy(2_000L); runCurrent()
            assertEquals(listOf(7L), pending)
            assertEquals(0, recorded.size)
            coVerify(exactly = 0) { repository.pushHistorySessionsToRemote(any(), owner, any(), shop) }

            tracker.updateNetworkAvailability(true)
            advanceTimeBy(2_000L); runCurrent()
            assertEquals(listOf(7L), pending)
            tracker.updateBusinessDataScopeState(ready)
            repeat(3) { coordinator.onShopContextChanged() }
            advanceTimeBy(3_000L); runCurrent()
            assertTrue(pending.isEmpty())
            assertEquals(1, recorded.size)
            assertEquals(listOf(sessionId), recorded.single().entityIds!!.sessionIds)
            assertEquals(shop.shopId, recorded.single().shopId)
            coVerify(exactly = 1) { repository.pushHistorySessionsToRemote(any(), owner, setOf(7L), shop) }
            coVerify(exactly = 0) { outbox.insert(any()) }

            repeat(3) { coordinator.onShopContextChanged() }
            advanceTimeBy(3_000L); runCurrent()
            coVerify(exactly = 1) { repository.pushHistorySessionsToRemote(any(), owner, setOf(7L), shop) }
            assertEquals(1, recorded.size)
            coVerify(exactly = 0) { outbox.insert(any()) }
        } finally { coordinator.shutdown() }
    }

    private fun withCallback(
        check: (ConnectivityManager.NetworkCallback, CatalogSyncStateTracker, NetworkCapabilities) -> Unit
    ) {
        val initialNetwork = mockk<Network>()
        val validated = mockk<NetworkCapabilities>()
        every { validated.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { validated.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns true
        val recordedCallback = slot<ConnectivityManager.NetworkCallback>()
        val connectivity = mockk<ConnectivityManager>()
        every { connectivity.activeNetwork } returns initialNetwork
        every { connectivity.getNetworkCapabilities(initialNetwork) } returns validated
        every { connectivity.registerDefaultNetworkCallback(capture(recordedCallback)) } returns Unit
        val app = object : MerchandiseControlApplication() {
            override fun getSystemService(name: String): Any = when (name) {
                Context.CONNECTIVITY_SERVICE -> connectivity
                else -> error("Unexpected system service $name")
            }
        }
        val tracker = CatalogSyncStateTracker()
        MerchandiseControlApplication::class.java.getDeclaredField("catalogSyncStateTracker\$delegate")
            .apply { isAccessible = true }.set(app, lazyOf(tracker))
        MerchandiseControlApplication::class.java.getDeclaredMethod("registerNetworkAutoSyncTrigger")
            .apply { isAccessible = true }.invoke(app)
        assertEquals(true, tracker.networkAvailable.value)
        check(recordedCallback.captured, tracker, validated)
    }
}
