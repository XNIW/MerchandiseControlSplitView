package com.example.merchandisecontrolsplitview.data

import android.content.Context
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Repository timings only. The optional larger data sets use the same test and assertions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CatalogDiskTest {
    @Test
    fun firstBindingAndMissingBaselineNeverProveAbsence() = runBlocking {
        val app: Context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = DefaultInventoryRepository(db)
            val shop = Task126OwnerStoreScope("owner", "shop-A", "shop-local")
            assertEquals(CatalogCopy.UNAVAILABLE, repo.catalogCopy(shop))
            db.businessDataScopeBindingDao().upsert(BusinessDataScopeBinding.from(shop, 1))
            assertEquals(CatalogCopy.INITIAL, repo.catalogCopy(shop))
            db.productDao().insertAll(listOf(Product(id = 1, barcode = "000001", productName = "Prova")))
            assertEquals(CatalogCopy.LEGACY, repo.catalogCopy(shop))
            assertEquals(CatalogCopy.UNAVAILABLE, repo.catalogCopy(Task126OwnerStoreScope("other", "shop-A", "shop-local")))
            val page = repo.getCurrentDetailsPaged("Prova", null).load(PagingSource.LoadParams.Refresh(40, 20, false))
            assertEquals("000001", (page as PagingSource.LoadResult.Page).data.single().product.barcode)
        } finally { db.close() }
    }

    @Test
    fun catalogAvailabilityUsesCommittedWalSnapshotDuringBackgroundWriter() = runBlocking {
        val app: Context = RuntimeEnvironment.getApplication()
        val name = "catalog-read-" + UUID.randomUUID()
        val db = Room.databaseBuilder(app, AppDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        try {
            val repo = DefaultInventoryRepository(db)
            val shop = Task126OwnerStoreScope("owner", "shop:a", "local")
            db.businessDataScopeBindingDao().upsert(BusinessDataScopeBinding.from(shop, 1))
            val baseline = SyncRecoveryBaseline(generationId = "g1", ownerHash = shop.ownerHash,
                storeScope = shop.storeId, shopId = "A", deviceId = "device", scopeKind = "shop",
                scopeKey = "scope", checkpointJson = "{}", activatedAtMs = 1)
            db.syncRecoveryBaselineDao().upsert(baseline)
            assertEquals(CatalogCopy.UNAVAILABLE, repo.catalogCopy(shop))
            db.syncEventDeviceStateDao().insert(SyncEventDeviceState(deviceId = "device", createdAtMs = 1))
            assertEquals(CatalogCopy.COMPLETE, repo.catalogCopy(shop))
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val writer = async(Dispatchers.IO) {
                db.withTransaction {
                    db.syncRecoveryBaselineDao().upsert(baseline.copy(deviceId = "other"))
                    entered.complete(Unit)
                    resume.await()
                }
            }
            try {
                withTimeout(5_000) {
                    entered.await()
                    assertEquals(CatalogCopy.COMPLETE, repo.catalogCopy(shop))
                    assertEquals(CatalogCopy.COMPLETE, repo.observeCatalogCopy(shop).first())
                }
            } finally { resume.complete(Unit) }
            writer.await()
            assertEquals(CatalogCopy.UNAVAILABLE, repo.catalogCopy(shop))
            for (invalid in listOf(baseline.copy(shopId = "b"), baseline.copy(ownerHash = "different"),
                baseline.copy(storeScope = "shop:b"))) {
                db.syncRecoveryBaselineDao().upsert(invalid)
                assertEquals(CatalogCopy.UNAVAILABLE, repo.catalogCopy(shop))
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test
    fun diskPagesSearchAndScan() = runBlocking {
        val volumes = if (System.getenv("MOBILE_PARITY_LARGE_BENCHMARK") == "1") {
            listOf(20_000, 40_000)
        } else listOf(1_001)
        for (volume in volumes) measureVolume(volume)
    }

    private fun code(n: Int) = "T20-" + n.toString().padStart(6, '0')

    private suspend fun measureVolume(count: Int) {
        val app: Context = RuntimeEnvironment.getApplication()
        val name = "catalog-test-" + UUID.randomUUID()
        val statements = ConcurrentLinkedQueue<Pair<String, List<Any?>>>()
        val db = Room.databaseBuilder(app, AppDatabase::class.java, name)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, values ->
                if (sql.trimStart().startsWith("SELECT", ignoreCase = true) && "FROM products p" in sql) {
                    statements.add(sql to values.toList())
                }
            }, Executor { it.run() }).allowMainThreadQueries().build()
        try {
            val repo = DefaultInventoryRepository(db)
            val supplier = db.supplierDao().insert(Supplier(name = "Terra"))
            val category = db.categoryDao().insert(Category(name = "茶具"))
            for (start in 1..count step 500) {
                val rows = (start..minOf(count, start + 499)).map { i ->
                    Product(id = i.toLong(), barcode = code(i), productName = "Café $i",
                        supplierId = supplier.takeIf { i == count }, categoryId = category.takeIf { i == count },
                        retailPrice = 10.0, purchasePrice = 5.0)
                }
                db.withTransaction {
                    db.productDao().insertAll(rows)
                    db.productPriceDao().insertAll(rows.flatMap { p ->
                        listOf("PURCHASE", "RETAIL").map { type ->
                            ProductPrice(productId = p.id, type = type, price = if (type == "RETAIL") 10.0 else 5.0,
                                effectiveAt = "2026-01-01 00:00:00", source = "BENCHMARK_SYNTHETIC")
                        }
                    })
                }
            }
            assertEquals(count, db.productDao().count())
            assertEquals(count * 2, db.productPriceDao().countAll())
            assertTrue(app.getDatabasePath(name).isFile)
            assertEquals(count - 1, repo.catalogPosition(null, code(count)))
            assertEquals(980, repo.catalogPosition("T20-000", code(981)))
            assertEquals(0, repo.catalogPosition("T20-000", code(count)))
            for (barcode in listOf("000123", code(count))) {
                val exact = repo.exactCatalogPage(barcode)
                try {
                    val page = exact.load(PagingSource.LoadParams.Refresh(null, 20, false))
                        as PagingSource.LoadResult.Page
                    assertEquals(if (barcode.startsWith("T20-")) listOf(barcode) else emptyList(),
                        page.data.map { it.product.barcode })
                } finally { exact.invalidate() }
            }
            for ((label, term, expected) in listOf(
                Triple("initial", null, 1..40), Triple("broad", "T20-000", 1..999),
                Triple("single", code(count), count..count), Triple("empty", "987654321", IntRange.EMPTY),
                Triple("supplier", "Terra", count..count), Triple("category", "茶具", count..count)
            )) {
                statements.clear()
                val started = System.nanoTime()
                val source = repo.getCurrentDetailsPaged(term, null)
                var params: PagingSource.LoadParams<Int> = PagingSource.LoadParams.Refresh(null, 20, false)
                val found = mutableListOf<String>()
                var first = 0L
                try {
                    do {
                        val page = source.load(params) as PagingSource.LoadResult.Page
                        if (first == 0L) first = System.nanoTime() - started
                        assertTrue(page.data.size <= 20)
                        found.addAll(page.data.map { it.product.barcode })
                        val next = page.nextKey ?: break
                        params = PagingSource.LoadParams.Append(next, 20, false)
                    } while (term != null || found.size < 40)
                } finally {
                    source.invalidate()
                }
                val duration = System.nanoTime() - started
                assertEquals(expected.map(::code), found)
                val plans = statements.distinctBy { it.first }.map { (sql, args) ->
                    db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql", args.toTypedArray()).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }
                    }
                }
                println("CATALOG_DISK products=$count case=$label firstNs=$first totalNs=$duration " +
                    "rows=" + found.size + " sql=" + statements.size + " plans=$plans")
            }
            val start = System.nanoTime()
            val found = repo.findProductByBarcode(code(count))
            println("CATALOG_DISK products=$count case=scan totalNs=" + (System.nanoTime() - start))
            assertEquals(code(count), found?.barcode)
            // Real Room queries on disk. A correct offset-only implementation
            // would return all identifiers too, but repeatedly read the prefix.
            db.syncRecoveryBaselineDao().upsert(SyncRecoveryBaseline(
                generationId = "g1", ownerHash = "owner", storeScope = "shop", shopId = "shop",
                deviceId = "device", scopeKind = "kind", scopeKey = "scope", checkpointJson = "{}", activatedAtMs = 1L))
            val window = QualifiedCatalogWindow()
            suspend fun read(page: Int): List<String> {
                statements.clear()
                return db.withTransaction {
                    window.read(db, "T20-000", page).map { it.product.barcode }
                }
            }
            fun cursors() = statements.filter { "p.barcode >= COALESCE" in it.first }.map { (_, values) ->
                values[values.size - 2] to (values.last() as Number).toInt()
            }
            val all = mutableListOf<String>()
            for (page in 0 until 50) {
                val rows = read(page)
                assertEquals(if (page == 49) 19 else 21, rows.size)
                all.addAll(rows.take(20))
                if (page == 0) assertEquals(listOf(null to 128), cursors())
                else {
                    val queries = cursors()
                    assertEquals(code(20 * page) to 21, queries.first())
                    // The final page may also need to discard SQL prefilter false positives.
                    if (page < 49) assertEquals(1, queries.size)
                }
            }
            assertEquals((1..999).map(::code), all)
            read(0)
            db.productDao().insert(Product(barcode = code(0), productName = "Inserted before cursor"))
            assertEquals(code(20), read(1).first())
            assertEquals(null to 128, cursors().first())
            val second = Room.databaseBuilder(app, AppDatabase::class.java, name)
                .allowMainThreadQueries().build()
            try {
                second.productDao().delete(requireNotNull(second.productDao().findByBarcode(code(0))))
                assertEquals(code(41), read(2).first())
                assertEquals(null to 128, cursors().first())
            } finally { second.close() }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }
}
