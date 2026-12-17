package com.example.merchandisecontrolsplitview

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.example.merchandisecontrolsplitview.data.CatalogSyncStateTracker
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Assert.assertEquals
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
