package com.example.merchandisecontrolsplitview.data

import android.app.Application
import android.os.Debug
import android.os.SystemClock
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.merchandisecontrolsplitview.ui.screens.DatabaseProductListSection
import com.example.merchandisecontrolsplitview.ui.theme.MerchandiseControlTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Real list, isolated disk and controlled transport. Run only on the dedicated T20 runner. */
@RunWith(AndroidJUnit4::class)
class CatalogInteractiveTest {

    @Test fun browseFindAndSaveWithHeldRecovery() = browse(held = true)

    @Test fun browseFindAndSaveOffline() = browse(held = false)

    private fun browse(held: Boolean): Unit = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.applicationContext.javaClass == Application::class.java)
        val root = File(target.cacheDir, "mobile-sync-t20/list-" + UUID.randomUUID())
        check(root.mkdirs())
        val isolated = T20IsolatedDatabaseContext(target, root)
        val db = Room.databaseBuilder(isolated, AppDatabase::class.java, "t20-list.db")
            .addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray()).build()
        val fixture = T20NativeRecoveryFixture(isolated, db, heldPageTimeoutMs = 90_000L)
        val current = mutableStateOf<String?>(null)
        val clicked = AtomicLong()
        val secondPage = mutableStateOf(false)
        val prices = AtomicInteger()
        val compositions = AtomicInteger()
        val loaded = AtomicInteger()
        fun now() = SystemClock.elapsedRealtimeNanos()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ui = instrumentation.uiAutomation
        fun row(node: AccessibilityNodeInfo?, code: String): AccessibilityNodeInfo? {
            node ?: return null
            if (node.isVisibleToUser && node.text?.contains(code) == true) return node
            for (i in 0 until node.childCount) row(node.getChild(i), code)?.let { return it }
            return null
        }
        suspend fun click(code: String, expected: Long): Long {
            val deadline = now() + 15_000_000_000L
            while (now() < deadline) {
                var node = row(ui.rootInActiveWindow, code)
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    while (clicked.get() != expected && now() < deadline) delay(10)
                    check(clicked.get() == expected)
                    return now()
                }
                delay(25)
            }
            error("Missing row $code, loaded=${loaded.get()}, compositions=${compositions.get()}")
        }
        val screen = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            val begin = now()
            fixture.seedViaRecovery()
            val ready = now()
            val repo = DefaultInventoryRepository(db, shopSyncReadRemoteDataSource = fixture.remote)
            val first = requireNotNull(db.productDao().findByBarcode(fixture.firstBarcode))
            val tail = "T20-00020000"
            val last = requireNotNull(db.productDao().findByBarcode(tail))
            val next = requireNotNull(db.productDao().findByBarcode("T20-00000021"))
            if (held) fixture.beginHeldRecovery()
            val start = now()
            screen.onActivity { activity ->
                activity.setContent {
                    MerchandiseControlTheme(darkTheme = false) {
                        val term = current.value
                        val source = remember(term) {
                            Pager(PagingConfig(pageSize = 20, initialLoadSize = 20, prefetchDistance = 5,
                                maxSize = 100, enablePlaceholders = false)) {
                                repo.getCurrentDetailsPaged(term, null)
                            }.flow
                        }
                        val items = source.collectAsLazyPagingItems()
                        val count = items.itemCount
                        SideEffect { compositions.incrementAndGet(); loaded.set(count) }
                        val listState = rememberLazyListState()
                        LaunchedEffect(secondPage.value, term, count >= 40) {
                            if (secondPage.value && term == null) {
                                // Request the boundary first, then the first row of the appended page.
                                listState.scrollToItem(if (count >= 40) 20 else 18)
                            } else if (term != null) listState.scrollToItem(0)
                        }
                        DatabaseProductListSection(
                            filter = term.orEmpty(), products = items, listState = listState,
                            onProductClick = { clicked.set(it.id) }, onDeleteRequest = {}, onShowHistory = {},
                            onRetry = { items.retry() }, observePriceSummary = { id ->
                                prices.incrementAndGet()
                                repo.observePriceSummaryForProduct(id)
                            })
                    }
                }
            }
            val firstTap = click(first.barcode, first.id)
            val firstLoad = loaded.get()
            screen.onActivity { secondPage.value = true }
            val secondTap = click(next.barcode, next.id)
            val secondLoad = loaded.get()
            check(secondLoad in 40..60) { "Unexpected second load $secondLoad" }
            val input = now()
            screen.onActivity { current.value = tail }
            val lastTap = click(tail, last.id)
            val scanStart = now()
            val scanned = requireNotNull(repo.findProductByBarcode(tail))
            val scanEnd = now()
            check(scanned.id == last.id && fixture.isRecoveryHeld == held)
            val changed = scanned.copy(productName = "T20 saved from list")
            val write = now()
            repo.updateProductFromEditor(scanned, changed)
            val saved = now()
            check(db.productDao().getById(last.id)?.productName == changed.productName)
            check(fixture.isRecoveryHeld == held)
            val elapsed = saved - start
            val result = "CATALOG_UI held=$held page2Ns=" + (secondTap - start) +
                " secondLoad=$secondLoad seedNs=" + (ready - begin) + " firstTapNs=" + (firstTap - start) +
                " searchTapNs=" + (lastTap - input) + " exactNs=" + (scanEnd - scanStart) +
                " saveNs=" + (saved - write) + " heldNs=" + elapsed + " loaded=" + firstLoad +
                " priceReads=" + prices.get() + " listCompositions=" + compositions.get() +
                " pssKiB=" + Debug.getPss()
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream", result) })
            check(firstLoad in 20..40) { "Unexpected initial load $firstLoad" }
            check(elapsed < 10_000_000_000L)
            delay((10_000L - elapsed / 1_000_000L).coerceAtLeast(0))
            check(fixture.isRecoveryHeld == held)
        } finally {
            screen.close()
            if (held) fixture.stopHeldRecovery()
            db.close()
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("stream", "T20_NATIVE_ARTIFACT " + root.absolutePath)
            })
        }
    }
}
