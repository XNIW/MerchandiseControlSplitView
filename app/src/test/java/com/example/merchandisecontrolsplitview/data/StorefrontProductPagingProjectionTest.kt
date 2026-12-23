package com.example.merchandisecontrolsplitview.data

import android.content.Context
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StorefrontProductPagingProjectionTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: DefaultInventoryRepository

    @Before
    fun setup() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DefaultInventoryRepository(db)
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `storefront filter pages only matching local product identities`() = runTest {
        val firstId = repository.addProductAndReturnId(product("SF-PAGE-1", "First"))
        val secondId = repository.addProductAndReturnId(product("SF-PAGE-2", "Second"))

        val filtered = repository.getProductsWithDetailsPaged(null, setOf(secondId)).load(refresh())
        val empty = repository.getProductsWithDetailsPaged(null, emptySet()).load(refresh())

        assertEquals(
            listOf(secondId),
            (filtered as PagingSource.LoadResult.Page).data.map { it.product.id }
        )
        assertEquals(emptyList<ProductWithDetails>(), (empty as PagingSource.LoadResult.Page).data)
        check(firstId != secondId)
    }

    @Test
    fun `catalog rows use current price and relations while previous price loads per product`() = runTest {
        val supplierId = db.supplierDao().insert(Supplier(name = "Scoped supplier"))
        val categoryId = db.categoryDao().insert(Category(name = "Scoped category"))
        db.productDao().insert(
            product("CAT-CURRENT", "Current").copy(supplierId = supplierId, categoryId = categoryId)
        )
        val productId = requireNotNull(db.productDao().findByBarcode("CAT-CURRENT")).id
        db.productPriceDao().insertAll(listOf(
            ProductPrice(productId = productId, type = "RETAIL", price = 600.0, effectiveAt = "2026-01-01 00:00:00"),
            ProductPrice(productId = productId, type = "RETAIL", price = 800.0, effectiveAt = "2026-01-02 00:00:00")
        ))

        val page = repository.getCurrentDetailsPaged("Scoped supplier", setOf(productId)).load(refresh())
        val current = (page as PagingSource.LoadResult.Page).data.single()
        assertEquals(productId, current.product.id)
        assertEquals("Scoped supplier", current.supplierName)
        assertEquals("Scoped category", current.categoryName)
        assertEquals(1_000.0, current.currentRetailPrice)
        assertNull(current.prevRetail)
        assertEquals(current, repository.getCurrentProductDetails(productId))
        assertEquals(600.0, repository.observePriceSummaryForProduct(productId).first()?.prevRetail)
        assertEquals(600.0, repository.getProductDetailsById(productId)?.prevRetail)
    }

    @Test
    fun `catalog search finds a product by its alternate name during ordinary use and recovery`() = runTest {
        val alternate = "艾草组合"
        val productId = repository.addProductAndReturnId(
            product("SEARCH-PRIMARY", "Bundle").copy(secondProductName = alternate)
        )
        val unrelatedId = repository.addProductAndReturnId(product("SEARCH-OTHER", "Another bundle"))

        val raw = db.productDao().getAllPaged(alternate).load(refresh()) as PagingSource.LoadResult.Page
        val legacy = repository.getProductsWithDetailsPaged(alternate).load(refresh()) as PagingSource.LoadResult.Page
        val current = repository.getCurrentDetailsPaged(alternate, setOf(productId, unrelatedId))
            .load(refresh()) as PagingSource.LoadResult.Page
        val filteredOut = repository.getProductsWithDetailsPaged(alternate, setOf(unrelatedId))
            .load(refresh()) as PagingSource.LoadResult.Page
        val recovery = db.productDao().getCurrentDetailsPage(alternate, limit = 20, offset = 0)

        assertEquals(listOf(productId), raw.data.map { it.id })
        assertEquals(listOf(productId), legacy.data.map { it.product.id })
        assertEquals(listOf(productId), current.data.map { it.product.id })
        assertEquals(emptyList<ProductWithDetails>(), filteredOut.data)
        assertEquals(listOf(productId), recovery.map { it.product.id })
    }

    @Test
    fun `cloud confirmation reattaches after same scope cutover and rejects another owner`() = runTest {
        db.productDao().insert(product("CAT-ACK", "Acknowledgement"))
        val productId = requireNotNull(db.productDao().findByBarcode("CAT-ACK")).id
        db.productRemoteRefDao().insert(
            ProductRemoteRef(productId = productId, remoteId = "ack-candidate", localChangeRevision = 1)
        )
        val ready = Task126BusinessDataScopeState.ready(task126ActiveOwnerStoreScope("ack-owner", null))
        val tracker = CatalogSyncStateTracker(ready)
        val guarded = DefaultInventoryRepository(db, tracker)
        val results = Channel<Boolean>(Channel.UNLIMITED)
        val observer = backgroundScope.launch {
            guarded.observeProductCloudConfirmed(productId).collect { results.send(it) }
        }
        suspend fun next() = withContext(Dispatchers.IO) { withTimeout(5_000) { results.receive() } }

        assertEquals(false, next())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transition = async {
            tracker.withBusinessDataScopeTransition {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            entered.await()
            assertEquals(false, next())
            db.productRemoteRefDao().updateRemoteApplyState(productId, 1, 1L, "ack-fingerprint", null)
        } finally {
            release.complete(Unit)
        }
        transition.await()
        assertEquals(true, next())

        tracker.updateBusinessDataScopeState(
            Task126BusinessDataScopeState.ready(task126ActiveOwnerStoreScope("foreign-owner", null))
        )
        assertEquals(false, next())
        observer.cancel()
    }

    @Test
    fun localCatalogHasLiteralUnicodeSearchAndBarcodeOrder() = runTest {
        val supplierId = db.supplierDao().insert(Supplier(name = "Terra 876"))
        val categoryId = db.categoryDao().insert(Category(name = "茶具 765"))
        (41 downTo 1).forEach { i ->
            val code = i.toString().padStart(6, '0')
            db.productDao().insert(product(code, if (i == 41) "CAFE\u0301 70%_X" else "Prodotto").copy(
                supplierId = supplierId.takeIf { i == 41 }, categoryId = categoryId.takeIf { i == 41 },
                secondProductName = "青柠".takeIf { i == 41 }, itemNumber = "LOT-99".takeIf { i == 41 }))
        }
        suspend fun first(query: String?): List<String> {
            val page = repository.getCurrentDetailsPaged(query, null).load(refresh()) as PagingSource.LoadResult.Page
            return page.data.map { it.product.barcode }
        }
        assertEquals((1..20).map { it.toString().padStart(6, '0') }, first(null))
        assertEquals((21..40).map { it.toString().padStart(6, '0') },
            db.productDao().getCurrentDetailsPage(null, 20, 20).map { it.product.barcode })
        for (text in listOf("000041", " Café ", "%", "_", "青柠", "lot-99", "876", "茶具", "765")) {
            assertEquals(text, listOf("000041"), first(text))
        }
        assertEquals(emptyList<String>(), first("cafe"))
        assertEquals("000041", db.productDao().findByBarcode("000041")?.barcode)
        assertNull(db.productDao().findByBarcode("41"))
        val source = repository.getCurrentDetailsPaged("Prodotto", null)
        val a = source.load(refresh()) as PagingSource.LoadResult.Page
        val b = source.load(PagingSource.LoadParams.Append(requireNotNull(a.nextKey), 20, false))
            as PagingSource.LoadResult.Page
        assertEquals((1..40).map { it.toString().padStart(6, '0') }, (a.data + b.data).map { it.product.barcode })
        assertNull(b.nextKey)
        val back = source.load(PagingSource.LoadParams.Prepend(requireNotNull(b.prevKey), 20, false))
            as PagingSource.LoadResult.Page
        assertEquals(a.data, back.data)
        val invalidated = CompletableDeferred<Unit>()
        source.registerInvalidatedCallback { invalidated.complete(Unit) }
        db.productDao().insert(product("000042", "\uF900"))
        withContext(Dispatchers.IO) { withTimeout(5_000) { invalidated.await() } }
        assertEquals(listOf("000042"), first("豈"))
        assertEquals(listOf("000042"), first("\uF900"))
        assertEquals(listOf("000041"), first("café"))
        assertEquals(listOf("000041"), first("CAFE\u0301"))
        assertEquals(listOf("000041"), first("TERra"))
    }

    @Test
    fun filteredWindowKeepsLookaheadAndDiscardsOldPositionsBeforeInvalidationDelivery() = runTest {
        val dao = db.productDao()
        val window = QualifiedCatalogWindow()
        val baseline = SyncRecoveryBaseline(generationId = "first", ownerHash = "owner",
            storeScope = "shop", shopId = "shop", deviceId = "device", scopeKind = "kind",
            scopeKey = "scope", checkpointJson = "{}", activatedAtMs = 1L)
        db.syncRecoveryBaselineDao().upsert(baseline)
        dao.insertAll((1..80).reversed().map { product("SKU-" + it.toString().padStart(3, '0'), "Café") })
        suspend fun page(n: Int, filter: String = "café") = db.withTransaction {
            window.read(db, filter, n).map { it.product.barcode }
        }
        assertEquals("SKU-021", page(0).last())
        assertEquals("SKU-021", page(1).first())
        // A commit on the same connection shifts the entire next page,
        // even before the Room invalidation listener gets a chance to run.
        dao.insert(product("SKU-000", "CAFE\u0301"))
        assertEquals("SKU-040", page(2).first())
        assertEquals("SKU-020", page(1).first())
        dao.delete(requireNotNull(dao.findByBarcode("SKU-000")))
        assertEquals("SKU-041", page(2).first())
        assertEquals(emptyList<String>(), page(3, "missing"))
        assertEquals("SKU-061", page(3).first())
        assertEquals("SKU-001", page(0).first())
        db.syncRecoveryBaselineDao().upsert(baseline.copy(generationId = "second"))
        assertEquals("SKU-021", page(1).first())
        assertEquals("SKU-041", page(2, "SKU-").first())
        assertEquals(20, page(3).size)
        assertEquals(emptyList<String>(), page(4))
    }

    private fun refresh() = PagingSource.LoadParams.Refresh<Int>(
        key = null,
        loadSize = 20,
        placeholdersEnabled = false
    )

    private fun product(barcode: String, name: String) = Product(
        barcode = barcode,
        productName = name,
        retailPrice = 1_000.0
    )
}
