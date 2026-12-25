package com.example.merchandisecontrolsplitview.data

import android.content.Context
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.HttpRequest
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.mockk.every
import io.mockk.mockk
import androidx.room.Room
import androidx.room.withTransaction
import com.example.merchandisecontrolsplitview.util.CatalogTextField
import com.example.merchandisecontrolsplitview.util.CatalogTextPolicy
import com.example.merchandisecontrolsplitview.util.CatalogTextValidationException
import com.example.merchandisecontrolsplitview.viewmodel.DateFilter
import java.io.IOException
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultInventoryRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: DefaultInventoryRepository
    private lateinit var shopSyncReader: FakeShopSyncReadRemote
    private val timestampPattern = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    @Before
    fun setup() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        shopSyncReader = FakeShopSyncReadRemote()
        repository = DefaultInventoryRepository(
            db = db,
            shopSyncReadRemoteDataSource = shopSyncReader
        )
    }

    @After
    fun teardown() {
        DefaultInventoryRepositoryTestHooks.afterProductsPersisted = null
        DefaultInventoryRepositoryTestHooks.afterLocalProductWrite = null
        DefaultInventoryRepositoryTestHooks.beforeLocalProductInsert = null
        DefaultInventoryRepositoryTestHooks.localProductMutationNow = null
        db.close()
    }

    @Test
    fun `addProduct persists product and creates initial manual price history`() = runTest {
        val product = Product(
            barcode = "12345678",
            productName = "Product",
            purchasePrice = 10.0,
            retailPrice = 15.0
        )

        repository.addProduct(product)

        val saved = repository.findProductByBarcode(product.barcode)
        assertNotNull(saved)

        val purchaseHistory = repository.getPriceSeries(saved!!.id, "PURCHASE").first()
        val retailHistory = repository.getPriceSeries(saved.id, "RETAIL").first()

        assertEquals(1, purchaseHistory.size)
        assertEquals(1, retailHistory.size)
        assertEquals("MANUAL", purchaseHistory.single().source)
        assertEquals("MANUAL", retailHistory.single().source)
        assertTrue(timestampPattern.matches(purchaseHistory.single().effectiveAt))
        assertTrue(timestampPattern.matches(retailHistory.single().effectiveAt))
    }

    @Test
    fun `addProduct rolls back product history dirty marker and notification on intermediate failure`() =
        runTest {
            var notifications = 0
            repository.onProductCatalogChanged = { notifications++ }
            DefaultInventoryRepositoryTestHooks.afterLocalProductWrite = {
                throw IOException("forced failure after product insert")
            }

            try {
                repository.addProduct(
                    Product(
                        barcode = "ATOMIC-ADD-001",
                        productName = "Atomic add",
                        purchasePrice = 10.0,
                        retailPrice = 15.0,
                    )
                )
                fail("Expected the injected failure")
            } catch (expected: IOException) {
                assertEquals("forced failure after product insert", expected.message)
            }

            assertNull(repository.findProductByBarcode("ATOMIC-ADD-001"))
            assertEquals(0, db.productPriceDao().countAll())
            assertEquals(0, notifications)
        }

    @Test
    fun `updateProduct rolls back entity history dirty marker and notification on intermediate failure`() =
        runTest {
            repository.addProduct(
                Product(
                    barcode = "ATOMIC-UPDATE-001",
                    productName = "Before",
                    purchasePrice = 10.0,
                    retailPrice = 15.0,
                )
            )
            val before = checkNotNull(repository.findProductByBarcode("ATOMIC-UPDATE-001"))
            val historyBefore = repository.getAllPriceHistoryRows()
            val refBefore = checkNotNull(db.productRemoteRefDao().getByProductId(before.id))
            var notifications = 0
            repository.onProductCatalogChanged = { notifications++ }
            DefaultInventoryRepositoryTestHooks.afterLocalProductWrite = {
                throw IOException("forced failure after product update")
            }

            try {
                repository.updateProduct(
                    before.copy(
                        productName = "After",
                        purchasePrice = 20.0,
                        stockQuantity = 3.0,
                    )
                )
                fail("Expected the injected failure")
            } catch (expected: IOException) {
                assertEquals("forced failure after product update", expected.message)
            }

            val afterFailure = checkNotNull(repository.findProductByBarcode("ATOMIC-UPDATE-001"))
            assertEquals("Before", afterFailure.productName)
            assertEquals(10.0, afterFailure.purchasePrice!!, 0.0001)
            assertEquals(before.stockQuantity, afterFailure.stockQuantity)
            assertEquals(historyBefore, repository.getAllPriceHistoryRows())
            assertEquals(refBefore, db.productRemoteRefDao().getByProductId(before.id))
            assertEquals(0, notifications)
        }

    @Test
    fun `rapid manual price updates retain every same second history point`() = runTest {
        val fixedNow = LocalDateTime.parse("2026-08-09 12:00:00", timestampFormatter)
        DefaultInventoryRepositoryTestHooks.localProductMutationNow = { fixedNow }
        repository = DefaultInventoryRepository(
            db = db,
            shopSyncReadRemoteDataSource = shopSyncReader,
        )
        repository.addProduct(
            Product(
                barcode = "RAPID-PRICE-001",
                productName = "Rapid price",
                purchasePrice = 10.0,
            )
        )
        val inserted = checkNotNull(repository.findProductByBarcode("RAPID-PRICE-001"))

        repository.updateProduct(inserted.copy(purchasePrice = 20.0))
        val second = checkNotNull(repository.findProductByBarcode("RAPID-PRICE-001"))
        repository.updateProduct(second.copy(purchasePrice = 30.0))

        val history = repository.getPriceSeries(inserted.id, "PURCHASE").first()
        assertEquals(listOf(30.0, 20.0, 10.0), history.map { it.price })
        assertEquals(
            listOf(
                "2026-08-09 12:00:02",
                "2026-08-09 12:00:01",
                "2026-08-09 12:00:00",
            ),
            history.map { it.effectiveAt },
        )
    }

    @Test
    fun `manual price history remains collision safe beyond sixty same second updates`() = runTest {
        val fixedNow = LocalDateTime.parse("2026-08-09 13:00:00", timestampFormatter)
        DefaultInventoryRepositoryTestHooks.localProductMutationNow = { fixedNow }
        repository = DefaultInventoryRepository(
            db = db,
            shopSyncReadRemoteDataSource = shopSyncReader,
        )
        repository.addProduct(
            Product(
                barcode = "RAPID-PRICE-OVER-60",
                productName = "Rapid price over sixty",
                purchasePrice = 10.0,
            )
        )
        var current = checkNotNull(repository.findProductByBarcode("RAPID-PRICE-OVER-60"))

        repeat(61) { index ->
            current = current.copy(purchasePrice = 11.0 + index)
            repository.updateProduct(current)
        }

        val history = repository.getPriceSeries(current.id, "PURCHASE").first()
        assertEquals(62, history.size)
        assertEquals(62, history.map { it.effectiveAt }.toSet().size)
        assertEquals(71.0, history.first().price, 0.0001)
        assertEquals("2026-08-09 13:01:01", history.first().effectiveAt)
        assertEquals(
            71.0,
            checkNotNull(repository.findProductByBarcode("RAPID-PRICE-OVER-60"))
                .purchasePrice ?: Double.NaN,
            0.0001,
        )
    }

    @Test
    fun `manual product boundary persists canonical text without price history for text only edit`() = runTest {
        repository.addProduct(
            Product(
                barcode = "  TEXT-001  ",
                itemNumber = "  ITEM-001  ",
                productName = "  Caffè\tCasa  ",
                secondProductName = " Línea\nDos ",
                purchasePrice = 10.0,
                retailPrice = 15.0
            )
        )
        val inserted = checkNotNull(repository.findProductByBarcode("TEXT-001"))
        assertEquals("ITEM-001", inserted.itemNumber)
        assertEquals("Caffè Casa", inserted.productName)
        assertEquals("Línea Dos", inserted.secondProductName)
        val historyBefore = repository.getAllPriceHistoryRows()

        repository.updateProduct(inserted.copy(productName = "Caffè\nCasa"))

        val updated = checkNotNull(repository.findProductByBarcode("TEXT-001"))
        assertEquals("Caffè Casa", updated.productName)
        assertEquals(historyBefore, repository.getAllPriceHistoryRows())
    }

    @Test
    fun `manual supplier and category boundaries persist canonical display names`() = runTest {
        val supplier = repository.addSupplier("  Proveedor\nUno\u00a0 ")!!
        val category = repository.addCategory("  Té\tVerde  ")!!

        assertEquals("Proveedor Uno", supplier.name)
        assertEquals("Té Verde", category.name)
        assertEquals("Proveedor Uno", db.supplierDao().getById(supplier.id)?.name)
        assertEquals("Té Verde", db.categoryDao().getById(category.id)?.name)
    }

    @Test
    fun `pending product preflight repairs canonical text before payload without price history`() = runTest {
        db.productDao().insert(
            Product(
                barcode = "  PENDING-001  ",
                itemNumber = " ITEM-001 ",
                productName = "  Café\nCasa\u00a0 ",
                retailPrice = 12.0
            )
        )
        val product = checkNotNull(db.productDao().findByBarcode("  PENDING-001  "))
        val remote = FakeCatalogRemote016()

        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = "00000000-0000-4000-8000-000000000140",
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        val payload = remote.upsertedProducts.flatten().single()
        assertEquals("PENDING-001", payload.barcode)
        assertEquals("ITEM-001", payload.itemNumber)
        assertEquals("Café Casa", payload.productName)
        assertEquals("Café Casa", db.productDao().getById(product.id)?.productName)
        assertTrue(repository.getAllPriceHistoryRows().isEmpty())
    }

    @Test
    fun `remote existing partial patch includes every text field repaired by pre push`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000143"
        val product = seedSyncedProductWithPriceBridge(
            barcode = "PATCH-REPAIR-001",
            itemNumber = "ITEM-REPAIR-001",
            productName = "Remote Product",
            purchasePrice = 10.0,
            retailPrice = 20.0
        )
        val remoteRef = checkNotNull(db.productRemoteRefDao().getByProductId(product.id))
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = remoteRef.remoteId,
                        ownerUserId = owner,
                        barcode = product.barcode,
                        itemNumber = product.itemNumber,
                        productName = product.productName,
                        purchasePrice = product.purchasePrice,
                        retailPrice = product.retailPrice
                    )
                )
            )
        )

        repository.updateProduct(product.copy(retailPrice = 25.0))
        db.openHelper.writableDatabase.execSQL(
            "UPDATE products SET productName = ? WHERE id = ?",
            arrayOf<Any>("  Repaired\nProduct  ", product.id)
        )
        assertEquals(
            "retailprice",
            db.productRemoteRefDao().getByProductId(product.id)?.localChangedFields
        )

        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        assertTrue(remote.upsertedProducts.isEmpty())
        val patch = remote.patchedProducts.single().patch
        assertEquals(setOf("productname", "retailprice"), patch.changedFields)
        assertEquals("Repaired Product", patch.productName)
        assertEquals(25.0, patch.retailPrice!!, 0.0001)
        assertEquals("Repaired Product", db.productDao().getById(product.id)?.productName)
        val syncedRef = checkNotNull(db.productRemoteRefDao().getByProductId(product.id))
        assertEquals(syncedRef.localChangeRevision, syncedRef.lastSyncedLocalRevision)
        assertNull(syncedRef.localChangedFields)
    }

    @Test
    fun `apply import collision preflight rolls back before any product write`() = runTest {
        val result = repository.applyImport(
            importRequest(
                newProducts = listOf(
                    Product(
                        barcode = " APPLY-COLLISION ",
                        itemNumber = "ITEM-1",
                        productName = "First",
                        retailPrice = 10.0
                    ),
                    Product(
                        barcode = "APPLY-COLLISION",
                        itemNumber = "ITEM-2",
                        productName = "Second",
                        retailPrice = 12.0
                    )
                )
            )
        )

        assertTrue(result is ImportApplyResult.Failure)
        val failure = (result as ImportApplyResult.Failure).cause
        assertTrue(failure is CatalogTextValidationException)
        failure as CatalogTextValidationException
        assertEquals(CatalogTextField.BARCODE, failure.rejection.field)
        assertEquals(
            CatalogTextPolicy.RejectionReason.IDENTITY_COLLISION_AFTER_TRIM,
            failure.rejection.reason
        )
        assertTrue(db.productDao().getAll().isEmpty())
        assertTrue(db.supplierDao().getAll().isEmpty())
        assertTrue(db.categoryDao().getAll().isEmpty())
    }

    @Test
    fun `remote clean pull canonicalizes display text and remains a sync no op on retry`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000141"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = "00000000-0000-4000-8000-000000000142",
                        ownerUserId = owner,
                        barcode = "REMOTE-001",
                        itemNumber = " ITEM-REMOTE ",
                        productName = "  Té\nVerde\u00a0 ",
                        retailPrice = 20.0
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016(configured = false)

        repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()
        val saved = checkNotNull(repository.findProductByBarcode("REMOTE-001"))
        assertEquals("ITEM-REMOTE", saved.itemNumber)
        assertEquals("Té Verde", saved.productName)
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())

        val retry = repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()
        assertEquals(0, retry.pushedProducts)
        assertEquals("Té Verde", repository.findProductByBarcode("REMOTE-001")?.productName)
        assertTrue(repository.getAllPriceHistoryRows().isEmpty())
    }

    @Test
    fun `remote pull rejects strict identity controls without partial product write`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000143"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = "00000000-0000-4000-8000-000000000144",
                        ownerUserId = owner,
                        barcode = "REMOTE\nINVALID",
                        productName = "Valid display",
                        retailPrice = 20.0
                    )
                )
            )
        )

        val outcome = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            owner
        )

        assertTrue(outcome.isFailure)
        assertEquals(0, db.productDao().count())
        assertTrue(repository.getAllPriceHistoryRows().isEmpty())
    }

    @Test
    fun `shop context reset clears business cache and remote bridges`() = runTest {
        val supplierId = db.supplierDao().insert(Supplier(name = "Scope Supplier"))
        val categoryId = db.categoryDao().insert(Category(name = "Scope Category"))
        db.productDao().insert(
            Product(
                barcode = "scope-product",
                productName = "Scope Product",
                supplierId = supplierId,
                categoryId = categoryId,
                purchasePrice = 10.0,
                retailPrice = 15.0
            )
        )
        val product = db.productDao().findByBarcode("scope-product")!!
        val priceId = db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "PURCHASE",
                price = 10.0,
                effectiveAt = "2026-06-22 10:00:00",
                source = "MANUAL"
            )
        )
        val historyUid = db.historyEntryDao().insert(
            HistoryEntry(
                id = "scope-session",
                timestamp = "2026-06-22 10:00:00",
                data = listOf(listOf("barcode", "qty")),
                editable = listOf(listOf("scope-product", "1")),
                complete = listOf(true)
            )
        )
        db.supplierRemoteRefDao().insert(
            SupplierRemoteRef(supplierId = supplierId, remoteId = "00000000-0000-4000-8000-000000001001")
        )
        db.categoryRemoteRefDao().insert(
            CategoryRemoteRef(categoryId = categoryId, remoteId = "00000000-0000-4000-8000-000000001002")
        )
        db.productRemoteRefDao().insert(
            ProductRemoteRef(productId = product.id, remoteId = "00000000-0000-4000-8000-000000001003")
        )
        db.productPriceRemoteRefDao().insert(
            ProductPriceRemoteRef(productPriceId = priceId, remoteId = "00000000-0000-4000-8000-000000001004")
        )
        db.historyEntryRemoteRefDao().insert(
            HistoryEntryRemoteRef(historyEntryUid = historyUid, remoteId = "00000000-0000-4000-8000-000000001005")
        )
        db.pendingCatalogTombstoneDao().insert(
            PendingCatalogTombstone(
                entityType = PendingCatalogTombstoneEntityTypes.PRODUCT,
                remoteId = "00000000-0000-4000-8000-000000001006",
                enqueuedAtMs = 1L
            )
        )

        repository.resetBusinessDataForShopContextChange()

        assertEquals(0, db.productDao().count())
        assertEquals(0, db.supplierDao().count())
        assertEquals(0, db.categoryDao().count())
        assertEquals(0, db.productPriceDao().countAll())
        assertEquals(0, db.historyEntryDao().countUserVisible())
        assertEquals(0, db.supplierRemoteRefDao().countRows())
        assertEquals(0, db.categoryRemoteRefDao().countRows())
        assertEquals(0, db.productRemoteRefDao().countRows())
        assertNull(db.productPriceRemoteRefDao().getByRemoteId("00000000-0000-4000-8000-000000001004"))
        assertNull(db.historyEntryRemoteRefDao().getByRemoteId("00000000-0000-4000-8000-000000001005"))
        assertEquals(0, db.pendingCatalogTombstoneDao().count())
    }

    @Test
    fun `local database snapshot counts only selected shop outbox scope`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000731"
        val dao = db.syncEventOutboxDao()
        dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "shop-a-event",
                createdAtMs = 1L,
                attemptCount = 0,
                storeScope = "shop:shop-a"
            )
        )
        dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "shop-b-event",
                createdAtMs = 2L,
                attemptCount = 0,
                storeScope = "shop:shop-b"
            )
        )

        val snapshot = repository.getLocalDatabaseStatusSnapshot(
            ownerUserId = owner,
            selectedShop = SelectedShop(
                shopId = "shop-a",
                code = "SHOP-A",
                name = "Shop A",
                role = "shop_owner",
                status = "active",
                canWrite = true
            )
        )

        assertEquals(1, snapshot.syncEventOutboxPending)
        assertEquals(1, snapshot.pendingLocalChanges)
    }

    @Test
    fun `135 backfill cleanup removes only cloud-linked generated price rows`() = runTest {
        val now = LocalDateTime.now().format(timestampFormatter)
        db.productDao().insert(
            Product(
                barcode = "task135-cloud-linked",
                productName = "TASK135 cloud linked",
                purchasePrice = 44.1,
                retailPrice = 55.2
            )
        )
        db.productDao().insert(
            Product(
                barcode = "task135-local-only",
                productName = "TASK135 local only",
                purchasePrice = 11.0,
                retailPrice = 22.0
            )
        )
        val cloudProduct = db.productDao().findByBarcode("task135-cloud-linked")!!
        val localProduct = db.productDao().findByBarcode("task135-local-only")!!
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = cloudProduct.id,
                remoteId = "00000000-0000-4000-8000-000000013501"
            )
        )
        val cloudGenerated = db.productPriceDao().insert(
            ProductPrice(
                productId = cloudProduct.id,
                type = "PURCHASE",
                price = 44.1,
                effectiveAt = now,
                source = "BACKFILL_CURR",
                createdAt = now
            )
        )
        val cloudManual = db.productPriceDao().insert(
            ProductPrice(
                productId = cloudProduct.id,
                type = "RETAIL",
                price = 55.2,
                effectiveAt = "$now manual",
                source = "MANUAL",
                createdAt = now
            )
        )
        val localGenerated = db.productPriceDao().insert(
            ProductPrice(
                productId = localProduct.id,
                type = "PURCHASE",
                price = 11.0,
                effectiveAt = now,
                source = "BACKFILL_CURR",
                createdAt = now
            )
        )

        assertEquals(1, db.productPriceDao().deleteCloudLinkedBackfillRowsWithoutRemoteRef())

        val remainingIds = db.productPriceDao()
            .getForProducts(listOf(cloudProduct.id, localProduct.id))
            .map { it.id }
            .toSet()
        assertFalse(remainingIds.contains(cloudGenerated))
        assertTrue(remainingIds.contains(cloudManual))
        assertTrue(remainingIds.contains(localGenerated))
    }

    @Test
    fun `updateProduct appends only changed manual price history`() = runTest {
        repository.addProduct(
            Product(
                barcode = "87654321",
                productName = "Original",
                purchasePrice = 5.0,
                retailPrice = 8.0
            )
        )
        val saved = repository.findProductByBarcode("87654321")!!

        Thread.sleep(2_100)

        repository.updateProduct(
            saved.copy(
                productName = "Updated",
                purchasePrice = 6.5,
                retailPrice = 8.0
            )
        )

        val reloaded = repository.findProductByBarcode("87654321")
        val purchaseHistory = repository.getPriceSeries(saved.id, "PURCHASE").first()
        val retailHistory = repository.getPriceSeries(saved.id, "RETAIL").first()

        assertEquals("Updated", reloaded?.productName)
        assertEquals(2, purchaseHistory.size)
        assertEquals(1, retailHistory.size)
        assertEquals(listOf(6.5, 5.0), purchaseHistory.map { it.price })
        assertTrue(purchaseHistory.all { it.source == "MANUAL" })
    }

    @Test
    fun `updateCurrentPriceFromHistory updates current price and appends manual history`() = runTest {
        repository.addProduct(
            Product(
                barcode = "history-current",
                productName = "History current",
                purchasePrice = 10.0,
                retailPrice = 15.0
            )
        )
        val saved = repository.findProductByBarcode("history-current")!!

        val updated = repository.updateCurrentPriceFromHistory(
            productId = saved.id,
            type = "PURCHASE",
            price = 12.5,
            at = "2099-01-01 10:00:00",
            source = "MANUAL"
        )

        assertEquals(12.5, updated?.purchasePrice ?: -1.0, 0.0)
        assertEquals(12.5, repository.findProductByBarcode("history-current")?.purchasePrice ?: -1.0, 0.0)

        val purchaseHistory = repository.getPriceSeries(saved.id, "PURCHASE").first()
        assertEquals(listOf(12.5, 10.0), purchaseHistory.map { it.price })
        assertEquals("2099-01-01 10:00:00", purchaseHistory.first().effectiveAt)
        assertEquals("MANUAL", purchaseHistory.first().source)
    }

    @Test
    fun `updateCurrentPriceFromHistory keeps same current price but adds a distinct history row`() = runTest {
        repository.addProduct(
            Product(
                barcode = "history-same-price",
                productName = "History same price",
                purchasePrice = 10.0,
                retailPrice = 15.0
            )
        )
        val saved = repository.findProductByBarcode("history-same-price")!!

        repository.updateCurrentPriceFromHistory(
            productId = saved.id,
            type = "RETAIL",
            price = 20.0,
            at = "2099-01-01 11:00:00",
            source = "MANUAL"
        )
        repository.updateCurrentPriceFromHistory(
            productId = saved.id,
            type = "RETAIL",
            price = 20.0,
            at = "2099-01-01 11:00:00",
            source = "MANUAL"
        )

        val retailHistory = repository.getPriceSeries(saved.id, "RETAIL").first()
        assertEquals(listOf(20.0, 20.0, 15.0), retailHistory.map { it.price })
        assertEquals("2099-01-01 11:00:01", retailHistory[0].effectiveAt)
        assertEquals("2099-01-01 11:00:00", retailHistory[1].effectiveAt)
        assertEquals(20.0, repository.findProductByBarcode("history-same-price")?.retailPrice ?: -1.0, 0.0)
    }

    @Test
    fun `updateProduct then getProductDetailsById returns current and previous prices`() = runTest {
        repository.addProduct(
            Product(
                barcode = "87654322",
                productName = "Original",
                purchasePrice = 10.0,
                retailPrice = 15.0
            )
        )
        val saved = repository.findProductByBarcode("87654322")!!

        Thread.sleep(2_100)

        repository.updateProduct(
            saved.copy(
                productName = "Updated",
                purchasePrice = 12.0,
                retailPrice = 18.0
            )
        )

        val details = repository.getProductDetailsById(saved.id)

        assertNotNull(details)
        assertEquals("Updated", details!!.product.productName)
        assertEquals(12.0, details.product.purchasePrice ?: -1.0, 0.0)
        assertEquals(18.0, details.product.retailPrice ?: -1.0, 0.0)
        assertEquals(12.0, details.currentPurchasePrice ?: -1.0, 0.0)
        assertEquals(18.0, details.currentRetailPrice ?: -1.0, 0.0)
        assertEquals(12.0, details.lastPurchase ?: -1.0, 0.0)
        assertEquals(10.0, details.prevPurchase ?: -1.0, 0.0)
        assertEquals(18.0, details.lastRetail ?: -1.0, 0.0)
        assertEquals(15.0, details.prevRetail ?: -1.0, 0.0)
    }

    @Test
    fun `applyImport persists new and updated products with prev and current import prices`() = runTest {
        repository.addProduct(
            Product(
                barcode = "11112222",
                productName = "Existing",
                purchasePrice = 2.0,
                retailPrice = 3.0
            )
        )
        val existing = repository.findProductByBarcode("11112222")!!

        Thread.sleep(1_100)

        val newProduct = Product(
            barcode = "33334444",
            productName = "Imported New",
            purchasePrice = 4.0,
            retailPrice = 6.0,
            oldPurchasePrice = 3.5,
            oldRetailPrice = 5.5
        )
        val updatedProduct = existing.copy(
            productName = "Imported Updated",
            purchasePrice = 2.5,
            retailPrice = 3.5,
            oldPurchasePrice = 1.8,
            oldRetailPrice = 2.8
        )

        val result = repository.applyImport(
            importRequest(
                newProducts = listOf(newProduct),
                updatedProducts = listOf(ProductUpdate(existing, updatedProduct, changedFields = emptyList()))
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val importedNew = repository.findProductByBarcode("33334444")!!
        val importedUpdated = repository.findProductByBarcode("11112222")!!
        val newPurchaseHistory = repository.getPriceSeries(importedNew.id, "PURCHASE").first()
        val importRows = repository.getAllPriceHistoryRows()

        assertEquals("Imported Updated", importedUpdated.productName)
        assertEquals(setOf("IMPORT_PREV", "IMPORT"), newPurchaseHistory.mapNotNull { it.source }.toSet())
        val prevEvent = newPurchaseHistory.first { it.source == "IMPORT_PREV" }
        val currentEvent = newPurchaseHistory.first { it.source == "IMPORT" }
        assertTrue(
            LocalDateTime.parse(prevEvent.effectiveAt, timestampFormatter) <=
                LocalDateTime.parse(currentEvent.effectiveAt, timestampFormatter)
        )
        assertTrue(importRows.any { it.barcode == "33334444" && it.source == "IMPORT_PREV" })
        assertTrue(importRows.any { it.barcode == "33334444" && it.source == "IMPORT" })
    }

    @Test
    fun `applyImport resolves deferred relations and includes pending price history in one apply`() = runTest {
        val result = repository.applyImport(
            importRequest(
                newProducts = listOf(
                    Product(
                        barcode = "22223333",
                        productName = "Deferred Product",
                        purchasePrice = 4.0,
                        retailPrice = 6.0,
                        supplierId = -1L,
                        categoryId = -2L
                    )
                ),
                pendingTempSuppliers = mapOf(-1L to "Deferred Supplier"),
                pendingTempCategories = mapOf(-2L to "Deferred Category"),
                pendingPriceHistory = listOf(
                    ImportPriceHistoryEntry(
                        barcode = "22223333",
                        type = "PURCHASE",
                        timestamp = "2026-04-03 10:00:00",
                        price = 4.2,
                        source = "IMPORT_SHEET"
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val imported = repository.findProductByBarcode("22223333")!!
        val supplier = repository.getSupplierById(imported.supplierId!!)
        val category = repository.getCategoryById(imported.categoryId!!)
        val priceHistoryRows = repository.getAllPriceHistoryRows()

        assertEquals("Deferred Supplier", supplier?.name)
        assertEquals("Deferred Category", category?.name)
        assertTrue(
            priceHistoryRows.any {
                it.barcode == "22223333" &&
                    it.timestamp == "2026-04-03 10:00:00" &&
                    it.source == "IMPORT_SHEET"
            }
        )
    }

    @Test
    fun `034 applyImport marks imported catalog dirty and exposes price history as pending cloud work`() = runTest {
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                newProducts = listOf(
                    Product(
                        barcode = "034-import-cloud",
                        productName = "Import Pending Cloud 034",
                        purchasePrice = 4.0,
                        retailPrice = 6.0,
                        supplierId = -1L,
                        categoryId = -2L
                    )
                ),
                pendingTempSuppliers = mapOf(-1L to "Import Supplier 034"),
                pendingTempCategories = mapOf(-2L to "Import Category 034"),
                pendingPriceHistory = listOf(
                    ImportPriceHistoryEntry(
                        barcode = "034-import-cloud",
                        type = "PURCHASE",
                        timestamp = "2026-04-20 10:34:00",
                        price = 4.25,
                        source = null
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val imported = repository.findProductByBarcode("034-import-cloud")!!
        val supplierRef = db.supplierRemoteRefDao().getBySupplierId(imported.supplierId!!)
        val categoryRef = db.categoryRemoteRefDao().getByCategoryId(imported.categoryId!!)
        val productRef = db.productRemoteRefDao().getByProductId(imported.id)
        val pushRows = db.productPriceDao().getAllForCloudPush()
        val breakdown = repository.getCatalogCloudPendingBreakdown()

        assertNotNull(supplierRef)
        assertNotNull(categoryRef)
        assertNotNull(productRef)
        assertEquals(0, breakdown.pendingCatalogTombstones)
        assertEquals(3, breakdown.productPricesPendingPriceBridge)
        assertEquals(0, breakdown.productPricesBlockedWithoutProductRemote)
        assertEquals(0, breakdown.suppliersMissingRemoteRef)
        assertEquals(0, breakdown.categoriesMissingRemoteRef)
        assertEquals(0, breakdown.productsMissingRemoteRef)
        assertTrue(breakdown.hasTombstoneOrPriceRelatedPending)
        assertFalse(breakdown.hasCatalogBridgeGaps)
        assertTrue(breakdown.hasAnyPendingBreakdown)
        assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
        assertEquals(3, pushRows.size)
        assertTrue(pushRows.all { it.productId == imported.id })
        assertTrue(pushRows.any { it.source == "IMPORT_SHEET" && it.effectiveAt == "2026-04-20 10:34:00" })
        assertEquals(listOf(imported.id), changedProductIds)
    }

    @Test
    fun `067 full import with identical bridged price history does not dirty the catalog`() = runTest {
        val products = (0 until 10).map { index ->
            seedSyncedProductWithPriceBridge(
                barcode = "067-identical-${index.toString().padStart(2, '0')}",
                productName = "Identical Product $index",
                purchasePrice = 10.0 + index,
                retailPrice = 20.0 + index
            )
        }
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertTrue(changedProductIds.isEmpty())
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
        products.forEach { product ->
            val ref = db.productRemoteRefDao().getByProductId(product.id)!!
            assertEquals(0, ref.localChangeRevision)
            assertEquals(0, ref.lastSyncedLocalRevision)
        }
    }

    @Test
    fun `068 semantic text differences do not dirty product or prices`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-semantic-noop",
            itemNumber = "ITEM-068",
            productName = "Semantic Product",
            secondProductName = "Secondary Name",
            purchasePrice = 12.0,
            retailPrice = 18.0,
            stockQuantity = 4.0
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(
                            itemNumber = " item-068 ",
                            productName = " semantic product ",
                            secondProductName = " secondary name "
                        ),
                        changedFields = listOf(1, 2, 3)
                    )
                ),
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertTrue(changedProductIds.isEmpty())
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
        assertEquals(0, db.productRemoteRefDao().getByProductId(product.id)!!.localChangeRevision)
    }

    @Test
    fun `068 existing price history rows with bridges are not marked dirty again`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-price-noop",
            productName = "Price Noop Product",
            purchasePrice = 21.0,
            retailPrice = 31.0
        )
        val existingRows = currentPriceHistoryAsImportRows()
            .filter { it.barcode == product.barcode }
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(pendingPriceHistory = existingRows)
        )

        assertEquals(ImportApplyResult.Success, result)
        assertTrue(changedProductIds.isEmpty())
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
        assertEquals(0, db.productRemoteRefDao().getByProductId(product.id)!!.localChangeRevision)
    }

    @Test
    fun `067 full import with few modified products marks only changed products dirty`() = runTest {
        val products = (0 until 10).map { index ->
            seedSyncedProductWithPriceBridge(
                barcode = "067-delta-${index.toString().padStart(2, '0')}",
                productName = "Delta Product $index",
                purchasePrice = 30.0 + index,
                retailPrice = 40.0 + index
            )
        }
        val changedTargets = listOf(products[2], products[7])
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = changedTargets.map { product ->
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(productName = "${product.productName} Updated"),
                        changedFields = emptyList()
                    )
                },
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(changedTargets.map { it.id }.toSet(), changedProductIds.toSet())
        assertEquals(
            changedTargets.map { it.id }.toSet(),
            db.productDao().getCatalogPushCandidates().map { it.product.id }.toSet()
        )
        products.filterNot { it in changedTargets }.forEach { product ->
            assertEquals(0, db.productRemoteRefDao().getByProductId(product.id)!!.localChangeRevision)
        }
    }

    @Test
    fun `067 full import with only a new price event does not dirty product fields`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "067-price-only",
            productName = "Price Only Product",
            purchasePrice = 11.0,
            retailPrice = 22.0
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                pendingPriceHistory = listOf(
                    ImportPriceHistoryEntry(
                        barcode = product.barcode,
                        type = "PURCHASE",
                        timestamp = "2026-04-27 12:30:00",
                        price = 12.5,
                        source = "IMPORT_SHEET"
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(product.id), changedProductIds)
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
        assertEquals(0, db.productRemoteRefDao().getByProductId(product.id)!!.localChangeRevision)
        assertEquals(1, db.productPriceDao().getAllForCloudPush().size)

        val priceRemote = RecordingPriceRemote016()
        val push = repository.pushDirtyCatalogDeltaToRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = priceRemote,
            ownerUserId = "00000000-0000-4000-8000-000000000671",
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(push.isSuccess)
        assertEquals(0, push.getOrThrow().pushedProducts)
        assertEquals(1, push.getOrThrow().pushedProductPrices)
        assertEquals(1, priceRemote.upsertBatches.flatten().size)
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
    }

    @Test
    fun `067 price-only import creates conservative product ref when bridge is missing`() = runTest {
        db.productDao().insert(
            Product(
                barcode = "067-price-missing-ref",
                productName = "Price Missing Ref Product",
                purchasePrice = 9.0,
                retailPrice = 19.0,
                stockQuantity = 3.0
            )
        )
        val product = repository.findProductByBarcode("067-price-missing-ref")!!
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                pendingPriceHistory = listOf(
                    ImportPriceHistoryEntry(
                        barcode = product.barcode,
                        type = "RETAIL",
                        timestamp = "2026-04-27 12:45:00",
                        price = 21.0,
                        source = "IMPORT_SHEET"
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(product.id), changedProductIds)
        assertNotNull(db.productRemoteRefDao().getByProductId(product.id))
        assertEquals(listOf(product.id), db.productDao().getCatalogPushCandidates().map { it.product.id })
        assertEquals(1, db.productPriceDao().getAllForCloudPush().size)

        val catalogRemote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val push = repository.pushDirtyCatalogDeltaToRemote(
            remote = catalogRemote,
            priceRemote = priceRemote,
            ownerUserId = "00000000-0000-4000-8000-000000000672",
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(push.isSuccess)
        assertEquals(1, push.getOrThrow().pushedProducts)
        assertEquals(1, push.getOrThrow().pushedProductPrices)
        assertEquals(product.barcode, catalogRemote.upsertedProducts.flatten().single().barcode)
        assertEquals(1, priceRemote.upsertBatches.flatten().size)
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
    }

    @Test
    fun `067 supplier and category equivalent after temp resolution do not dirty product`() = runTest {
        val supplierId = db.supplierDao().insert(Supplier(name = "Equivalent Supplier"))
        val categoryId = db.categoryDao().insert(Category(name = "Equivalent Category"))
        val product = seedSyncedProductWithPriceBridge(
            barcode = "067-equivalent-relations",
            productName = "Equivalent Relations Product",
            purchasePrice = 15.0,
            retailPrice = 25.0,
            supplierId = supplierId,
            categoryId = categoryId
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(supplierId = -1L, categoryId = -2L),
                        changedFields = emptyList()
                    )
                ),
                pendingTempSuppliers = mapOf(-1L to " equivalent supplier "),
                pendingTempCategories = mapOf(-2L to "Equivalent Category")
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertTrue(changedProductIds.isEmpty())
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
        assertEquals(0, db.productRemoteRefDao().getByProductId(product.id)!!.localChangeRevision)
    }

    @Test
    fun `068 equivalent relation ids are preserved when another product field changes`() = runTest {
        val originalSupplierId = db.supplierDao().insert(Supplier(name = "Café Supplier"))
        val duplicateSupplierId = db.supplierDao().insert(Supplier(name = " cafe supplier "))
        val originalCategoryId = db.categoryDao().insert(Category(name = "Bebidas"))
        val duplicateCategoryId = db.categoryDao().insert(Category(name = " bebidas "))
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-relation-preserve",
            productName = "Relation Preserve Product",
            purchasePrice = 15.0,
            retailPrice = 25.0,
            supplierId = originalSupplierId,
            categoryId = originalCategoryId,
            stockQuantity = 2.0
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(
                            supplierId = duplicateSupplierId,
                            categoryId = duplicateCategoryId,
                            stockQuantity = 3.0
                        ),
                        changedFields = emptyList()
                    )
                ),
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val reloaded = repository.findProductByBarcode(product.barcode)!!
        assertEquals(originalSupplierId, reloaded.supplierId)
        assertEquals(originalCategoryId, reloaded.categoryId)
        assertEquals(3.0, reloaded.stockQuantity ?: -1.0, 0.0001)
        assertEquals(listOf(product.id), changedProductIds)
        assertEquals(listOf(product.id), db.productDao().getCatalogPushCandidates().map { it.product.id })
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
    }

    @Test
    fun `068 real relation name change dirties only the target product`() = runTest {
        val oldSupplierId = db.supplierDao().insert(Supplier(name = "Old Supplier 068"))
        val newSupplierId = db.supplierDao().insert(Supplier(name = "New Supplier 068"))
        val oldCategoryId = db.categoryDao().insert(Category(name = "Old Category 068"))
        val newCategoryId = db.categoryDao().insert(Category(name = "New Category 068"))
        val target = seedSyncedProductWithPriceBridge(
            barcode = "068-real-relation-target",
            productName = "Real Relation Target",
            purchasePrice = 15.0,
            retailPrice = 25.0,
            supplierId = oldSupplierId,
            categoryId = oldCategoryId
        )
        val other = seedSyncedProductWithPriceBridge(
            barcode = "068-real-relation-other",
            productName = "Real Relation Other",
            purchasePrice = 16.0,
            retailPrice = 26.0,
            supplierId = oldSupplierId,
            categoryId = oldCategoryId
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = target,
                        newProduct = target.copy(
                            supplierId = newSupplierId,
                            categoryId = newCategoryId
                        ),
                        changedFields = emptyList()
                    )
                ),
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val reloadedTarget = repository.findProductByBarcode(target.barcode)!!
        val reloadedOther = repository.findProductByBarcode(other.barcode)!!
        assertEquals(newSupplierId, reloadedTarget.supplierId)
        assertEquals(newCategoryId, reloadedTarget.categoryId)
        assertEquals(oldSupplierId, reloadedOther.supplierId)
        assertEquals(oldCategoryId, reloadedOther.categoryId)
        assertEquals(listOf(target.id), changedProductIds)
        assertEquals(listOf(target.id), db.productDao().getCatalogPushCandidates().map { it.product.id })
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
        assertEquals(0, db.productRemoteRefDao().getByProductId(other.id)!!.localChangeRevision)
    }

    @Test
    fun `068 supplier-only product update dirties product but not prices`() = runTest {
        val oldSupplierId = db.supplierDao().insert(Supplier(name = "Supplier Old 068"))
        val newSupplierId = db.supplierDao().insert(Supplier(name = "Supplier New 068"))
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-supplier-only",
            productName = "Supplier Only Product",
            purchasePrice = 10.0,
            retailPrice = 20.0,
            supplierId = oldSupplierId
        )

        assertProductOnlyImportDoesNotDirtyPrices(
            oldProduct = product,
            newProduct = product.copy(supplierId = newSupplierId)
        )
    }

    @Test
    fun `068 category-only product update dirties product but not prices`() = runTest {
        val oldCategoryId = db.categoryDao().insert(Category(name = "Category Old 068"))
        val newCategoryId = db.categoryDao().insert(Category(name = "Category New 068"))
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-category-only",
            productName = "Category Only Product",
            purchasePrice = 11.0,
            retailPrice = 21.0,
            categoryId = oldCategoryId
        )

        assertProductOnlyImportDoesNotDirtyPrices(
            oldProduct = product,
            newProduct = product.copy(categoryId = newCategoryId)
        )
    }

    @Test
    fun `068 stock-only product update dirties product but not prices`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-stock-only",
            productName = "Stock Only Product",
            purchasePrice = 12.0,
            retailPrice = 22.0,
            stockQuantity = 4.0
        )

        assertProductOnlyImportDoesNotDirtyPrices(
            oldProduct = product,
            newProduct = product.copy(stockQuantity = 9.0)
        )
    }

    @Test
    fun `068 productName-only product update dirties product but not prices`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-name-only",
            productName = "Name Only Product",
            purchasePrice = 13.0,
            retailPrice = 23.0
        )

        assertProductOnlyImportDoesNotDirtyPrices(
            oldProduct = product,
            newProduct = product.copy(productName = "Name Only Product Updated")
        )
    }

    @Test
    fun `134 product name update pushes patch only and preserves remote prices`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001341"
        val product = seedSyncedProductWithPriceBridge(
            barcode = "134-patch-name-only",
            productName = "Remote Name 134",
            purchasePrice = 13.0,
            retailPrice = 23.0
        )
        val remoteId = db.productRemoteRefDao().getByProductId(product.id)!!.remoteId
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = remoteId,
                        ownerUserId = owner,
                        barcode = product.barcode,
                        productName = "Remote Name 134",
                        purchasePrice = 99.0,
                        retailPrice = 199.0
                    )
                )
            )
        )

        repository.updateProduct(product.copy(productName = "Local Name 134"))

        val dirtyRef = db.productRemoteRefDao().getByProductId(product.id)!!
        assertEquals("productname", dirtyRef.localChangedFields)

        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        assertTrue(remote.upsertedProducts.isEmpty())
        val patchCall = remote.patchedProducts.single()
        assertEquals(remoteId, patchCall.id)
        assertEquals(owner, patchCall.ownerUserId)
        assertEquals(setOf("productname"), patchCall.patch.changedFields)
        assertEquals("Local Name 134", patchCall.patch.productName)
        assertFalse(patchCall.patch.includes("purchaseprice"))
        assertFalse(patchCall.patch.includes("retailprice"))

        val remoteProduct = remote.fetchCatalog().getOrThrow().products.single()
        assertEquals("Local Name 134", remoteProduct.productName)
        assertEquals(99.0, remoteProduct.purchasePrice!!, 0.0001)
        assertEquals(199.0, remoteProduct.retailPrice!!, 0.0001)
        val syncedRef = db.productRemoteRefDao().getByProductId(product.id)!!
        assertNull(syncedRef.localChangedFields)
        assertEquals(dirtyRef.localChangeRevision, syncedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `068 purchasePrice update dirties only purchase price rows`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-purchase-price-delta",
            productName = "Purchase Delta Product",
            purchasePrice = 14.0,
            retailPrice = 24.0
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(purchasePrice = 15.5),
                        changedFields = emptyList()
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(product.id), changedProductIds)
        assertEquals(listOf(product.id), db.productDao().getCatalogPushCandidates().map { it.product.id })
        val pricePushRows = db.productPriceDao().getAllForCloudPush()
        assertEquals(listOf("PURCHASE"), pricePushRows.map { it.type })
        assertEquals(15.5, pricePushRows.single().price, 0.0001)
    }

    @Test
    fun `068 retailPrice update dirties only retail price rows`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-retail-price-delta",
            productName = "Retail Delta Product",
            purchasePrice = 15.0,
            retailPrice = 25.0
        )
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = product,
                        newProduct = product.copy(retailPrice = 27.5),
                        changedFields = emptyList()
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(product.id), changedProductIds)
        assertEquals(listOf(product.id), db.productDao().getCatalogPushCandidates().map { it.product.id })
        val pricePushRows = db.productPriceDao().getAllForCloudPush()
        assertEquals(listOf("RETAIL"), pricePushRows.map { it.type })
        assertEquals(27.5, pricePushRows.single().price, 0.0001)
    }

    @Test
    fun `067 medium full import price sheet does not scale dirty set with total rows`() = runTest {
        val products = (0 until 500).map { index ->
            seedSyncedProductWithPriceBridge(
                barcode = "067-medium-${index.toString().padStart(4, '0')}",
                productName = "Medium Product $index",
                purchasePrice = 100.0 + index,
                retailPrice = 150.0 + index
            )
        }
        val target = products[321]
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = target,
                        newProduct = target.copy(stockQuantity = (target.stockQuantity ?: 0.0) + 5.0),
                        changedFields = emptyList()
                    )
                ),
                pendingPriceHistory = currentPriceHistoryAsImportRows()
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(target.id), changedProductIds)
        assertEquals(
            listOf(target.id),
            db.productDao().getCatalogPushCandidates().map { it.product.id }
        )
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
    }

    @Test
    fun `applyImport updating one synced product marks only that product dirty`() = runTest {
        val supplierId = db.supplierDao().insert(Supplier(name = "Import Supplier 057"))
        val categoryId = db.categoryDao().insert(Category(name = "Import Category 057"))
        db.productDao().insert(
            Product(
                barcode = "057-update-target",
                productName = "Import Target 057",
                purchasePrice = 10.0,
                retailPrice = 12.0,
                supplierId = supplierId,
                categoryId = categoryId
            )
        )
        db.productDao().insert(
            Product(
                barcode = "057-update-other",
                productName = "Import Other 057",
                purchasePrice = 20.0,
                retailPrice = 24.0,
                supplierId = supplierId,
                categoryId = categoryId
            )
        )
        val target = repository.findProductByBarcode("057-update-target")!!
        val other = repository.findProductByBarcode("057-update-other")!!
        db.supplierRemoteRefDao().insert(
            SupplierRemoteRef(
                supplierId = supplierId,
                remoteId = "00000000-0000-4000-8000-000000000571",
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "supplier-057"
            )
        )
        db.categoryRemoteRefDao().insert(
            CategoryRemoteRef(
                categoryId = categoryId,
                remoteId = "00000000-0000-4000-8000-000000000572",
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "category-057"
            )
        )
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = target.id,
                remoteId = "00000000-0000-4000-8000-000000000573",
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "target-057"
            )
        )
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = other.id,
                remoteId = "00000000-0000-4000-8000-000000000574",
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "other-057"
            )
        )

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = target,
                        newProduct = target.copy(
                            productName = "Import Target 057 Updated",
                            purchasePrice = 11.0,
                            retailPrice = 13.0
                        ),
                        changedFields = emptyList()
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val supplierRef = db.supplierRemoteRefDao().getBySupplierId(supplierId)!!
        val categoryRef = db.categoryRemoteRefDao().getByCategoryId(categoryId)!!
        val targetRef = db.productRemoteRefDao().getByProductId(target.id)!!
        val otherRef = db.productRemoteRefDao().getByProductId(other.id)!!

        assertEquals(0, supplierRef.localChangeRevision)
        assertEquals(0, categoryRef.localChangeRevision)
        assertEquals(1, targetRef.localChangeRevision)
        assertEquals(0, targetRef.lastSyncedLocalRevision)
        assertEquals(0, otherRef.localChangeRevision)
        assertTrue(db.supplierDao().getCatalogPushCandidates().isEmpty())
        assertTrue(db.categoryDao().getCatalogPushCandidates().isEmpty())
        assertEquals(
            listOf(target.id),
            db.productDao().getCatalogPushCandidates().map { it.product.id }
        )
    }

    @Test
    fun `applyImport single update adds one candidate on top of existing product backlog`() = runTest {
        repeat(3) { index ->
            db.productDao().insert(
                Product(
                    barcode = "057-backlog-$index",
                    productName = "Backlog Product 057 $index",
                    purchasePrice = 10.0 + index,
                    retailPrice = 12.0 + index
                )
            )
        }
        db.productDao().insert(
            Product(
                barcode = "057-backlog-update-target",
                productName = "Backlog Update Target 057",
                purchasePrice = 30.0,
                retailPrice = 35.0
            )
        )
        val target = repository.findProductByBarcode("057-backlog-update-target")!!
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = target.id,
                remoteId = "00000000-0000-4000-8000-000000000575",
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "target-backlog-057"
            )
        )
        val backlogIds = db.productDao().getCatalogPushCandidates().map { it.product.id }
        assertEquals(3, backlogIds.size)
        assertFalse(backlogIds.contains(target.id))

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = target,
                        newProduct = target.copy(
                            productName = "Backlog Update Target 057 Updated",
                            purchasePrice = 31.0,
                            retailPrice = 36.0
                        ),
                        changedFields = emptyList()
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        val candidatesAfterImport = db.productDao().getCatalogPushCandidates().map { it.product.id }
        assertEquals(backlogIds.toSet() + target.id, candidatesAfterImport.toSet())

        val progress = mutableListOf<CatalogSyncProgressState>()
        val push = repository.pushDirtyCatalogDeltaToRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = "00000000-0000-4000-8000-000000000576",
            progressReporter = CatalogSyncProgressReporter { progress.add(it) }
        )

        assertTrue(push.isSuccess)
        assertEquals(4, push.getOrThrow().pushedProducts)
        assertEquals(
            4,
            progress.first { it.stage == CatalogSyncStage.PUSH_PRODUCTS }.total
        )
    }

    @Test
    fun `applyImport rolls back products relations and price history on failure after product persistence`() = runTest {
        DefaultInventoryRepositoryTestHooks.afterProductsPersisted = {
            throw IllegalStateException("boom")
        }

        val result = repository.applyImport(
            importRequest(
                newProducts = listOf(
                    Product(
                        barcode = "77778888",
                        productName = "Rollback Product",
                        purchasePrice = 2.0,
                        retailPrice = 3.0,
                        supplierId = -1L,
                        categoryId = -2L
                    )
                ),
                pendingTempSuppliers = mapOf(-1L to "Rollback Supplier"),
                pendingTempCategories = mapOf(-2L to "Rollback Category"),
                pendingPriceHistory = listOf(
                    ImportPriceHistoryEntry(
                        barcode = "77778888",
                        type = "PURCHASE",
                        timestamp = "2026-04-03 11:00:00",
                        price = 2.2,
                        source = "IMPORT_SHEET"
                    )
                )
            )
        )

        assertTrue(result is ImportApplyResult.Failure)
        assertNull(repository.findProductByBarcode("77778888"))
        assertTrue(repository.getAllSuppliers().isEmpty())
        assertTrue(repository.getAllCategories().isEmpty())
        assertTrue(repository.getAllPriceHistoryRows().isEmpty())
    }

    @Test
    fun `applyImport rolls back when cancellation happens before commit`() = runTest {
        DefaultInventoryRepositoryTestHooks.afterProductsPersisted = {
            throw CancellationException("cancelled")
        }

        try {
            repository.applyImport(
                importRequest(
                    newProducts = listOf(
                        Product(
                            barcode = "99998888",
                            productName = "Cancelled Product",
                            purchasePrice = 2.0,
                            retailPrice = 3.0,
                            supplierId = -1L
                        )
                    ),
                    pendingTempSuppliers = mapOf(-1L to "Cancelled Supplier")
                )
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            assertNull(repository.findProductByBarcode("99998888"))
            assertTrue(repository.getAllSuppliers().isEmpty())
            assertTrue(repository.getAllPriceHistoryRows().isEmpty())
        }
    }

    @Test
    fun `applyImport rejects a second concurrent apply`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        DefaultInventoryRepositoryTestHooks.afterProductsPersisted = {
            started.complete(Unit)
            gate.await()
        }

        val firstRequest = importRequest(
            newProducts = listOf(
                Product(
                    barcode = "12340000",
                    productName = "First Apply",
                    purchasePrice = 1.0,
                    retailPrice = 2.0
                )
            )
        )
        val secondRequest = importRequest(
            newProducts = listOf(
                Product(
                    barcode = "12340001",
                    productName = "Second Apply",
                    purchasePrice = 1.0,
                    retailPrice = 2.0
                )
            )
        )

        val firstApply = async { repository.applyImport(firstRequest) }
        started.await()

        val secondResult = async { repository.applyImport(secondRequest) }.await()
        gate.complete(Unit)
        val firstResult = firstApply.await()

        assertEquals(ImportApplyResult.AlreadyRunning, secondResult)
        assertEquals(ImportApplyResult.Success, firstResult)
        assertNotNull(repository.findProductByBarcode("12340000"))
        assertNull(repository.findProductByBarcode("12340001"))
    }

    @Test
    fun `addSupplier returns existing supplier when name already exists`() = runTest {
        var catalogChangeCount = 0
        repository.onCatalogChanged = {
            catalogChangeCount++
        }

        val first = repository.addSupplier("My Supplier")
        val second = repository.addSupplier("My Supplier")
        val third = repository.addSupplier("  MY SUPPLIER  ")

        assertNotNull(first)
        assertEquals(first?.id, second?.id)
        assertEquals(first?.id, third?.id)
        assertEquals(1, repository.getAllSuppliers().size)
        assertEquals(1, catalogChangeCount)
    }

    @Test
    fun `addCategory returns existing category when name already exists`() = runTest {
        var catalogChangeCount = 0
        repository.onCatalogChanged = {
            catalogChangeCount++
        }

        val first = repository.addCategory("My Category")
        val second = repository.addCategory("My Category")
        val third = repository.addCategory("  MY CATEGORY  ")

        assertNotNull(first)
        assertEquals(first?.id, second?.id)
        assertEquals(first?.id, third?.id)
        assertEquals(1, repository.getAllCategories().size)
        assertEquals(1, catalogChangeCount)
    }

    @Test
    fun `getCatalogItems reports linked product counts for suppliers and categories`() = runTest {
        val supplier = repository.addSupplier("Alpha Supplier")!!
        val category = repository.addCategory("Seasonal")!!
        repository.addProduct(
            Product(
                barcode = "12121212",
                productName = "Linked Product",
                supplierId = supplier.id,
                categoryId = category.id,
                purchasePrice = 3.0,
                retailPrice = 5.0
            )
        )

        val supplierItems = repository.getCatalogItems(CatalogEntityKind.SUPPLIER)
        val categoryItems = repository.getCatalogItems(CatalogEntityKind.CATEGORY)

        assertEquals(1, supplierItems.single { it.id == supplier.id }.productCount)
        assertEquals(1, categoryItems.single { it.id == category.id }.productCount)
    }

    @Test
    fun `observeSuppliersForHubSearch emits when suppliers table changes`() = runTest {
        assertTrue(repository.observeSuppliersForHubSearch("").first().isEmpty())
        repository.addSupplier("Acme")
        assertEquals("Acme", repository.observeSuppliersForHubSearch("").first().single().name)
    }

    @Test
    fun `observeCategoriesForHubSearch emits when categories table changes`() = runTest {
        assertTrue(repository.observeCategoriesForHubSearch("").first().isEmpty())
        repository.addCategory("Season")
        assertEquals("Season", repository.observeCategoriesForHubSearch("").first().single().name)
    }

    @Test
    fun `observeCatalogItems updates product counts when products change`() = runTest {
        val supplier = repository.addSupplier("Count Supplier")!!
        assertEquals(
            0,
            repository.observeCatalogItems(CatalogEntityKind.SUPPLIER, null).first()
                .single { it.id == supplier.id }.productCount
        )
        repository.addProduct(
            Product(
                barcode = "88880001",
                productName = "Item",
                supplierId = supplier.id,
                purchasePrice = 1.0,
                retailPrice = 2.0
            )
        )
        assertEquals(
            1,
            repository.observeCatalogItems(CatalogEntityKind.SUPPLIER, null).first()
                .single { it.id == supplier.id }.productCount
        )
    }

    @Test
    fun `renameCatalogEntry keeps supplier id and refreshes linked product details`() = runTest {
        val supplier = repository.addSupplier("Legacy Supplier")!!
        repository.addProduct(
            Product(
                barcode = "34343434",
                productName = "Rename Me",
                supplierId = supplier.id,
                purchasePrice = 2.0,
                retailPrice = 4.0
            )
        )

        val renamed = repository.renameCatalogEntry(
            kind = CatalogEntityKind.SUPPLIER,
            id = supplier.id,
            newName = "Modern Supplier"
        )
        val productDetails = repository.getAllProductsWithDetails().single { it.product.barcode == "34343434" }

        assertEquals(supplier.id, renamed.id)
        assertEquals("Modern Supplier", repository.getSupplierById(supplier.id)?.name)
        assertEquals("Modern Supplier", productDetails.supplierName)
    }

    @Test
    fun `deleteCatalogEntry can reassign or clear linked products before deleting`() = runTest {
        val oldSupplier = repository.addSupplier("Old Supplier")!!
        val newSupplier = repository.addSupplier("New Supplier")!!
        val category = repository.addCategory("Disposable Category")!!

        repository.addProduct(
            Product(
                barcode = "56565656",
                productName = "Supplier Product",
                supplierId = oldSupplier.id,
                purchasePrice = 2.0,
                retailPrice = 3.0
            )
        )
        repository.addProduct(
            Product(
                barcode = "78787878",
                productName = "Category Product",
                categoryId = category.id,
                purchasePrice = 2.5,
                retailPrice = 4.5
            )
        )

        val supplierDelete = repository.deleteCatalogEntry(
            kind = CatalogEntityKind.SUPPLIER,
            id = oldSupplier.id,
            strategy = CatalogDeleteStrategy.ReplaceWithExisting(newSupplier.id)
        )
        val categoryDelete = repository.deleteCatalogEntry(
            kind = CatalogEntityKind.CATEGORY,
            id = category.id,
            strategy = CatalogDeleteStrategy.ClearAssignments
        )

        val supplierProduct = repository.findProductByBarcode("56565656")!!
        val categoryProduct = repository.findProductByBarcode("78787878")!!

        assertEquals(1, supplierDelete.affectedProducts)
        assertEquals(1, categoryDelete.affectedProducts)
        assertEquals(newSupplier.id, supplierProduct.supplierId)
        assertNull(categoryProduct.categoryId)
        assertEquals(
            "supplier",
            db.productRemoteRefDao().getByProductId(supplierProduct.id)!!.localChangedFields
        )
        assertEquals(
            "category",
            db.productRemoteRefDao().getByProductId(categoryProduct.id)!!.localChangedFields
        )
        assertNull(repository.getSupplierById(oldSupplier.id))
        assertNull(repository.getCategoryById(category.id))
    }

    @Test
    fun `catalog category reassign marks category dirty field only`() = runTest {
        val oldCategory = repository.addCategory("Old Category Dirty")!!
        val newCategory = repository.addCategory("New Category Dirty")!!
        repository.addProduct(
            Product(
                barcode = "dirty-category-reassign",
                productName = "Dirty Category Reassign",
                categoryId = oldCategory.id,
                purchasePrice = 2.0,
                retailPrice = 3.0
            )
        )

        repository.deleteCatalogEntry(
            kind = CatalogEntityKind.CATEGORY,
            id = oldCategory.id,
            strategy = CatalogDeleteStrategy.ReplaceWithExisting(newCategory.id)
        )

        val product = repository.findProductByBarcode("dirty-category-reassign")!!
        assertEquals(newCategory.id, product.categoryId)
        assertEquals(
            "category",
            db.productRemoteRefDao().getByProductId(product.id)!!.localChangedFields
        )
    }

    @Test
    fun `product dirty fields merge consecutive local edits before patch sync`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "dirty-merge-069",
            productName = "Dirty Merge Product",
            purchasePrice = 12.0,
            retailPrice = 18.0
        )

        repository.updateProduct(product.copy(productName = "Dirty Merge Product Updated"))
        repository.updateProduct(
            repository.findProductByBarcode("dirty-merge-069")!!.copy(stockQuantity = 7.0)
        )

        val dirtyRef = db.productRemoteRefDao().getByProductId(product.id)!!
        assertEquals("productname,stockquantity", dirtyRef.localChangedFields)
    }

    @Test
    fun `legacy dirty product ref without field mask remains full update on next local edit`() = runTest {
        val product = seedSyncedProductWithPriceBridge(
            barcode = "dirty-legacy-null-mask",
            productName = "Dirty Legacy Null Mask",
            purchasePrice = 12.0,
            retailPrice = 18.0
        )
        db.openHelper.writableDatabase.execSQL(
            """
            UPDATE product_remote_refs
            SET localChangeRevision = 3,
                lastSyncedLocalRevision = 1,
                localChangedFields = NULL
            WHERE productId = ${product.id}
            """.trimIndent()
        )

        repository.updateProduct(product.copy(productName = "Dirty Legacy Null Mask Updated"))

        val dirtyRef = db.productRemoteRefDao().getByProductId(product.id)!!
        assertEquals("__all__", dirtyRef.localChangedFields)
        assertTrue(dirtyRef.localChangeRevision > dirtyRef.lastSyncedLocalRevision)
    }

    @Test
    fun `catalog entity mutations notify generic catalog auto sync`() = runTest {
        var catalogChangeCount = 0
        repository.onCatalogChanged = {
            catalogChangeCount++
        }

        val supplier = repository.createCatalogEntry(CatalogEntityKind.SUPPLIER, "Sync Supplier")
        repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, "Sync Supplier Renamed")
        repository.deleteCatalogEntry(
            kind = CatalogEntityKind.SUPPLIER,
            id = supplier.id,
            strategy = CatalogDeleteStrategy.DeleteIfUnused
        )

        assertEquals(3, catalogChangeCount)
    }

    @Test
    fun `getFilteredHistoryFlow respects custom date range`() = runTest {
        repository.insertHistoryEntry(historyEntry(id = "JAN", timestamp = "2026-01-10 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FEB", timestamp = "2026-02-15 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "APPLY_IMPORT_1700000000000", timestamp = "2026-01-12 10:00:00"))

        val januaryEntries = repository.getFilteredHistoryFlow(
            DateFilter.CustomRange(
                startDate = LocalDate.of(2026, 1, 1),
                endDate = LocalDate.of(2026, 1, 31)
            )
        ).first()

        assertEquals(1, januaryEntries.size)
        assertEquals("JAN", januaryEntries.single().id)
    }

    @Test
    fun `getFilteredHistoryFlow all returns every entry ordered descending`() = runTest {
        repository.insertHistoryEntry(historyEntry(id = "OLD", timestamp = "2026-01-10 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "NEW", timestamp = "2026-02-15 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FULL_IMPORT_1700000000000", timestamp = "2026-02-16 10:00:00"))

        val entries = repository.getFilteredHistoryFlow(DateFilter.All).first()

        assertEquals(listOf("NEW", "OLD"), entries.map { it.id })
    }

    @Test
    fun `getFilteredHistoryFlow current month includes both month boundaries`() = runTest {
        val today = LocalDate.now()
        val firstDay = today.withDayOfMonth(1)
        val lastDay = today.withDayOfMonth(today.lengthOfMonth())
        val beforeMonth = firstDay.minusDays(1)

        repository.insertHistoryEntry(historyEntry(id = "BEFORE", timestamp = "${beforeMonth} 23:59:59"))
        repository.insertHistoryEntry(historyEntry(id = "FIRST", timestamp = "${firstDay} 00:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "LAST", timestamp = "${lastDay} 23:59:59"))

        val entries = repository.getFilteredHistoryFlow(DateFilter.LastMonth).first()

        assertEquals(listOf("LAST", "FIRST"), entries.map { it.id })
    }

    @Test
    fun `getFilteredHistoryFlow previous month keeps previous boundary and excludes current month start`() = runTest {
        val currentMonthStart = LocalDate.now().withDayOfMonth(1)
        val previousMonthStart = currentMonthStart.minusMonths(1).withDayOfMonth(1)
        val previousMonthEnd = currentMonthStart.minusDays(1)

        repository.insertHistoryEntry(historyEntry(id = "PREV_END", timestamp = "${previousMonthEnd} 23:59:59"))
        repository.insertHistoryEntry(historyEntry(id = "CURR_START", timestamp = "${currentMonthStart} 00:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "PREV_START", timestamp = "${previousMonthStart} 00:00:00"))

        val entries = repository.getFilteredHistoryFlow(DateFilter.PreviousMonth).first()

        assertEquals(listOf("PREV_END", "PREV_START"), entries.map { it.id })
    }

    @Test
    fun `getFilteredHistoryListFlow respects custom date range`() = runTest {
        repository.insertHistoryEntry(historyEntry(id = "JAN", timestamp = "2026-01-10 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FEB", timestamp = "2026-02-15 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FULL_IMPORT_1700000000001", timestamp = "2026-01-18 10:00:00"))

        val januaryEntries = repository.getFilteredHistoryListFlow(
            DateFilter.CustomRange(
                startDate = LocalDate.of(2026, 1, 1),
                endDate = LocalDate.of(2026, 1, 31)
            )
        ).first()

        assertEquals(1, januaryEntries.size)
        assertEquals("JAN", januaryEntries.single().id)
    }

    @Test
    fun `getFilteredHistoryFlow keeps user entries with placeholder metadata while filtering technical prefixes`() = runTest {
        repository.insertHistoryEntry(
            historyEntry(id = "USER_VISIBLE", timestamp = "2026-03-28 09:00:00").copy(
                supplier = "—",
                category = "—",
                totalItems = 0,
                orderTotal = 0.0,
                paymentTotal = 0.0,
                missingItems = 0
            )
        )
        repository.insertHistoryEntry(historyEntry(id = "APPLY_IMPORT_1700000000002", timestamp = "2026-03-28 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FULL_IMPORT_1700000000003", timestamp = "2026-03-28 11:00:00"))

        val entries = repository.getFilteredHistoryFlow(DateFilter.All).first()

        assertEquals(listOf("USER_VISIBLE"), entries.map { it.id })
    }

    @Test
    fun `hasHistoryEntriesFlow ignores technical-only history`() = runTest {
        assertEquals(false, repository.hasHistoryEntriesFlow().first())

        repository.insertHistoryEntry(historyEntry(id = "APPLY_IMPORT_1700000000004", timestamp = "2026-03-28 10:00:00"))
        repository.insertHistoryEntry(historyEntry(id = "FULL_IMPORT_1700000000005", timestamp = "2026-03-28 10:00:01"))

        assertEquals(false, repository.hasHistoryEntriesFlow().first())

        repository.insertHistoryEntry(historyEntry(id = "ONLY", timestamp = "2026-03-28 10:00:02"))

        assertEquals(true, repository.hasHistoryEntriesFlow().first())
    }

    @Test
    fun `getCurrentPricesForBarcodes returns product current prices for requested barcodes`() = runTest {
        repository.addProduct(
            Product(
                barcode = "99990000",
                productName = "Snapshot",
                purchasePrice = 9.0,
                retailPrice = 12.0
            )
        )
        val saved = repository.findProductByBarcode("99990000")!!
        repository.recordPriceIfChanged(saved.id, "PURCHASE", 10.0, "2099-03-28 10:00:00", "UPDATE")

        val currentPrices = repository.getCurrentPricesForBarcodes(listOf("99990000", "missing"))

        assertEquals(9.0, currentPrices["99990000"]?.first)
        assertEquals(12.0, currentPrices["99990000"]?.second)
        assertEquals(null to null, currentPrices["missing"])
    }

    @Test
    fun `043 current price helpers fall back to product cache when summary is absent`() = runTest {
        db.productDao().insert(
            Product(
                barcode = "cache-only-043",
                productName = "Cache Only 043",
                purchasePrice = 7.0,
                retailPrice = 9.0
            )
        )

        val prices = repository.getCurrentPricesForBarcodes(listOf("cache-only-043"))
        val snapshotRow = repository.getCurrentPriceSnapshot().single { it.barcode == "cache-only-043" }

        assertEquals(7.0, prices["cache-only-043"]?.first)
        assertEquals(9.0, prices["cache-only-043"]?.second)
        assertEquals(7.0, snapshotRow.purchasePrice)
        assertEquals(9.0, snapshotRow.retailPrice)
    }

    @Test
    fun `recordPriceIfChanged ignores unchanged value and keeps current product snapshot`() = runTest {
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }
        repository.addProduct(
            Product(
                barcode = "55556666",
                productName = "Tracked",
                purchasePrice = 1.0,
                retailPrice = 2.0
            )
        )
        val saved = repository.findProductByBarcode("55556666")!!

        repository.recordPriceIfChanged(saved.id, "PURCHASE", 1.0, "2099-03-28 11:00:00", "MANUAL")
        repository.recordPriceIfChanged(saved.id, "PURCHASE", 1.5, "2099-03-28 12:00:00", "MANUAL")

        val purchaseHistory = repository.getPriceSeries(saved.id, "PURCHASE").first()
        val currentSnapshot = repository.getCurrentPriceSnapshot()
        val snapshotRow = currentSnapshot.single { it.barcode == "55556666" }

        assertEquals(2, purchaseHistory.size)
        assertEquals(1.5, repository.getLastPrice(saved.id, "PURCHASE"))
        assertEquals(listOf(saved.id, saved.id), changedProductIds)
        assertEquals(1.0, snapshotRow.purchasePrice)
        assertEquals(2.0, snapshotRow.retailPrice)
    }

    private fun historyEntry(
        id: String,
        timestamp: String
    ) = HistoryEntry(
        id = id,
        timestamp = timestamp,
        data = listOf(listOf("barcode"), listOf(id)),
        editable = listOf(listOf("", ""), listOf("", "")),
        complete = listOf(false, false),
        supplier = "",
        category = "",
        totalItems = 1,
        orderTotal = 0.0,
        paymentTotal = 0.0,
        missingItems = 0,
        syncStatus = SyncStatus.NOT_ATTEMPTED,
        wasExported = false
    )

    private fun importRequest(
        newProducts: List<Product> = emptyList(),
        updatedProducts: List<ProductUpdate> = emptyList(),
        pendingSupplierNames: Set<String> = emptySet(),
        pendingCategoryNames: Set<String> = emptySet(),
        pendingTempSuppliers: Map<Long, String> = emptyMap(),
        pendingTempCategories: Map<Long, String> = emptyMap(),
        pendingPriceHistory: List<ImportPriceHistoryEntry> = emptyList()
    ) = ImportApplyRequest(
        newProducts = newProducts,
        updatedProducts = updatedProducts,
        pendingSupplierNames = pendingSupplierNames,
        pendingCategoryNames = pendingCategoryNames,
        pendingTempSuppliers = pendingTempSuppliers,
        pendingTempCategories = pendingTempCategories,
        pendingPriceHistory = pendingPriceHistory
    )

    private suspend fun assertProductOnlyImportDoesNotDirtyPrices(
        oldProduct: Product,
        newProduct: Product
    ) {
        val priceRowsBefore = repository.getAllPriceHistoryRows().size
        val changedProductIds = mutableListOf<Long>()
        repository.onProductCatalogChanged = { productId ->
            changedProductIds += productId
        }

        val result = repository.applyImport(
            importRequest(
                updatedProducts = listOf(
                    ProductUpdate(
                        oldProduct = oldProduct,
                        newProduct = newProduct,
                        changedFields = emptyList()
                    )
                )
            )
        )

        assertEquals(ImportApplyResult.Success, result)
        assertEquals(listOf(oldProduct.id), changedProductIds)
        assertEquals(
            listOf(oldProduct.id),
            db.productDao().getCatalogPushCandidates().map { it.product.id }
        )
        assertEquals(priceRowsBefore, repository.getAllPriceHistoryRows().size)
        assertTrue(db.productPriceDao().getAllForCloudPush().isEmpty())
    }

    private suspend fun seedSyncedProductWithPriceBridge(
        barcode: String,
        itemNumber: String? = null,
        productName: String,
        secondProductName: String? = null,
        purchasePrice: Double,
        retailPrice: Double,
        supplierId: Long? = null,
        categoryId: Long? = null,
        stockQuantity: Double = 0.0
    ): Product {
        db.productDao().insert(
            Product(
                barcode = barcode,
                itemNumber = itemNumber,
                productName = productName,
                secondProductName = secondProductName,
                purchasePrice = purchasePrice,
                retailPrice = retailPrice,
                supplierId = supplierId,
                categoryId = categoryId,
                stockQuantity = stockQuantity
            )
        )
        val product = db.productDao().findByBarcode(barcode)!!
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = product.id,
                remoteId = stableUuid("product-$barcode"),
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "product-$barcode"
            )
        )
        val purchaseId = db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "PURCHASE",
                price = purchasePrice,
                effectiveAt = "2026-04-27 10:00:00",
                source = "IMPORT_SHEET"
            )
        )
        val retailId = db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "RETAIL",
                price = retailPrice,
                effectiveAt = "2026-04-27 10:00:00",
                source = "IMPORT_SHEET"
            )
        )
        db.productPriceRemoteRefDao().insert(
            ProductPriceRemoteRef(
                productPriceId = purchaseId,
                remoteId = stableUuid("purchase-$barcode")
            )
        )
        db.productPriceRemoteRefDao().insert(
            ProductPriceRemoteRef(
                productPriceId = retailId,
                remoteId = stableUuid("retail-$barcode")
            )
        )
        return product
    }

    private suspend fun currentPriceHistoryAsImportRows(): List<ImportPriceHistoryEntry> =
        repository.getAllPriceHistoryRows().map { row ->
            ImportPriceHistoryEntry(
                barcode = row.barcode,
                type = row.type,
                timestamp = row.timestamp,
                price = row.price,
                source = row.source
            )
        }

    private fun stableUuid(seed: String): String =
        java.util.UUID.nameUUIDFromBytes(seed.toByteArray()).toString()

    // --- Test bridge locale: identità remota stabile (task 007 / DEC-017) ---

    private fun buildMinimalHistoryEntry(id: String = "test_entry.xlsx"): HistoryEntry =
        HistoryEntry(
            id = id,
            timestamp = "2026-04-15 10:00:00",
            data = listOf(listOf("barcode", "productName")),
            editable = listOf(listOf("", "")),
            complete = listOf(false)
        )

    @Test
    fun `getOrCreateRemoteId returns non-null UUID for existing entry`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        val remoteId = repository.getOrCreateRemoteId(uid)
        assertNotNull(remoteId)
        assertTrue(remoteId!!.isNotBlank())
    }

    @Test
    fun `getOrCreateRemoteId returns same remote_id on repeated calls`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        val first = repository.getOrCreateRemoteId(uid)
        val second = repository.getOrCreateRemoteId(uid)
        assertNotNull(first)
        assertEquals(first, second)
    }

    @Test
    fun `getOrCreateRemoteId returns same remote_id under concurrent calls and stores one bridge row`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())

        val firstDeferred = async { repository.getOrCreateRemoteId(uid) }
        val secondDeferred = async { repository.getOrCreateRemoteId(uid) }

        val first = firstDeferred.await()
        val second = secondDeferred.await()

        assertNotNull(first)
        assertEquals(first, second)
        assertNotNull(repository.getRemoteRef(uid))

        val bridgeCount = db.openHelper.writableDatabase
            .query("SELECT COUNT(*) FROM history_entry_remote_refs WHERE historyEntryUid = $uid")
            .use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        assertEquals(1, bridgeCount)
    }

    @Test
    fun `remote_id is stable after rename — uid stays local navigation key`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("original_name.xlsx"))
        val remoteIdBefore = repository.getOrCreateRemoteId(uid)

        // Simula rename: modifica id e supplier, lascia uid invariato
        val entry = repository.getHistoryEntryByUid(uid)!!
        val renamed = entry.copy(id = "renamed_name.xlsx", supplier = "NuovoFornitore")
        repository.updateHistoryEntry(renamed)

        val remoteIdAfter = repository.getOrCreateRemoteId(uid)
        assertEquals("remote_id deve restare stabile dopo rename", remoteIdBefore, remoteIdAfter)

        // uid rimane la chiave locale — non cambia
        val reloaded = repository.getHistoryEntryByUid(uid)
        assertNotNull(reloaded)
        assertEquals(uid, reloaded!!.uid)
    }

    @Test
    fun `getOrCreateRemoteId returns null for non-existent uid`() = runTest {
        val remoteId = repository.getOrCreateRemoteId(historyEntryUid = 99999L)
        assertNull(remoteId)
    }

    @Test
    fun `deleteHistoryEntry marks tombstone and keeps bridge row for cloud push`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        repository.getOrCreateRemoteId(uid) // crea il bridge

        val entry = repository.getHistoryEntryByUid(uid)!!
        val refBefore = repository.getRemoteRef(uid)
        assertNotNull(refBefore)

        repository.deleteHistoryEntry(entry)

        val deleted = repository.getHistoryEntryByUid(uid)
        assertNotNull(deleted)
        assertNotNull(deleted!!.deletedAt)
        assertEquals(1, db.historyEntryDao().countUserVisible())
        assertTrue(repository.getPendingHistorySessionPushUids().contains(uid))

        val refAfter = repository.getRemoteRef(uid)
        assertNotNull(refAfter)
        assertEquals(refBefore!!.remoteId, refAfter!!.remoteId)
        assertTrue(refAfter.localChangeRevision > refBefore.localChangeRevision)
    }

    @Test
    fun `getRemoteRef returns null before first getOrCreateRemoteId call`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        assertNull(repository.getRemoteRef(uid))
    }

    @Test
    fun `toRemotePayload builds autosufficiente payload from entry and remoteId`() = runTest {
        val entry = buildMinimalHistoryEntry().copy(
            displayName = "Session display",
            supplier = "Fornitore Test",
            category = "Cat Test",
            isManualEntry = true
        )
        val uid = repository.insertHistoryEntry(entry)
        val remoteId = repository.getOrCreateRemoteId(uid)!!

        val persisted = repository.getHistoryEntryByUid(uid)!!
        val payload = persisted.toRemotePayload(remoteId)

        assertEquals(remoteId, payload.remoteId)
        assertEquals(SESSION_PAYLOAD_VERSION, payload.payloadVersion)
        assertEquals("Session display", payload.displayName)
        assertEquals("2026-04-15 10:00:00", payload.timestamp)
        assertEquals("Fornitore Test", payload.supplier)
        assertEquals("Cat Test", payload.category)
        assertTrue(payload.isManualEntry)
        // data non è vuota
        assertTrue(payload.data.isNotEmpty())
        assertEquals(persisted.editable, payload.sessionOverlay?.editable)
        assertEquals(persisted.complete, payload.sessionOverlay?.complete)
    }

    @Test
    fun `040 v2 upsert row serializes session overlay with db required shape`() = runTest {
        val entry = buildMinimalHistoryEntry().copy(
            editable = listOf(listOf("1", "")),
            complete = listOf(true)
        )
        val remoteId = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAA0401"
        val row = entry
            .toRemotePayload(remoteId)
            .toSharedSheetSessionUpsertRow("00000000-0000-4000-8000-000000000402")

        val encoded = Json.encodeToJsonElement(
            SharedSheetSessionUpsertRow.serializer(),
            row
        ).jsonObject
        val overlayElement = encoded["session_overlay"]

        assertEquals(remoteId.lowercase(), row.remoteId)
        assertEquals(remoteId.lowercase(), encoded["remote_id"]?.jsonPrimitive?.content)
        assertNotNull(overlayElement)
        val overlay = overlayElement!!.jsonObject
        assertEquals(SESSION_OVERLAY_SCHEMA, overlay["overlay_schema"]?.jsonPrimitive?.int)
        assertTrue(overlay["editable"] is JsonArray)
        assertTrue(overlay["complete"] is JsonArray)
    }

    @Test
    fun `114 sync event RPC params serialize confirmed snake case source`() {
        val params = SyncEventRecordRpcParams(
            domain = "catalog",
            eventType = "catalog_changed",
            changedCount = 1,
            entityIds = SyncEventEntityIds(productIds = listOf("00000000-0000-4000-8000-000000000114")),
            source = "android",
            sourceDeviceId = "00000000-0000-4000-8000-000000000115",
            batchId = "00000000-0000-4000-8000-000000000116",
            clientEventId = "android-00000000-0000-4000-8000-000000000116-catalog-catalog_changed-0-test",
            shopId = "00000000-0000-4000-8000-000000000117"
        )

        val encoded = Json.encodeToJsonElement(
            SyncEventRecordRpcParams.serializer(),
            params
        ).jsonObject
        val entityIds = encoded["p_entity_ids"]!!.jsonObject

        assertEquals("catalog", encoded["p_domain"]?.jsonPrimitive?.content)
        assertEquals("catalog_changed", encoded["p_event_type"]?.jsonPrimitive?.content)
        assertEquals("android", encoded["p_source"]?.jsonPrimitive?.content)
        assertEquals("00000000-0000-4000-8000-000000000117", encoded["p_shop_id"]?.jsonPrimitive?.content)
        assertEquals("00000000-0000-4000-8000-000000000114", entityIds["product_ids"]!!.jsonArray.first().jsonPrimitive.content)
        assertFalse(encoded.containsKey("domain"))
        assertFalse(encoded.containsKey("eventType"))
        assertFalse(encoded.containsKey("sourceDeviceId"))
    }

    // --- Test pull remoto controllato (task 008) ---

    private fun remotePayload(
        remoteId: String = java.util.UUID.randomUUID().toString(),
        payloadVersion: Int = SESSION_PAYLOAD_VERSION,
        displayName: String? = null,
        timestamp: String = "2026-04-15 12:00:00",
        supplier: String = "RemoteSupplier",
        category: String = "RemoteCat",
        isManualEntry: Boolean = false,
        data: List<List<String>> = listOf(listOf("barcode", "qty"), listOf("111", "2")),
        sessionOverlay: SessionOverlay? = null,
        deletedAt: String? = null
    ) = SessionRemotePayload(
        remoteId = remoteId,
        payloadVersion = payloadVersion,
        displayName = displayName,
        timestamp = timestamp,
        supplier = supplier,
        category = category,
        isManualEntry = isManualEntry,
        data = data,
        sessionOverlay = sessionOverlay,
        deletedAt = deletedAt
    )

    @Test
    fun `040 legacy v1 fingerprint uses logical sha without remoteId`() = runTest {
        val payload = remotePayload(
            payloadVersion = SESSION_PAYLOAD_VERSION_LEGACY_V1,
            displayName = "Ignored by v1",
            timestamp = "2026-04-15 12:00:00",
            supplier = "RemoteSupplier",
            category = "RemoteCat",
            isManualEntry = true,
            data = listOf(
                listOf("barcode", "purchasePrice", "quantity"),
                listOf("AAA", "10", "2")
            ),
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("2", "")),
                complete = listOf(false, true)
            )
        )

        val sameLogicalDifferentRemoteId = payload.copy(remoteId = java.util.UUID.randomUUID().toString())

        assertEquals(64, payload.payloadFingerprint().length)
        assertEquals(payload.payloadFingerprint(), sameLogicalDifferentRemoteId.payloadFingerprint())
        assertFalse(payload.canonicalLogicalSessionPayloadString().contains(payload.remoteId))
    }

    @Test
    fun `135 v2 fingerprint ignores remoteId and changes on logical payload edits`() = runTest {
        val payload = remotePayload(
            remoteId = "00000000-0000-4000-8000-000000013501",
            displayName = "Shared session",
            timestamp = "2026-04-15T12:00:00.000Z",
            supplier = "RemoteSupplier",
            category = "RemoteCat",
            data = listOf(
                listOf("barcode", "purchasePrice", "quantity"),
                listOf("AAA", "10", "2")
            ),
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("2", "")),
                complete = listOf(false, true)
            )
        )
        val sameLogicalDifferentRemoteId = payload.copy(
            remoteId = "00000000-0000-4000-8000-000000013502"
        )
        val edited = payload.copy(supplier = "ChangedSupplier")

        assertEquals(64, payload.payloadFingerprint().length)
        assertEquals(payload.payloadFingerprint(), sameLogicalDifferentRemoteId.payloadFingerprint())
        assertFalse(payload.canonicalLogicalSessionPayloadString().contains(payload.remoteId))
        assertFalse(payload.payloadFingerprint() == edited.payloadFingerprint())
    }

    @Test
    fun `135 v2 fingerprint treats uuid-only displayName as blank`() = runTest {
        val uuidTitle = "038aed8a-299c-489a-9c21-d1d70828a4ab"
        val payload = remotePayload(
            remoteId = uuidTitle,
            displayName = uuidTitle,
            timestamp = "2026-05-12 20:12:10",
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("", "")),
                complete = listOf(false, false)
            )
        )
        val blankTitlePayload = payload.copy(displayName = "")
        val entry = HistoryEntry(
            id = uuidTitle,
            displayName = uuidTitle,
            timestamp = "2026-05-12 20:12:10",
            data = payload.data,
            editable = payload.sessionOverlay!!.editable,
            complete = payload.sessionOverlay.complete
        )

        assertEquals(blankTitlePayload.payloadFingerprint(), payload.payloadFingerprint())
        assertEquals("", entry.toRemotePayload(remoteId = uuidTitle).displayName)
    }

    @Test
    fun `applyRemoteSessionPayload inserts new entry and bridge for unknown remoteId`() = runTest {
        val payload = remotePayload()
        val outcome = repository.applyRemoteSessionPayload(payload)

        assertEquals(RemoteSessionApplyOutcome.Inserted, outcome)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)
        assertNotNull(ref)
        val entry = repository.getHistoryEntryByUid(ref!!.historyEntryUid)
        assertNotNull(entry)
        assertEquals(payload.supplier, entry!!.supplier)
        assertEquals(payload.category, entry.category)
        assertEquals(payload.timestamp, entry.timestamp)
        assertEquals(payload.data, entry.data)
        assertEquals(payload.isManualEntry, entry.isManualEntry)
        // id usa remoteId (convenzione stabile non tecnica)
        assertEquals(payload.remoteId, entry.id)
    }

    @Test
    fun `135 applyRemoteSessionPayload relinks matching local-only entry instead of duplicating`() = runTest {
        val data = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "10", "2")
        )
        val overlay = SessionOverlay(
            editable = listOf(listOf("", ""), listOf("2", "")),
            complete = listOf(false, true)
        )
        val localUid = repository.insertHistoryEntry(
            HistoryEntry(
                id = "local_history.xlsx",
                displayName = "Shared session",
                timestamp = "2026-04-15 12:00:00",
                data = data,
                editable = overlay.editable,
                complete = overlay.complete,
                supplier = "RemoteSupplier",
                category = "RemoteCat",
                isManualEntry = true
            )
        )
        val payload = remotePayload(
            remoteId = "00000000-0000-4000-8000-000000013511",
            displayName = "Shared session",
            timestamp = "2026-04-15T12:00:00.000Z",
            supplier = "RemoteSupplier",
            category = "RemoteCat",
            isManualEntry = true,
            data = data,
            sessionOverlay = overlay
        )

        val outcome = repository.applyRemoteSessionPayload(payload)

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        assertEquals(1, db.historyEntryDao().countUserVisible())
        val visible = db.historyEntryDao().getAllUserVisibleSnapshot()
        assertEquals(1, visible.size)
        assertEquals(localUid, visible.single().uid)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(localUid, ref.historyEntryUid)
        assertEquals(ref.localChangeRevision, ref.lastSyncedLocalRevision)
        assertEquals(payload.payloadFingerprint(), ref.lastRemotePayloadFingerprint)
        assertTrue(repository.getPendingHistorySessionPushUids().isEmpty())
    }

    @Test
    fun `135 applyRemoteSessionPayload replaces never-applied local bridge remoteId on logical match`() = runTest {
        val data = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("BBB", "8", "1")
        )
        val overlay = SessionOverlay(
            editable = listOf(listOf("", ""), listOf("1", "")),
            complete = listOf(false, true)
        )
        val localUid = repository.insertHistoryEntry(
            HistoryEntry(
                id = "local_pending_history.xlsx",
                displayName = "Pending shared session",
                timestamp = "2026-04-16 13:00:00",
                data = data,
                editable = overlay.editable,
                complete = overlay.complete,
                supplier = "RemoteSupplier",
                category = "RemoteCat",
                isManualEntry = false
            )
        )
        val previousLocalRemoteId = repository.getOrCreateRemoteId(localUid)!!
        val payload = remotePayload(
            remoteId = "00000000-0000-4000-8000-000000013512",
            displayName = "Pending shared session",
            timestamp = "2026-04-16 13:00:00",
            supplier = "RemoteSupplier",
            category = "RemoteCat",
            isManualEntry = false,
            data = data,
            sessionOverlay = overlay
        )

        val outcome = repository.applyRemoteSessionPayload(payload)

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        assertNull(db.historyEntryRemoteRefDao().getByRemoteId(previousLocalRemoteId))
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(localUid, ref.historyEntryUid)
        assertNotNull(ref.lastRemoteAppliedAt)
        assertEquals(ref.localChangeRevision, ref.lastSyncedLocalRevision)
        assertEquals(payload.payloadFingerprint(), ref.lastRemotePayloadFingerprint)
        assertTrue(repository.getPendingHistorySessionPushUids().isEmpty())
    }

    @Test
    fun `applyRemoteSessionPayload returns Skipped on identical reapply`() = runTest {
        val payload = remotePayload()
        val first = repository.applyRemoteSessionPayload(payload)
        val second = repository.applyRemoteSessionPayload(payload)

        assertEquals(RemoteSessionApplyOutcome.Inserted, first)
        assertEquals(RemoteSessionApplyOutcome.Skipped, second)
        // Nessun duplicato: una sola entry con quel remoteId
        val count = db.historyEntryRemoteRefDao()
            .run { getByRemoteId(payload.remoteId) }
        assertNotNull(count)
    }

    @Test
    fun `applyRemoteSessionPayload updates existing entry on changed payload`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        val original = remotePayload(remoteId = remoteId, supplier = "Fornitore A")
        repository.applyRemoteSessionPayload(original)

        val updated = original.copy(supplier = "Fornitore B", timestamp = "2026-04-16 10:00:00")
        val outcome = repository.applyRemoteSessionPayload(updated)

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)
        val entry = repository.getHistoryEntryByUid(ref!!.historyEntryUid)!!
        assertEquals("Fornitore B", entry.supplier)
        assertEquals("2026-04-16 10:00:00", entry.timestamp)
        // uid locale invariato dopo update
        assertEquals(ref.historyEntryUid, entry.uid)
    }

    @Test
    fun `110 applyRemoteSessionPayload treats remote_id case variants as the same session`() = runTest {
        val remoteId = "2033b0a4-db39-46bc-a613-66d3b6ac31ea"
        val original = remotePayload(remoteId = remoteId, displayName = "Initial")
        repository.applyRemoteSessionPayload(original)

        val outcome = repository.applyRemoteSessionPayload(
            original.copy(
                remoteId = remoteId.uppercase(),
                displayName = "Updated from uppercase"
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val duplicateCount = db.openHelper.writableDatabase
            .query("SELECT COUNT(*) FROM history_entry_remote_refs WHERE lower(remoteId) = lower('$remoteId')")
            .use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        assertEquals(1, duplicateCount)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId.uppercase())!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals(remoteId, ref.remoteId)
        assertEquals(remoteId, entry.id)
        assertEquals("Updated from uppercase", entry.displayName)
    }

    @Test
    fun `110 applyRemoteSessionPayload applies remote tombstone to existing entry`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        repository.applyRemoteSessionPayload(remotePayload(remoteId = remoteId, supplier = "Active"))
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!

        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                supplier = "DeletedRemote",
                deletedAt = "2026-05-15 14:00:00"
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals("2026-05-15 14:00:00", entry.deletedAt)
        assertEquals(0, db.historyEntryDao().countUserVisible())
        val updatedRef = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        assertEquals(updatedRef.localChangeRevision, updatedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `110 applyRemoteSessionPayload skips remote tombstone when local entry is dirty active`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        repository.applyRemoteSessionPayload(remotePayload(remoteId = remoteId, supplier = "Active"))
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        repository.updateHistoryEntry(entry.copy(supplier = "LocalDirty"))

        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                supplier = "DeletedRemote",
                deletedAt = "2026-05-15 14:05:00"
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Skipped, outcome)
        val current = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertNull(current.deletedAt)
        assertEquals("LocalDirty", current.supplier)
        val updatedRef = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        assertTrue(updatedRef.localChangeRevision > updatedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `110 applyRemoteSessionPayload skips unknown remote tombstone`() = runTest {
        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(deletedAt = "2026-05-15 14:01:00")
        )

        assertEquals(RemoteSessionApplyOutcome.Skipped, outcome)
        assertEquals(0, db.historyEntryDao().countUserVisible())
    }

    @Test
    fun `applyRemoteSessionPayload returns UnsupportedVersion for unknown payloadVersion`() = runTest {
        val payload = remotePayload().copy(payloadVersion = 99)
        val outcome = repository.applyRemoteSessionPayload(payload)
        assertEquals(RemoteSessionApplyOutcome.UnsupportedVersion, outcome)
        // Nessuna entry creata
        assertNull(db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId))
    }

    @Test
    fun `applyRemoteSessionPayload materializes local defaults and initial summary for payload v1`() = runTest {
        val data = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "10", "3")
        )
        val payload = remotePayload(
            payloadVersion = SESSION_PAYLOAD_VERSION_LEGACY_V1,
            data = data
        )
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)
        val entry = repository.getHistoryEntryByUid(ref!!.historyEntryUid)!!

        // editable: due celle locali per riga (quantita/prezzo finale), non mirror della larghezza data
        assertEquals(List(data.size) { listOf("", "") }, entry.editable)
        // complete: false per ogni riga
        assertEquals(List(data.size) { false }, entry.complete)
        assertEquals(1, entry.totalItems)
        assertEquals(30.0, entry.orderTotal, 0.0001)
        assertEquals(30.0, entry.paymentTotal, 0.0001)
        assertEquals(1, entry.missingItems)
    }

    @Test
    fun `040 applyRemoteSessionPayload v2 materializes display name and operational overlay`() = runTest {
        val data = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "10", "3")
        )
        val overlay = SessionOverlay(
            editable = listOf(listOf("", ""), listOf("2", "")),
            complete = listOf(false, true)
        )
        val payload = remotePayload(
            displayName = "Sessione condivisa",
            data = data,
            sessionOverlay = overlay
        )

        val outcome = repository.applyRemoteSessionPayload(payload)

        assertEquals(RemoteSessionApplyOutcome.Inserted, outcome)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals("Sessione condivisa", entry.displayName)
        assertEquals(SyncStatus.SYNCED_SUCCESSFULLY, entry.syncStatus)
        assertEquals(overlay.editable, entry.editable)
        assertEquals(overlay.complete, entry.complete)
        assertEquals(20.0, entry.paymentTotal, 0.0001)
        assertEquals(0, entry.missingItems)
    }

    @Test
    fun `040 invalid v2 overlay applies data and display name without resetting local overlay`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        val initial = remotePayload(
            remoteId = remoteId,
            displayName = "Initial",
            data = listOf(
                listOf("barcode", "purchasePrice", "quantity"),
                listOf("AAA", "5", "2")
            ),
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("1", "")),
                complete = listOf(false, true)
            )
        )
        repository.applyRemoteSessionPayload(initial)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        val before = repository.getHistoryEntryByUid(ref.historyEntryUid)!!

        val changedData = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "9", "1")
        )
        val invalidOverlay = SessionOverlay(
            editable = listOf(listOf("", "")),
            complete = listOf(false)
        )
        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                displayName = "Remote title",
                data = changedData,
                sessionOverlay = invalidOverlay
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val after = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals("Remote title", after.displayName)
        assertEquals(SyncStatus.SYNCED_SUCCESSFULLY, after.syncStatus)
        assertEquals(changedData, after.data)
        assertEquals(before.editable, after.editable)
        assertEquals(before.complete, after.complete)
        assertEquals(9.0, after.orderTotal, 0.0001)
        assertEquals(9.0, after.paymentTotal, 0.0001)
        assertEquals(0, after.missingItems)
    }

    @Test
    fun `040 invalid v2 overlay with changed row count rebuilds local state safely`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        val initial = remotePayload(
            remoteId = remoteId,
            displayName = "Initial",
            data = listOf(
                listOf("barcode", "purchasePrice", "quantity"),
                listOf("AAA", "5", "2")
            ),
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("1", "")),
                complete = listOf(false, true)
            )
        )
        repository.applyRemoteSessionPayload(initial)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!

        val changedData = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "9", "1"),
            listOf("BBB", "4", "2")
        )
        val invalidOverlay = SessionOverlay(
            editable = listOf(listOf("", "")),
            complete = listOf(false)
        )

        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                displayName = "Remote title",
                data = changedData,
                sessionOverlay = invalidOverlay
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val after = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals(changedData, after.data)
        assertEquals(List(changedData.size) { listOf("", "") }, after.editable)
        assertEquals(List(changedData.size) { false }, after.complete)
        assertEquals(2, after.totalItems)
        assertEquals(17.0, after.orderTotal, 0.0001)
        assertEquals(17.0, after.paymentTotal, 0.0001)
        assertEquals(2, after.missingItems)
    }

    @Test
    fun `applyRemoteSessionPayload does not delete local entry absent from fetch`() = runTest {
        val local = buildMinimalHistoryEntry("local_session.xlsx")
        val localUid = repository.insertHistoryEntry(local)

        // Apply di un payload con remoteId diverso
        repository.applyRemoteSessionPayload(remotePayload())

        // L'entry locale non è stata toccata
        assertNotNull(repository.getHistoryEntryByUid(localUid))
    }

    @Test
    fun `applyRemoteSessionPayload timestamp is materialized but not used as conflict rule`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        // Prima apply: timestamp remoto recente
        val payloadNew = remotePayload(remoteId = remoteId, timestamp = "2026-12-01 10:00:00")
        repository.applyRemoteSessionPayload(payloadNew)

        // Seconda apply: timestamp remoto più vecchio ma altri campi diversi
        val payloadOld = payloadNew.copy(timestamp = "2026-01-01 08:00:00", supplier = "NuovoFornitore")
        val outcome = repository.applyRemoteSessionPayload(payloadOld)

        // L'update avviene comunque — il timestamp non decide chi vince
        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)
        val entry = repository.getHistoryEntryByUid(ref!!.historyEntryUid)!!
        assertEquals("NuovoFornitore", entry.supplier)
        assertEquals("2026-01-01 08:00:00", entry.timestamp)
    }

    @Test
    fun `applyRemoteSessionPayload v1 resets local scaffolding when remote data changes and local is clean`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        val originalData = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "5", "2")
        )
        repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                payloadVersion = SESSION_PAYLOAD_VERSION_LEGACY_V1,
                data = originalData
            )
        )

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        val locallyEdited = repository.getHistoryEntryByUid(ref.historyEntryUid)!!.copy(
            editable = listOf(listOf("header", "header"), listOf("99", "88")),
            complete = listOf(true, true),
            totalItems = 99,
            orderTotal = 999.0,
            paymentTotal = 777.0,
            missingItems = 0
        )
        db.historyEntryDao().update(locallyEdited)

        val changedData = listOf(
            listOf("barcode", "purchasePrice", "quantity"),
            listOf("AAA", "12", "3"),
            listOf("BBB", "4", "1")
        )
        val outcome = repository.applyRemoteSessionPayload(
            remotePayload(
                remoteId = remoteId,
                payloadVersion = SESSION_PAYLOAD_VERSION_LEGACY_V1,
                supplier = "RemoteUpdated",
                data = changedData
            )
        )

        assertEquals(RemoteSessionApplyOutcome.Updated, outcome)
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals(changedData, entry.data)
        assertEquals(List(changedData.size) { listOf("", "") }, entry.editable)
        assertEquals(List(changedData.size) { false }, entry.complete)
        assertEquals(2, entry.totalItems)
        assertEquals(40.0, entry.orderTotal, 0.0001)
        assertEquals(40.0, entry.paymentTotal, 0.0001)
        assertEquals(2, entry.missingItems)
    }

    @Test
    fun `applyRemoteSessionPayloadBatch applies valid records and counts unsupported separately`() = runTest {
        val valid1 = remotePayload(supplier = "A")
        val valid2 = remotePayload(supplier = "B")
        val unsupported = remotePayload().copy(payloadVersion = 99)

        val result = repository.applyRemoteSessionPayloadBatch(listOf(valid1, valid2, unsupported))

        assertEquals(2, result.inserted)
        assertEquals(0, result.updated)
        assertEquals(0, result.skipped)
        assertEquals(1, result.unsupported)
        assertEquals(0, result.failed)
        assertEquals(3, result.totalProcessed)
        // Le entry valide sono presenti
        assertNotNull(db.historyEntryRemoteRefDao().getByRemoteId(valid1.remoteId))
        assertNotNull(db.historyEntryRemoteRefDao().getByRemoteId(valid2.remoteId))
        // Il payload non supportato non ha creato nulla
        assertNull(db.historyEntryRemoteRefDao().getByRemoteId(unsupported.remoteId))
    }

    @Test
    fun `applyRemoteSessionPayloadBatch one failed record does not block others`() = runTest {
        val valid = remotePayload(supplier = "GoodRecord")
        val orphanRemoteId = java.util.UUID.randomUUID().toString()
        val initialOrphanPayload = remotePayload(remoteId = orphanRemoteId, supplier = "Orphan")
        repository.applyRemoteSessionPayload(initialOrphanPayload)

        val orphanRef = db.historyEntryRemoteRefDao().getByRemoteId(orphanRemoteId)!!
        val sqliteDb = db.openHelper.writableDatabase
        sqliteDb.execSQL("PRAGMA foreign_keys = OFF")
        // Costruisce un orphan ref in modo deterministico senza dipendere dal cascade FK
        // su connessioni Room/SQLite diverse.
        sqliteDb.execSQL(
            "UPDATE history_entry_remote_refs " +
                "SET historyEntryUid = 999999999 " +
                "WHERE id = ${orphanRef.id}"
        )
        sqliteDb.execSQL("PRAGMA foreign_keys = ON")

        // Cambia fingerprint per evitare il fast-path Skipped sui bridge gia` allineati.
        val orphanPayload = initialOrphanPayload.copy(supplier = "OrphanChanged")
        val result = repository.applyRemoteSessionPayloadBatch(listOf(orphanPayload, valid))

        assertEquals(1, result.failed)
        assertEquals(1, result.inserted)
        // L'entry valida è stata comunque inserita
        assertNotNull(db.historyEntryRemoteRefDao().getByRemoteId(valid.remoteId))
    }

    @Test
    fun `applyRemoteSessionPayload new entry is visible in user-visible history flow`() = runTest {
        val payload = remotePayload(supplier = "VisibleSupplier", timestamp = "2026-04-15 14:00:00")
        repository.applyRemoteSessionPayload(payload)

        val entries = repository.getFilteredHistoryFlow(DateFilter.All).first()

        assertTrue(entries.any { it.supplier == "VisibleSupplier" })
    }

    // --- Test sync state locale minimo (task 009 / baseline conflitti) ---

    @Test
    fun `Inserted bridge has correct initial sync state`() = runTest {
        val payload = remotePayload()
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(0, ref.localChangeRevision)
        assertEquals(0, ref.lastSyncedLocalRevision)
        assertNotNull(ref.lastRemoteAppliedAt)
        assertEquals(payload.payloadFingerprint(), ref.lastRemotePayloadFingerprint)
    }

    @Test
    fun `Updated bridge has synced revision and updated fingerprint`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        repository.applyRemoteSessionPayload(remotePayload(remoteId = remoteId, supplier = "A"))

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!

        // Modifica locale payload-rilevante: entry diventa dirty
        repository.updateHistoryEntry(entry.copy(supplier = "Local"))

        val dirtyRef = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        assertEquals(1, dirtyRef.localChangeRevision)
        assertEquals(0, dirtyRef.lastSyncedLocalRevision)

        // Apply remoto con payload diverso: policy conservativa — salta se il locale è ancora "dirty"
        val newPayload = remotePayload(remoteId = remoteId, supplier = "B")
        val outcome = repository.applyRemoteSessionPayload(newPayload)

        assertEquals(RemoteSessionApplyOutcome.Skipped, outcome)
        val syncedRef = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        assertEquals(1, syncedRef.localChangeRevision)
        assertEquals(0, syncedRef.lastSyncedLocalRevision)
        val entryAfter = repository.getHistoryEntryByUid(syncedRef.historyEntryUid)!!
        assertEquals("Local", entryAfter.supplier)
    }

    @Test
    fun `localChangeRevision increments on payload-relevant local update after bridge creation`() = runTest {
        val payload = remotePayload(supplier = "Initial")
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(0, ref.localChangeRevision)

        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        repository.updateHistoryEntry(entry.copy(supplier = "Modified"))

        val updatedRef = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(1, updatedRef.localChangeRevision)
        // lastSyncedLocalRevision non cambia con le modifiche locali
        assertEquals(0, updatedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `040 localChangeRevision increments on complete only local update`() = runTest {
        val payload = remotePayload(
            data = listOf(
                listOf("barcode", "purchasePrice", "quantity"),
                listOf("AAA", "10", "1")
            ),
            sessionOverlay = SessionOverlay(
                editable = listOf(listOf("", ""), listOf("", "")),
                complete = listOf(false, false)
            )
        )
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        repository.updateHistoryEntry(entry.copy(complete = listOf(false, true)))

        val updatedRef = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(1, updatedRef.localChangeRevision)
        assertEquals(0, updatedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `localChangeRevision does not increment for non-payload-relevant changes`() = runTest {
        val payload = remotePayload()
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!

        // wasExported non è un campo payload: non deve incrementare la revisione
        repository.updateHistoryEntry(entry.copy(wasExported = true))

        val updatedRef = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(0, updatedRef.localChangeRevision)

        // syncStatus non è un campo payload: non deve incrementare la revisione
        repository.updateHistoryEntry(entry.copy(syncStatus = SyncStatus.SYNCED_SUCCESSFULLY))

        val refAfterSync = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        assertEquals(0, refAfterSync.localChangeRevision)
    }

    @Test
    fun `state machine allineato after Inserted`() = runTest {
        val payload = remotePayload()
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        // allineato: localChangeRevision == lastSyncedLocalRevision
        assertEquals(ref.localChangeRevision, ref.lastSyncedLocalRevision)
        assertNotNull(ref.lastRemoteAppliedAt)
    }

    @Test
    fun `state machine dirty locale after payload-relevant local change`() = runTest {
        val payload = remotePayload(data = listOf(listOf("barcode"), listOf("AAA")))
        repository.applyRemoteSessionPayload(payload)

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!

        repository.updateHistoryEntry(entry.copy(data = listOf(listOf("barcode"), listOf("BBB"))))

        val dirtyRef = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        // dirty: localChangeRevision > lastSyncedLocalRevision
        assertTrue(dirtyRef.localChangeRevision > dirtyRef.lastSyncedLocalRevision)
    }

    @Test
    fun `fast-path Skipped does not modify bridge state`() = runTest {
        val payload = remotePayload()
        repository.applyRemoteSessionPayload(payload) // Inserted: fingerprint settato

        val refBefore = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!

        val outcome = repository.applyRemoteSessionPayload(payload) // stesso payload → Skipped fast-path
        assertEquals(RemoteSessionApplyOutcome.Skipped, outcome)

        val refAfter = db.historyEntryRemoteRefDao().getByRemoteId(payload.remoteId)!!
        // Bridge immutato
        assertEquals(refBefore.localChangeRevision, refAfter.localChangeRevision)
        assertEquals(refBefore.lastSyncedLocalRevision, refAfter.lastSyncedLocalRevision)
        assertEquals(refBefore.lastRemotePayloadFingerprint, refAfter.lastRemotePayloadFingerprint)
        assertEquals(refBefore.lastRemoteAppliedAt, refAfter.lastRemoteAppliedAt)
    }

    @Test
    fun `applyRemoteSessionPayload skips inbound when local payload edits are still pending sync`() = runTest {
        val remoteId = java.util.UUID.randomUUID().toString()
        val original = remotePayload(remoteId = remoteId, supplier = "Original")
        repository.applyRemoteSessionPayload(original) // Inserted

        val ref = db.historyEntryRemoteRefDao().getByRemoteId(remoteId)!!
        val entry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!

        repository.updateHistoryEntry(entry.copy(supplier = "LocalChange"))

        // Remote re-invia il payload precedente: non sovrascrivere silenziosamente il locale dirty
        val outcome = repository.applyRemoteSessionPayload(original)
        assertEquals(RemoteSessionApplyOutcome.Skipped, outcome)

        val updatedEntry = repository.getHistoryEntryByUid(ref.historyEntryUid)!!
        assertEquals("LocalChange", updatedEntry.supplier)
    }

    @Test
    fun `addProduct registers catalog cloud pending work`() = runTest {
        repository.addProduct(
            Product(
                barcode = "catalog-cloud-pending-1",
                productName = "Pending cloud"
            )
        )
        assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `132 catalog bootstrap is required when history lookups exist but products are empty`() = runTest {
        db.supplierDao().insert(Supplier(name = "T102 Supplier"))
        db.categoryDao().insert(Category(name = "T102 Category"))

        assertTrue(repository.shouldRunCatalogBootstrap("owner-task-132"))
    }

    @Test
    fun `syncCatalogWithRemote pushes product prices when product_remote_refs exists`() = runTest {
        val priceRemote = RecordingPriceRemote016()
        repository.addProduct(
            Product(
                barcode = "price-push-1",
                productName = "P",
                purchasePrice = 3.0,
                retailPrice = 4.0
            )
        )
        val p = repository.findProductByBarcode("price-push-1")!!
        db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs WHERE productId = ${p.id}")
        db.productRemoteRefDao().insert(
            ProductRemoteRef(productId = p.id, remoteId = "00000000-0000-4000-8000-0000000000aa")
        )
        val result = repository.syncCatalogWithRemote(FakeCatalogRemote016(), priceRemote, "00000000-0000-4000-8000-0000000000bb")
        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertTrue(summary.pushedProductPrices >= 1)
        assertFalse(summary.priceSyncFailed)
        assertTrue(priceRemote.upsertBatches.isNotEmpty())
        val totalUpserted = priceRemote.upsertBatches.sumOf { it.size }
        assertTrue(totalUpserted >= 2)
        val bridgeDao = db.productPriceRemoteRefDao()
        val purchase = repository.getPriceSeries(p.id, "PURCHASE").first().first()
        assertNotNull(bridgeDao.getByProductPriceId(purchase.id))
    }

    @Test
    fun `pull product price links bridge when local business key already exists`() = runTest {
        val priceRemote = RecordingPriceRemote016()
        repository.addProduct(
            Product(
                barcode = "price-pull-dedup",
                productName = "D",
                purchasePrice = 5.0,
                retailPrice = 6.0
            )
        )
        val p = repository.findProductByBarcode("price-pull-dedup")!!
        val prodRemote = "00000000-0000-4000-8000-0000000000cc"
        db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs WHERE productId = ${p.id}")
        db.productRemoteRefDao().insert(ProductRemoteRef(productId = p.id, remoteId = prodRemote))
        val purchase = repository.getPriceSeries(p.id, "PURCHASE").first().first()
        val eff = purchase.effectiveAt
        priceRemote.fetchRows = listOf(
            InventoryProductPriceRow(
                id = "00000000-0000-4000-8000-0000000000dd",
                ownerUserId = "00000000-0000-4000-8000-0000000000ee",
                productId = prodRemote,
                type = "PURCHASE",
                price = purchase.price,
                effectiveAt = eff,
                source = "MANUAL",
                note = null,
                createdAt = eff
            )
        )
        val result = repository.syncCatalogWithRemote(FakeCatalogRemote016(), priceRemote, "00000000-0000-4000-8000-0000000000ee")
        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrThrow().pulledProductPrices)
        assertEquals(1, repository.getPriceSeries(p.id, "PURCHASE").first().size)
        assertEquals(
            "00000000-0000-4000-8000-0000000000dd",
            db.productPriceRemoteRefDao().getByProductPriceId(purchase.id)!!.remoteId
        )
    }

    @Test
    fun `syncCatalogWithRemote reports deferred prices when product has no remote ref`() = runTest {
        val priceRemote = RecordingPriceRemote016()
        val now = LocalDateTime.now().format(timestampFormatter)
        db.productDao().insert(
            Product(
                barcode = "def-1",
                productName = "X",
                purchasePrice = 1.0,
                retailPrice = 2.0
            )
        )
        val p = repository.findProductByBarcode("def-1")!!
        db.productPriceDao().insert(
            ProductPrice(
                productId = p.id,
                type = "PURCHASE",
                price = 1.0,
                effectiveAt = now,
                source = "MANUAL",
                createdAt = now
            )
        )
        db.productPriceDao().insert(
            ProductPrice(
                productId = p.id,
                type = "RETAIL",
                price = 2.0,
                effectiveAt = now,
                source = "MANUAL",
                createdAt = now
            )
        )
        val result = repository.syncCatalogWithRemote(FakeCatalogRemote016(), priceRemote, "00000000-0000-4000-8000-0000000000ff")
        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertTrue(summary.deferredProductPricesNoProductRef >= 2)
        assertTrue(summary.pushedProductPrices >= 2)
        val purchase = repository.getPriceSeries(p.id, "PURCHASE").first().first()
        val retail = repository.getPriceSeries(p.id, "RETAIL").first().first()
        assertNotNull(db.productRemoteRefDao().getByProductId(p.id))
        assertNotNull(db.productPriceRemoteRefDao().getByProductPriceId(purchase.id))
        assertNotNull(db.productPriceRemoteRefDao().getByProductPriceId(retail.id))
    }

    @Test
    fun `021 bootstrap on empty Room with populated cloud materializes catalog prices and bridges`() = runTest {
        val owner = OWNER_021
        val bundle = bootstrapBundle021(owner)
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(bootstrapPurchasePrice021(owner))
        }

        val result = repository.syncCatalogWithRemote(
            FakeCatalogRemote016(bundle),
            priceRemote,
            owner
        )

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pulledSuppliers)
        assertEquals(1, summary.pulledCategories)
        assertEquals(1, summary.pulledProducts)
        assertEquals(1, summary.pulledProductPrices)
        assertEquals(0, summary.pushedProductPrices)
        assertFalse(summary.priceSyncFailed)
        val supplier = repository.getAllSuppliers().single()
        val category = repository.getAllCategories().single()
        val product = repository.findProductByBarcode(BOOTSTRAP_BARCODE_021)!!
        val purchaseHistory = repository.getPriceSeries(product.id, "PURCHASE").first()
        assertEquals("Bootstrap Supplier 021", supplier.name)
        assertEquals("Bootstrap Category 021", category.name)
        assertEquals(supplier.id, product.supplierId)
        assertEquals(category.id, product.categoryId)
        assertEquals(1, purchaseHistory.size)
        assertEquals(12.34, purchaseHistory.single().price, 0.0001)
        assertEquals(BOOTSTRAP_SUPPLIER_REMOTE_021, db.supplierRemoteRefDao().getBySupplierId(supplier.id)!!.remoteId)
        assertEquals(BOOTSTRAP_CATEGORY_REMOTE_021, db.categoryRemoteRefDao().getByCategoryId(category.id)!!.remoteId)
        assertEquals(BOOTSTRAP_PRODUCT_REMOTE_021, db.productRemoteRefDao().getByProductId(product.id)!!.remoteId)
        assertEquals(BOOTSTRAP_SUPPLIER_UPDATED_AT_021, db.supplierRemoteRefDao().getBySupplierId(supplier.id)!!.remoteUpdatedAt)
        assertEquals(BOOTSTRAP_CATEGORY_UPDATED_AT_021, db.categoryRemoteRefDao().getByCategoryId(category.id)!!.remoteUpdatedAt)
        assertEquals(BOOTSTRAP_PRODUCT_UPDATED_AT_021, db.productRemoteRefDao().getByProductId(product.id)!!.remoteUpdatedAt)
        assertEquals(BOOTSTRAP_PRICE_REMOTE_021, db.productPriceRemoteRefDao().getByProductPriceId(purchaseHistory.single().id)!!.remoteId)
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `021 reinstall with same account and populated cloud is equivalent to empty Room bootstrap`() = runTest {
        val owner = OWNER_021
        val remote = FakeCatalogRemote016(bootstrapBundle021(owner))
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(bootstrapPurchasePrice021(owner))
        }

        val result = repository.syncCatalogWithRemote(remote, priceRemote, owner)

        assertTrue(result.isSuccess)
        assertEquals(1, repository.getAllSuppliers().size)
        assertEquals(1, repository.getAllCategories().size)
        assertEquals(1, repository.getAllProducts().size)
        assertEquals(1, repository.getPriceSeries(repository.findProductByBarcode(BOOTSTRAP_BARCODE_021)!!.id, "PURCHASE").first().size)
        assertEquals(0, db.pendingCatalogTombstoneDao().count())
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `021 second manual refresh after bootstrap is idempotent without duplicated catalog or prices`() = runTest {
        val owner = OWNER_021
        val remote = FakeCatalogRemote016(bootstrapBundle021(owner))
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(bootstrapPurchasePrice021(owner))
        }

        val first = repository.syncCatalogWithRemote(remote, priceRemote, owner)
        assertTrue(first.isSuccess)
        val product = repository.findProductByBarcode(BOOTSTRAP_BARCODE_021)!!
        val firstPriceId = repository.getPriceSeries(product.id, "PURCHASE").first().single().id

        val second = repository.syncCatalogWithRemote(remote, priceRemote, owner)

        assertTrue(second.isSuccess)
        val summary = second.getOrThrow()
        assertEquals(0, summary.pushedSuppliers)
        assertEquals(0, summary.pushedCategories)
        assertEquals(0, summary.pushedProducts)
        assertEquals(0, summary.pulledSuppliers)
        assertEquals(0, summary.pulledCategories)
        assertEquals(0, summary.pulledProducts)
        assertEquals(0, summary.pulledProductPrices)
        assertEquals(0, summary.pushedProductPrices)
        assertFalse(summary.priceSyncFailed)
        assertEquals(1, repository.getAllSuppliers().size)
        assertEquals(1, repository.getAllCategories().size)
        assertEquals(1, repository.getAllProducts().size)
        assertEquals(listOf(firstPriceId), repository.getPriceSeries(product.id, "PURCHASE").first().map { it.id })
        assertTrue(priceRemote.upsertBatches.isEmpty())
    }

    @Test
    fun `042 incremental catalog push evaluates only dirty product candidates`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000420"
        repeat(3) { index ->
            db.productDao().insert(
                Product(
                    barcode = "042-incremental-$index",
                    productName = "Incremental Product $index",
                    purchasePrice = 10.0 + index,
                    retailPrice = 20.0 + index
                )
            )
        }
        val remote = FakeCatalogRemote016()

        val first = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            owner
        )

        assertTrue(first.isSuccess)
        assertEquals(3, first.getOrThrow().pushedProducts)
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())

        val noopProgress = mutableListOf<CatalogSyncProgressState>()
        val productCallsAfterFirst = remote.productUpsertCallCount
        val second = repository.syncCatalogWithRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { noopProgress.add(it) }
        )

        assertTrue(second.isSuccess)
        assertEquals(0, second.getOrThrow().pushedProducts)
        assertEquals(productCallsAfterFirst, remote.productUpsertCallCount)
        assertEquals(
            0,
            noopProgress.last { it.stage == CatalogSyncStage.PUSH_PRODUCTS }.total
        )

        val dirtyProduct = repository.findProductByBarcode("042-incremental-1")!!
        db.productRemoteRefDao().incrementLocalRevision(dirtyProduct.id)

        val dirtyProgress = mutableListOf<CatalogSyncProgressState>()
        val productCallsBeforeDirtyPush = remote.productUpsertCallCount
        val fetchCallsBeforeDirtyPush = remote.fetchCount
        val third = repository.syncCatalogWithRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { dirtyProgress.add(it) }
        )

        assertTrue(third.isSuccess)
        assertEquals(1, third.getOrThrow().pushedProducts)
        assertEquals(productCallsBeforeDirtyPush + 1, remote.productUpsertCallCount)
        // Dirty locali gia' allineati in passato non devono pagare una fetch extra di realign:
        // resta solo il pull catalogo finale.
        assertEquals(fetchCallsBeforeDirtyPush + 1, remote.fetchCount)
        assertEquals(
            1,
            dirtyProgress.first { it.stage == CatalogSyncStage.PUSH_PRODUCTS }.total
        )
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
    }

    @Test
    fun `021 price remote not configured still completes catalog bootstrap`() = runTest {
        val owner = OWNER_021
        val priceRemote = RecordingPriceRemote016(configured = false).apply {
            failIfCalled = true
        }

        val result = repository.syncCatalogWithRemote(
            FakeCatalogRemote016(bootstrapBundle021(owner)),
            priceRemote,
            owner
        )

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pulledProducts)
        assertEquals(0, summary.pulledProductPrices)
        assertEquals(0, summary.pushedProductPrices)
        assertFalse(summary.priceSyncFailed)
        assertNotNull(repository.findProductByBarcode(BOOTSTRAP_BARCODE_021))
        assertEquals(0, priceRemote.fetchCount)
        assertTrue(priceRemote.upsertBatches.isEmpty())
    }

    @Test
    fun `021 aligned catalog with zero remote price rows does not become price failure`() = runTest {
        val owner = OWNER_021
        val result = repository.syncCatalogWithRemote(
            FakeCatalogRemote016(bootstrapBundle021(owner)),
            RecordingPriceRemote016(),
            owner
        )

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pulledProducts)
        assertEquals(0, summary.pulledProductPrices)
        assertEquals(0, summary.pushedProductPrices)
        assertFalse(summary.priceSyncFailed)
        val product = repository.findProductByBarcode(BOOTSTRAP_BARCODE_021)!!
        assertTrue(repository.getPriceSeries(product.id, "PURCHASE").first().isEmpty())
    }

    @Test
    fun `021 price sync failure preserves catalog apply and manual retry pulls prices`() = runTest {
        val owner = OWNER_021
        val remote = FakeCatalogRemote016(bootstrapBundle021(owner))
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(bootstrapPurchasePrice021(owner))
            failNextFetch = IOException("price network")
        }

        val first = repository.syncCatalogWithRemote(remote, priceRemote, owner)

        assertTrue(first.isSuccess)
        assertTrue(first.getOrThrow().priceSyncFailed)
        val product = repository.findProductByBarcode(BOOTSTRAP_BARCODE_021)!!
        assertTrue(repository.getPriceSeries(product.id, "PURCHASE").first().isEmpty())
        assertNotNull(db.productRemoteRefDao().getByProductId(product.id))

        val second = repository.syncCatalogWithRemote(remote, priceRemote, owner)

        assertTrue(second.isSuccess)
        val summary = second.getOrThrow()
        assertFalse(summary.priceSyncFailed)
        assertEquals(1, summary.pulledProductPrices)
        assertEquals(1, repository.getPriceSeries(product.id, "PURCHASE").first().size)
    }

    @Test
    fun `021 drain tombstone failure aborts then manual retry drains and applies catalog once`() = runTest {
        val owner = OWNER_021
        val local = repository.addSupplier("Retry Tombstone 021")!!
        val tombstoneRemoteId = "00000000-0000-4000-8000-000000000219"
        db.openHelper.writableDatabase.execSQL("DELETE FROM supplier_remote_refs WHERE supplierId = ${local.id}")
        db.supplierRemoteRefDao().insert(SupplierRemoteRef(supplierId = local.id, remoteId = tombstoneRemoteId))
        repository.deleteCatalogEntry(
            CatalogEntityKind.SUPPLIER,
            local.id,
            CatalogDeleteStrategy.DeleteIfUnused
        )
        val remote = FakeCatalogRemote016(bootstrapBundle021(owner)).apply {
            failNextSupplierTombstone = IOException("network")
        }

        val first = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(), owner)

        assertTrue(first.isFailure)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, repository.getAllProducts().size)
        val pendingAfterFailure = db.pendingCatalogTombstoneDao().listPendingOrdered().single()
        assertEquals(1, pendingAfterFailure.attemptCount)

        val second = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(), owner)

        assertTrue(second.isSuccess)
        assertEquals(0, db.pendingCatalogTombstoneDao().count())
        assertEquals(1, remote.supplierTombstones.size)
        assertEquals(tombstoneRemoteId, remote.supplierTombstones.single().id)
        assertEquals(1, remote.fetchCount)
        assertEquals(1, repository.getAllProducts().size)

        val third = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(), owner)

        assertTrue(third.isSuccess)
        assertEquals(2, remote.fetchCount)
        assertEquals(1, repository.getAllProducts().size)
        assertEquals(0, third.getOrThrow().pulledProducts)
    }

    /**
     * D-022-T0 (obbligatorio): bundle aggregato equivalente a catalogo multipagina — fornitori/categorie/prodotti
     * “in coda” per ordinamento `id` e prezzi remoti che referenziano solo il prodotto tardivo.
     * Verifica che, dopo fetch catalogo completo + apply + pull prezzi, non compaia un falso positivo
     * [CatalogSyncSummary.skippedProductPricesPullNoProductRef] dovuto a catalogo incompleto.
     */
    @Test
    fun `D-022-T0 late catalog rows and prices only for last product no false skipped price refs`() = runTest {
        val owner = "00000000-0000-4000-8000-0000000000d0"
        val supplierEarlyId = "10000000-0000-4000-8000-000000000001"
        val categoryEarlyId = "20000000-0000-4000-8000-000000000001"
        val supplierLateId = "ffffffff-ffff-4fff-8fff-fffffffffff1"
        val categoryLateId = "ffffffff-ffff-4fff-8fff-fffffffffff2"
        val productEarlyId = "30000000-0000-4000-8000-000000000001"
        val productLateId = "ffffffff-ffff-4fff-8fff-fffffffffff3"
        val bundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(id = supplierEarlyId, ownerUserId = owner, name = "Early S"),
                InventorySupplierRow(id = supplierLateId, ownerUserId = owner, name = "Late S")
            ),
            categories = listOf(
                InventoryCategoryRow(id = categoryEarlyId, ownerUserId = owner, name = "Early C"),
                InventoryCategoryRow(id = categoryLateId, ownerUserId = owner, name = "Late C")
            ),
            products = listOf(
                InventoryProductRow(
                    id = productEarlyId,
                    ownerUserId = owner,
                    barcode = "022-page-a",
                    productName = "Early row",
                    supplierId = supplierEarlyId,
                    categoryId = categoryEarlyId,
                    purchasePrice = 1.0,
                    retailPrice = 2.0
                ),
                InventoryProductRow(
                    id = productLateId,
                    ownerUserId = owner,
                    barcode = "022-page-b",
                    productName = "Late row",
                    supplierId = supplierLateId,
                    categoryId = categoryLateId,
                    purchasePrice = 10.0,
                    retailPrice = 20.0
                )
            )
        )
        val eff = "2026-04-18 12:00:00"
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = "40000000-0000-4000-8000-000000000001",
                    ownerUserId = owner,
                    productId = productLateId,
                    type = "PURCHASE",
                    price = 9.5,
                    effectiveAt = eff,
                    source = "CLOUD",
                    note = null,
                    createdAt = eff
                )
            )
        }
        val result = repository.syncCatalogWithRemote(FakeCatalogRemote016(bundle), priceRemote, owner)
        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(
            "catalog completo deve risolvere product_remote_refs per il prezzo tardivo",
            0,
            summary.skippedProductPricesPullNoProductRef
        )
        assertFalse(summary.priceSyncFailed)
        assertEquals(1, summary.pulledProductPrices)
        val lateLocal = repository.findProductByBarcode("022-page-b")!!
        assertEquals("Late S", repository.getSupplierById(lateLocal.supplierId!!)!!.name)
        assertEquals("Late C", repository.getCategoryById(lateLocal.categoryId!!)!!.name)
        assertNotNull(db.productPriceRemoteRefDao().getByRemoteId("40000000-0000-4000-8000-000000000001"))
    }

    @Test
    fun `019 delete supplier with remote ref enqueues tombstone and sync drains it`() = runTest {
        val s = repository.addSupplier("Tomb supplier019")!!
        val rid = "00000000-0000-4000-8000-000000000099"
        db.openHelper.writableDatabase.execSQL("DELETE FROM supplier_remote_refs WHERE supplierId = ${s.id}")
        db.supplierRemoteRefDao().insert(SupplierRemoteRef(supplierId = s.id, remoteId = rid))
        repository.deleteCatalogEntry(
            CatalogEntityKind.SUPPLIER,
            s.id,
            CatalogDeleteStrategy.DeleteIfUnused
        )
        assertNull(repository.getSupplierById(s.id))
        val pending = db.pendingCatalogTombstoneDao().listPendingOrdered()
        assertEquals(1, pending.size)
        assertEquals(PendingCatalogTombstoneEntityTypes.SUPPLIER, pending[0].entityType)
        assertEquals(rid, pending[0].remoteId)
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val owner = "00000000-0000-4000-8000-0000000000aa"
        val result = repository.syncCatalogWithRemote(remote, priceRemote, owner)
        assertTrue(result.isSuccess)
        assertEquals(0, db.pendingCatalogTombstoneDao().count())
        assertEquals(1, remote.supplierTombstones.size)
        assertEquals(rid, remote.supplierTombstones[0].id)
        assertEquals(owner, remote.supplierTombstones[0].ownerUserId)
    }

    @Test
    fun `019 tombstone outbox dedup unique entity type and remote id`() = runTest {
        db.withTransaction {
            val dao = db.pendingCatalogTombstoneDao()
            dao.insert(
                PendingCatalogTombstone(
                    entityType = PendingCatalogTombstoneEntityTypes.PRODUCT,
                    remoteId = "00000000-0000-4000-8000-00000000ded1",
                    enqueuedAtMs = 1L,
                    attemptCount = 0
                )
            )
            dao.insert(
                PendingCatalogTombstone(
                    entityType = PendingCatalogTombstoneEntityTypes.PRODUCT,
                    remoteId = "00000000-0000-4000-8000-00000000ded1",
                    enqueuedAtMs = 2L,
                    attemptCount = 0
                )
            )
        }
        assertEquals(1, db.pendingCatalogTombstoneDao().count())
    }

    @Test
    fun `019 drain failure increments attempt count and leaves row`() = runTest {
        db.pendingCatalogTombstoneDao().insert(
            PendingCatalogTombstone(
                entityType = PendingCatalogTombstoneEntityTypes.SUPPLIER,
                remoteId = "00000000-0000-4000-8000-00000000bad1",
                enqueuedAtMs = 1L,
                attemptCount = 0
            )
        )
        val remote = FakeCatalogRemote016().apply {
            failNextSupplierTombstone = IOException("network")
        }
        val result = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(),
            "00000000-0000-4000-8000-0000000000bb"
        )
        assertTrue(result.isFailure)
        val row = db.pendingCatalogTombstoneDao().listPendingOrdered().single()
        assertEquals(1, row.attemptCount)
    }

    @Test
    fun `019 inbound tombstone without bridge does not delete local suppliers`() = runTest {
        repository.addSupplier("Local only")!!
        val before = repository.getAllSuppliers().size
        val bundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(
                    id = "00000000-0000-4000-8000-00000000dead",
                    ownerUserId = "00000000-0000-4000-8000-000000000001",
                    name = "Ghost",
                    deletedAt = "2026-04-18T10:00:00Z"
                )
            ),
            categories = emptyList(),
            products = emptyList()
        )
        val remote = FakeCatalogRemote016(bundle)
        val result = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(),
            "00000000-0000-4000-8000-000000000002"
        )
        assertTrue(result.isSuccess)
        assertEquals(before, repository.getAllSuppliers().size)
    }

    @Test
    fun `019 deleteProduct with remote ref enqueues product tombstone`() = runTest {
        var catalogChangeCount = 0
        repository.onCatalogChanged = {
            catalogChangeCount++
        }
        repository.addProduct(
            Product(barcode = "tomb-p1", productName = "P")
        )
        val p = repository.findProductByBarcode("tomb-p1")!!
        val rid = "00000000-0000-4000-8000-00000000cafe"
        db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs WHERE productId = ${p.id}")
        db.productRemoteRefDao().insert(ProductRemoteRef(productId = p.id, remoteId = rid))
        repository.deleteProduct(p)
        assertNull(repository.findProductByBarcode("tomb-p1"))
        val pending = db.pendingCatalogTombstoneDao().listPendingOrdered()
        assertEquals(1, pending.size)
        assertEquals(PendingCatalogTombstoneEntityTypes.PRODUCT, pending[0].entityType)
        assertEquals(rid, pending[0].remoteId)
        assertNull(pending.single().expectedUpdatedAt)
        assertEquals("missing_revision", pending.single().archiveBlock)
        assertEquals(1, catalogChangeCount)
    }

    // --- Pending breakdown snapshot (task 030, repository-first) ---

    @Test
    fun `030 getCatalogCloudPendingBreakdown reflects tombstone and aggregate price counts`() = runTest {
        val empty = repository.getCatalogCloudPendingBreakdown()
        assertEquals(0, empty.pendingCatalogTombstones)
        assertEquals(0, empty.productPricesPendingPriceBridge)
        assertEquals(0, empty.productPricesBlockedWithoutProductRemote)
        assertEquals(0, empty.suppliersMissingRemoteRef)
        assertEquals(0, empty.categoriesMissingRemoteRef)
        assertEquals(0, empty.productsMissingRemoteRef)
        assertFalse(empty.hasTombstoneOrPriceRelatedPending)
        assertFalse(empty.hasCatalogBridgeGaps)
        assertFalse(empty.hasAnyPendingBreakdown)
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())

        db.pendingCatalogTombstoneDao().insert(
            PendingCatalogTombstone(
                entityType = PendingCatalogTombstoneEntityTypes.SUPPLIER,
                remoteId = "00000000-0000-4000-8000-000000000301",
                enqueuedAtMs = 1L
            )
        )
        val withTomb = repository.getCatalogCloudPendingBreakdown()
        assertEquals(1, withTomb.pendingCatalogTombstones)
        assertEquals(0, withTomb.productPricesPendingPriceBridge)
        assertEquals(0, withTomb.productPricesBlockedWithoutProductRemote)
        assertEquals(0, withTomb.suppliersMissingRemoteRef)
        assertEquals(0, withTomb.categoriesMissingRemoteRef)
        assertEquals(0, withTomb.productsMissingRemoteRef)
        assertTrue(withTomb.hasTombstoneOrPriceRelatedPending)
        assertTrue(withTomb.hasAnyPendingBreakdown)

        repository.addProduct(
            Product(
                barcode = "bd-price-bridge",
                productName = "Price bridge",
                purchasePrice = 10.0,
                retailPrice = 12.0
            )
        )
        val withPriceBridgePending = repository.getCatalogCloudPendingBreakdown()
        assertEquals(1, withPriceBridgePending.pendingCatalogTombstones)
        assertEquals(2, withPriceBridgePending.productPricesPendingPriceBridge)
        assertEquals(0, withPriceBridgePending.productPricesBlockedWithoutProductRemote)
        assertEquals(0, withPriceBridgePending.suppliersMissingRemoteRef)
        assertEquals(0, withPriceBridgePending.categoriesMissingRemoteRef)
        assertEquals(0, withPriceBridgePending.productsMissingRemoteRef)

        db.productDao().insert(
            Product(
                barcode = "bd-price-blocked",
                productName = "Price blocked",
                purchasePrice = 20.0
            )
        )
        val blockedProduct = repository.findProductByBarcode("bd-price-blocked")!!
        db.productPriceDao().insert(
            ProductPrice(
                productId = blockedProduct.id,
                type = "PURCHASE",
                price = 20.0,
                effectiveAt = "2026-04-19 10:00:00",
                source = "MANUAL",
                createdAt = "2026-04-19 10:00:00"
            )
        )
        val withBlockedPrice = repository.getCatalogCloudPendingBreakdown()
        assertEquals(1, withBlockedPrice.pendingCatalogTombstones)
        assertEquals(2, withBlockedPrice.productPricesPendingPriceBridge)
        assertEquals(1, withBlockedPrice.productPricesBlockedWithoutProductRemote)
        assertEquals(0, withBlockedPrice.suppliersMissingRemoteRef)
        assertEquals(0, withBlockedPrice.categoriesMissingRemoteRef)
        assertEquals(1, withBlockedPrice.productsMissingRemoteRef)
        assertTrue(withBlockedPrice.hasCatalogBridgeGaps)
        assertTrue(withBlockedPrice.hasTombstoneOrPriceRelatedPending)
        assertTrue(withBlockedPrice.hasAnyPendingBreakdown)
    }

    @Test
    fun `032 breakdown surfaces local catalog rows missing remote refs and sync reconciles them`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000320"
        val supplierId = db.supplierDao().insert(Supplier(name = "Bridge Gap Supplier 032"))
        val categoryId = db.categoryDao().insert(Category(name = "Bridge Gap Category 032"))
        db.productDao().insert(
            Product(
                barcode = "bridge-gap-032",
                productName = "Bridge Gap Product 032",
                supplierId = supplierId,
                categoryId = categoryId,
                stockQuantity = 3.0
            )
        )
        val product = repository.findProductByBarcode("bridge-gap-032")!!

        val before = repository.getCatalogCloudPendingBreakdown()
        assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
        assertEquals(1, before.suppliersMissingRemoteRef)
        assertEquals(1, before.categoriesMissingRemoteRef)
        assertEquals(1, before.productsMissingRemoteRef)
        assertFalse(before.hasTombstoneOrPriceRelatedPending)
        assertTrue(before.hasCatalogBridgeGaps)
        assertTrue(before.hasAnyPendingBreakdown)

        val remote = FakeCatalogRemote016()
        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(), owner)

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pushedSuppliers)
        assertEquals(1, summary.pushedCategories)
        assertEquals(1, summary.pushedProducts)
        assertNotNull(db.supplierRemoteRefDao().getBySupplierId(supplierId))
        assertNotNull(db.categoryRemoteRefDao().getByCategoryId(categoryId))
        assertNotNull(db.productRemoteRefDao().getByProductId(product.id))
        val after = repository.getCatalogCloudPendingBreakdown()
        assertEquals(0, after.suppliersMissingRemoteRef)
        assertEquals(0, after.categoriesMissingRemoteRef)
        assertEquals(0, after.productsMissingRemoteRef)
        assertFalse(after.hasCatalogBridgeGaps)
        assertFalse(after.hasAnyPendingBreakdown)
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `114 prune removes clean local product when remote id missing from fetched bundle`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001140"
        val vanishedRemoteId = "00000000-0000-4000-8000-000000001141"
        db.productDao().insert(
            Product(
                barcode = "prune-114",
                productName = "Prune Product 114",
                stockQuantity = 1.0
            )
        )
        val productId = repository.findProductByBarcode("prune-114")!!.id
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = productId,
                remoteId = vanishedRemoteId,
                localChangeRevision = 0,
                lastSyncedLocalRevision = 0,
                lastRemoteAppliedAt = 1L,
                lastRemotePayloadFingerprint = "test-clean-prune-114"
            )
        )

        val remote = FakeCatalogRemote016()
        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(), owner)

        assertTrue(result.isSuccess)
        assertNull(db.productDao().getById(productId))
        val summary = result.getOrThrow()
        assertEquals(1, summary.prunedProducts)
        assertEquals(0, summary.remoteActiveProducts)
    }

    @Test
    fun `114 prune skips scoped remote snapshots`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001142"
        val existingRemoteId = "00000000-0000-4000-8000-000000001143"
        db.productDao().insert(
            Product(
                barcode = "prune-114-scoped",
                productName = "Prune Product 114 Scoped",
                stockQuantity = 1.0
            )
        )
        val productId = repository.findProductByBarcode("prune-114-scoped")!!.id
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = productId,
                remoteId = existingRemoteId,
                localChangeRevision = 0,
                lastSyncedLocalRevision = 0
            )
        )

        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = emptyList(),
                isCompleteSnapshot = false
            )
        )
        val result = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            owner
        )

        assertTrue(result.isSuccess)
        assertNotNull(db.productDao().getById(productId))
        val summary = result.getOrThrow()
        assertFalse(summary.fullCatalogFetch)
        assertEquals("scoped_catalog_snapshot", summary.incrementalRemoteNotVerifiableReason)
        assertEquals(0, summary.prunedProducts)
    }

    @Test
    fun `114 prune skips clean product with pending tombstone`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001144"
        val existingRemoteId = "00000000-0000-4000-8000-000000001145"
        db.productDao().insert(
            Product(
                barcode = "prune-114-pending",
                productName = "Prune Product 114 Pending",
                stockQuantity = 1.0
            )
        )
        val productId = repository.findProductByBarcode("prune-114-pending")!!.id
        db.productRemoteRefDao().insert(
            ProductRemoteRef(
                productId = productId,
                remoteId = existingRemoteId,
                localChangeRevision = 0,
                lastSyncedLocalRevision = 0
            )
        )
        db.pendingCatalogTombstoneDao().insert(
            PendingCatalogTombstone(
                entityType = PendingCatalogTombstoneEntityTypes.PRODUCT,
                remoteId = existingRemoteId,
                enqueuedAtMs = 1_777_777_777_000
            )
        )

        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = emptyList(),
                isCompleteSnapshot = true
            )
        )
        val result = repository.pullCatalogBootstrapFromRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            CatalogSyncProgressReporter { }
        )

        assertTrue(result.isSuccess)
        assertNotNull(db.productDao().getById(productId))
        assertEquals(0, result.getOrThrow().prunedProducts)
    }

    @Test
    fun `041 realign links local rows to existing remote ids before push when bridge missing`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000410"
        val remoteSupplierId = "00000000-0000-4000-8000-000000000411"
        val remoteCategoryId = "00000000-0000-4000-8000-000000000412"
        val remoteProductId = "00000000-0000-4000-8000-000000000413"

        val supplierId = db.supplierDao().insert(Supplier(name = "Shared Supplier 041"))
        val categoryId = db.categoryDao().insert(Category(name = "Shared Category 041"))
        db.productDao().insert(
            Product(
                barcode = "shared-barcode-041",
                productName = "Shared Product 041",
                purchasePrice = 10.0,
                retailPrice = 15.0,
                supplierId = supplierId,
                categoryId = categoryId,
                stockQuantity = 3.0
            )
        )
        val localProduct = repository.findProductByBarcode("shared-barcode-041")!!

        val remoteBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(id = remoteSupplierId, ownerUserId = owner, name = "Shared Supplier 041")
            ),
            categories = listOf(
                InventoryCategoryRow(id = remoteCategoryId, ownerUserId = owner, name = "Shared Category 041")
            ),
            products = listOf(
                InventoryProductRow(
                    id = remoteProductId,
                    ownerUserId = owner,
                    barcode = "shared-barcode-041",
                    productName = "Shared Product 041",
                    purchasePrice = 10.0,
                    retailPrice = 15.0,
                    supplierId = remoteSupplierId,
                    categoryId = remoteCategoryId,
                    stockQuantity = 3.0
                )
            )
        )
        val remote = FakeCatalogRemote016(remoteBundle)

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)

        assertTrue(result.isSuccess)
        val supplierRef = db.supplierRemoteRefDao().getBySupplierId(supplierId)
        val categoryRef = db.categoryRemoteRefDao().getByCategoryId(categoryId)
        val productRef = db.productRemoteRefDao().getByProductId(localProduct.id)
        assertNotNull(supplierRef)
        assertNotNull(categoryRef)
        assertNotNull(productRef)
        // Bridge must reuse the remote id discovered via realign, not a freshly minted UUID.
        assertEquals(remoteSupplierId, supplierRef!!.remoteId)
        assertEquals(remoteCategoryId, categoryRef!!.remoteId)
        assertEquals(remoteProductId, productRef!!.remoteId)
        // Realign marked the bridges as already synced with the remote fingerprint,
        // so a subsequent push does not attempt any upsert for these rows.
        val summary = result.getOrThrow()
        assertEquals(0, summary.pushedSuppliers)
        assertEquals(0, summary.pushedCategories)
        assertEquals(0, summary.pushedProducts)
        assertEquals(
            0,
            remote.upsertedSuppliers.sumOf { it.size } +
                remote.upsertedCategories.sumOf { it.size } +
                remote.upsertedProducts.sumOf { it.size }
        )
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `041 realign is no-op when there are no bridge gaps`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000420"
        val remote = FakeCatalogRemote016()
        val first = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)
        assertTrue(first.isSuccess)
        val fetchAfterFirst = remote.fetchCount

        val second = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)
        assertTrue(second.isSuccess)
        // Senza bridge gap il realign salta la fetch extra: incremento di una sola fetch.
        assertEquals(fetchAfterFirst + 1, remote.fetchCount)
    }

    @Test
    fun `041 realign normalizes whitespace and case on both sides to link pre-existing remote rows`() = runTest {
        // Scenario reale task 041: due device importano lo stesso Excel → stesso
        // whitespace/case nei dati; la partial UNIQUE remota `(owner, lower(name))` /
        // `(owner, barcode)` collide comunque, ma il realign deve agganciare i bridge
        // senza inviare nuove righe (niente 23505/409 al push).
        val owner = "00000000-0000-4000-8000-000000000430"
        val remoteSupplierId = "00000000-0000-4000-8000-000000000431"
        val remoteCategoryId = "00000000-0000-4000-8000-000000000432"
        val remoteProductId = "00000000-0000-4000-8000-000000000433"

        // Local: trailing whitespace sul supplier, case differente sulla category,
        // trailing whitespace sul barcode del prodotto — tutti match legittimi post-normalize.
        val supplierId = db.supplierDao().insert(Supplier(name = "Shared Supplier 041 "))
        val categoryId = db.categoryDao().insert(Category(name = "Shared Category 041"))
        db.productDao().insert(
            Product(
                barcode = "shared-barcode-041 ",
                productName = "Shared Product 041",
                purchasePrice = 10.0,
                retailPrice = 15.0,
                supplierId = supplierId,
                categoryId = categoryId,
                stockQuantity = 3.0
            )
        )
        val localProduct = repository.findProductByBarcode("shared-barcode-041 ")!!

        val remoteBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                // Stesso trailing space del locale ⇒ lower(trim)=lower(trim)="shared supplier 041".
                InventorySupplierRow(id = remoteSupplierId, ownerUserId = owner, name = "Shared Supplier 041 ")
            ),
            categories = listOf(
                // Case differente ma lower uguale ⇒ match post-normalize.
                InventoryCategoryRow(id = remoteCategoryId, ownerUserId = owner, name = "SHARED CATEGORY 041")
            ),
            products = listOf(
                InventoryProductRow(
                    id = remoteProductId,
                    ownerUserId = owner,
                    barcode = "shared-barcode-041 ",
                    productName = "Shared Product 041",
                    purchasePrice = 10.0,
                    retailPrice = 15.0,
                    supplierId = remoteSupplierId,
                    categoryId = remoteCategoryId,
                    stockQuantity = 3.0
                )
            )
        )
        val remote = FakeCatalogRemote016(remoteBundle)

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)
        assertTrue(result.isSuccess)

        val supplierRef = db.supplierRemoteRefDao().getBySupplierId(supplierId)
        val categoryRef = db.categoryRemoteRefDao().getByCategoryId(categoryId)
        val productRef = db.productRemoteRefDao().getByProductId(localProduct.id)
        assertNotNull(supplierRef)
        assertNotNull(categoryRef)
        assertNotNull(productRef)
        assertEquals(remoteSupplierId, supplierRef!!.remoteId)
        assertEquals(remoteCategoryId, categoryRef!!.remoteId)
        assertEquals(remoteProductId, productRef!!.remoteId)

        // Nessun push dopo il realign: niente superficie per 23505/409.
        val summary = result.getOrThrow()
        assertEquals(0, summary.pushedSuppliers)
        assertEquals(0, summary.pushedCategories)
        assertEquals(0, summary.pushedProducts)
        assertEquals(
            0,
            remote.upsertedSuppliers.sumOf { it.size } +
                remote.upsertedCategories.sumOf { it.size } +
                remote.upsertedProducts.sumOf { it.size }
        )
    }

    @Test
    fun `041 realign skips non-matching rows without creating bridges`() = runTest {
        // Se il remoto ha righe con nome/barcode totalmente differenti dal locale,
        // il realign non deve inventare bridge fantasma: tocca al push normale creare
        // righe nuove via `ensureXxxRefForPush`.
        val owner = "00000000-0000-4000-8000-000000000440"
        val remoteStaleSupplier = "00000000-0000-4000-8000-000000000441"

        val supplierId = db.supplierDao().insert(Supplier(name = "Real Local Supplier"))
        val remoteBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(id = remoteStaleSupplier, ownerUserId = owner, name = "Completely Different Remote")
            ),
            categories = emptyList(),
            products = emptyList()
        )
        val remote = FakeCatalogRemote016(remoteBundle)

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)
        assertTrue(result.isSuccess)

        val ref = db.supplierRemoteRefDao().getBySupplierId(supplierId)
        assertNotNull(ref)
        // Il bridge locale ha remoteId fresco, NON quello remoto "Completely Different Remote".
        assertFalse(ref!!.remoteId == remoteStaleSupplier)
        // Push ha creato una nuova riga remota per il supplier locale.
        assertEquals(1, result.getOrThrow().pushedSuppliers)
    }

    @Test
    fun `041 realign corrects stale local bridges before push`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000470"
        val remoteSupplierId = "00000000-0000-4000-8000-000000000471"
        val remoteCategoryId = "00000000-0000-4000-8000-000000000472"
        val remoteProductId = "00000000-0000-4000-8000-000000000473"
        val staleSupplierId = "00000000-0000-4000-8000-000000000474"
        val staleCategoryId = "00000000-0000-4000-8000-000000000475"
        val staleProductId = "00000000-0000-4000-8000-000000000476"

        val supplierId = db.supplierDao().insert(Supplier(name = "Stale Supplier 041"))
        val categoryId = db.categoryDao().insert(Category(name = "Stale Category 041"))
        db.productDao().insert(
            Product(
                barcode = "stale-barcode-041",
                productName = "Stale Product 041",
                supplierId = supplierId,
                categoryId = categoryId
            )
        )
        val product = repository.findProductByBarcode("stale-barcode-041")!!
        db.supplierRemoteRefDao().insert(SupplierRemoteRef(supplierId = supplierId, remoteId = staleSupplierId))
        db.categoryRemoteRefDao().insert(CategoryRemoteRef(categoryId = categoryId, remoteId = staleCategoryId))
        db.productRemoteRefDao().insert(ProductRemoteRef(productId = product.id, remoteId = staleProductId))

        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = listOf(
                    InventorySupplierRow(id = remoteSupplierId, ownerUserId = owner, name = "Stale Supplier 041")
                ),
                categories = listOf(
                    InventoryCategoryRow(id = remoteCategoryId, ownerUserId = owner, name = "Stale Category 041")
                ),
                products = listOf(
                    InventoryProductRow(
                        id = remoteProductId,
                        ownerUserId = owner,
                        barcode = "stale-barcode-041",
                        productName = "Stale Product 041",
                        supplierId = remoteSupplierId,
                        categoryId = remoteCategoryId
                    )
                )
            )
        )

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pushedSuppliers)
        assertEquals(1, summary.pushedCategories)
        assertEquals(1, summary.pushedProducts)
        assertEquals(remoteSupplierId, db.supplierRemoteRefDao().getBySupplierId(supplierId)!!.remoteId)
        assertEquals(remoteCategoryId, db.categoryRemoteRefDao().getByCategoryId(categoryId)!!.remoteId)
        assertEquals(remoteProductId, db.productRemoteRefDao().getByProductId(product.id)!!.remoteId)
        assertEquals(1, remote.supplierUpsertCallCount)
        assertEquals(1, remote.categoryUpsertCallCount)
        assertEquals(1, remote.productUpsertCallCount)
        assertEquals(remoteSupplierId, remote.upsertedSuppliers.single().single().id)
        assertEquals(remoteCategoryId, remote.upsertedCategories.single().single().id)
        assertEquals(remoteProductId, remote.upsertedProducts.single().single().id)
    }

    @Test
    fun `041 conflict 23505 recovers supplier category product bridges and retries once`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000450"
        val remoteSupplierId = "00000000-0000-4000-8000-000000000451"
        val remoteCategoryId = "00000000-0000-4000-8000-000000000452"
        val remoteProductId = "00000000-0000-4000-8000-000000000453"
        val wrongSupplierId = "00000000-0000-4000-8000-000000000454"
        val wrongCategoryId = "00000000-0000-4000-8000-000000000455"
        val wrongProductId = "00000000-0000-4000-8000-000000000456"

        val supplierId = db.supplierDao().insert(Supplier(name = "Conflict Supplier 041 "))
        val categoryId = db.categoryDao().insert(Category(name = "Conflict Category 041"))
        db.productDao().insert(
            Product(
                barcode = "conflict-barcode-041 ",
                productName = "Conflict Product 041",
                purchasePrice = 11.0,
                retailPrice = 17.0,
                supplierId = supplierId,
                categoryId = categoryId,
                stockQuantity = 4.0
            )
        )
        val product = repository.findProductByBarcode("conflict-barcode-041 ")!!
        db.supplierRemoteRefDao().insert(SupplierRemoteRef(supplierId = supplierId, remoteId = wrongSupplierId))
        db.categoryRemoteRefDao().insert(CategoryRemoteRef(categoryId = categoryId, remoteId = wrongCategoryId))
        db.productRemoteRefDao().insert(ProductRemoteRef(productId = product.id, remoteId = wrongProductId))

        val remoteBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(id = remoteSupplierId, ownerUserId = owner, name = "Conflict Supplier 041 ")
            ),
            categories = listOf(
                InventoryCategoryRow(id = remoteCategoryId, ownerUserId = owner, name = "CONFLICT CATEGORY 041")
            ),
            products = listOf(
                InventoryProductRow(
                    id = remoteProductId,
                    ownerUserId = owner,
                    barcode = "conflict-barcode-041 ",
                    productName = "Conflict Product 041",
                    purchasePrice = 11.0,
                    retailPrice = 17.0,
                    supplierId = remoteSupplierId,
                    categoryId = remoteCategoryId,
                    stockQuantity = 4.0
                )
            )
        )
        val remote = FakeCatalogRemote016(remoteBundle).apply {
            failNextSupplierUpsert = FakePostgrestUniqueViolation()
            failNextCategoryUpsert = FakePostgrestUniqueViolation()
            failNextProductUpsert = FakePostgrestUniqueViolation()
        }

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)

        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.pushedSuppliers)
        assertEquals(1, summary.pushedCategories)
        assertEquals(1, summary.pushedProducts)
        assertEquals(2, remote.supplierUpsertCallCount)
        assertEquals(2, remote.categoryUpsertCallCount)
        assertEquals(2, remote.productUpsertCallCount)
        assertEquals(remoteSupplierId, db.supplierRemoteRefDao().getBySupplierId(supplierId)!!.remoteId)
        assertEquals(remoteCategoryId, db.categoryRemoteRefDao().getByCategoryId(categoryId)!!.remoteId)
        assertEquals(remoteProductId, db.productRemoteRefDao().getByProductId(product.id)!!.remoteId)
        assertEquals(remoteSupplierId, remote.upsertedSuppliers.single().single().id)
        assertEquals(remoteCategoryId, remote.upsertedCategories.single().single().id)
        assertEquals(remoteProductId, remote.upsertedProducts.single().single().id)
        assertEquals(remoteSupplierId, remote.upsertedProducts.single().single().supplierId)
        assertEquals(remoteCategoryId, remote.upsertedProducts.single().single().categoryId)
        assertEquals(2, remote.fetchCount)
        assertFalse(repository.hasCatalogCloudPendingWorkInclusive())
    }

    @Test
    fun `041 conflict 23505 does not retry forever when reconcile finds no remote row`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000460"
        val wrongSupplierId = "00000000-0000-4000-8000-000000000461"
        val supplierId = db.supplierDao().insert(Supplier(name = "Missing Remote Supplier 041"))
        db.supplierRemoteRefDao().insert(SupplierRemoteRef(supplierId = supplierId, remoteId = wrongSupplierId))
        val remote = FakeCatalogRemote016().apply {
            failNextSupplierUpsert = FakePostgrestUniqueViolation()
        }

        val result = repository.syncCatalogWithRemote(remote, RecordingPriceRemote016(configured = false), owner)

        assertTrue(result.isFailure)
        assertEquals(1, remote.supplierUpsertCallCount)
        assertEquals(wrongSupplierId, db.supplierRemoteRefDao().getBySupplierId(supplierId)!!.remoteId)
        // Una sola snapshot catalogo per realign/recovery: nessun retry loop e nessuna fetch ripetuta.
        assertEquals(1, remote.fetchCount)
    }

    @Test
    fun `032 breakdown distinguishes product bridge gap from blocked price rows`() = runTest {
        val now = "2026-04-20 10:00:00"
        db.productDao().insert(
            Product(
                barcode = "bridge-price-gap-032",
                productName = "Bridge Price Gap 032",
                purchasePrice = 20.0
            )
        )
        val product = repository.findProductByBarcode("bridge-price-gap-032")!!
        db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "PURCHASE",
                price = 20.0,
                effectiveAt = now,
                source = "MANUAL",
                createdAt = now
            )
        )

        val breakdown = repository.getCatalogCloudPendingBreakdown()

        assertEquals(1, breakdown.productsMissingRemoteRef)
        assertEquals(1, breakdown.productPricesBlockedWithoutProductRemote)
        assertTrue(breakdown.hasCatalogBridgeGaps)
        assertTrue(breakdown.hasTombstoneOrPriceRelatedPending)
        assertTrue(breakdown.hasAnyPendingBreakdown)
    }

    @Test
    fun `043 current product lookup keeps product cache while summary exposes latest history`() = runTest {
        repository.addProduct(
            Product(
                barcode = "dm04-043",
                productName = "DM04 043",
                purchasePrice = 10.0,
                retailPrice = 1100.0
            )
        )
        val product = repository.findProductByBarcode("dm04-043")!!
        db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "RETAIL",
                price = 1101.0,
                effectiveAt = "2099-01-01 00:00:00",
                source = "REMOTE",
                createdAt = "2099-01-01 00:00:00"
            )
        )

        val details = repository.getAllProductsWithDetails().single()
        val hydratedProduct = repository.findProductByBarcode("dm04-043")!!

        assertEquals(1100.0, details.currentRetailPrice!!, 0.0001)
        assertEquals(1101.0, details.lastRetail!!, 0.0001)
        assertEquals(1100.0, details.productWithCurrentPrices().retailPrice!!, 0.0001)
        assertEquals(1100.0, hydratedProduct.retailPrice!!, 0.0001)
    }

    @Test
    fun `043 dirty catalog delta pushes products and pending price history without pull or full catalog push`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000431"
        repository.addProduct(
            Product(
                barcode = "delta-043",
                productName = "Delta 043",
                purchasePrice = 12.0,
                retailPrice = 18.0
            )
        )
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()

        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = priceRemote,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.supplierUpsertCallCount)
        assertEquals(0, remote.categoryUpsertCallCount)
        assertEquals(1, remote.productUpsertCallCount)
        assertEquals(1, summary.pushedProducts)
        assertEquals(2, summary.pushedProductPrices)
        assertEquals(2, priceRemote.upsertBatches.flatten().size)
        assertEquals(0, priceRemote.fetchCount)
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, summary.remoteProductIdsRequested)
        assertEquals(0, summary.remoteProductsFetched)
        assertEquals(0, summary.remotePriceIdsRequested)
        assertEquals(0, summary.remotePricesFetched)
        assertFalse(summary.incrementalRemoteSubsetVerifiable)
        assertEquals(
            CatalogIncrementalRemoteContract044A.INCREMENTAL_SUBSET_NOT_VERIFIABLE_CODES,
            summary.incrementalRemoteNotVerifiableReason
        )

        val second = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = priceRemote,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(0, second.pushedProducts)
        assertEquals(0, second.pushedProductPrices)
        assertEquals(1, remote.productUpsertCallCount)
        assertEquals(1, priceRemote.upsertBatches.size)
    }

    @Test
    fun `045 quick sync emits catalog and price sync events with remote ids only`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000451"
        repository.addProduct(
            Product(
                barcode = "sync-event-045-one",
                productName = "Sync Event 045",
                purchasePrice = 3.0,
                retailPrice = 5.0
            )
        )
        val local = repository.findProductByBarcode("sync-event-045-one")!!
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, priceRemote.fetchCount)
        assertEquals(2, syncEvents.recordedParams.size)
        assertEquals(SyncEventDomains.CATALOG, syncEvents.recordedParams[0].domain)
        assertEquals(SyncEventDomains.PRICES, syncEvents.recordedParams[1].domain)
        assertEquals(syncEvents.recordedParams[0].batchId, syncEvents.recordedParams[1].batchId)
        val pushedProductRemoteId = remote.upsertedProducts.single().single().id
        assertEquals(listOf(pushedProductRemoteId), syncEvents.recordedParams[0].entityIds!!.productIds)
        assertFalse(syncEvents.recordedParams[0].entityIds!!.productIds.contains(local.id.toString()))
        assertEquals(2, syncEvents.recordedParams[1].entityIds!!.priceIds.size)
        assertEquals(2, summary.syncEventsSkippedSelf)
        assertEquals(0, summary.targetedProductsFetched)
        assertEquals(0, summary.targetedPricesFetched)
    }

    @Test
    fun `131 quick price push isolates stale product foreign key and emits valid price event`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001311"
        repository.addProduct(
            Product(
                barcode = "task131-stale-price-fk",
                productName = "Task 131 Stale Price FK",
                purchasePrice = 11.0,
                retailPrice = 13.0
            )
        )
        val staleLocal = repository.findProductByBarcode("task131-stale-price-fk")!!
        val staleRef = db.productRemoteRefDao().getByProductId(staleLocal.id)!!
        db.productRemoteRefDao().updateRemoteApplyState(
            productId = staleLocal.id,
            rev = staleRef.localChangeRevision,
            appliedAt = System.currentTimeMillis(),
            fingerprint = "stale-remote-product",
            remoteUpdatedAt = "2026-05-28T10:00:00Z"
        )

        repository.addProduct(
            Product(
                barcode = "task131-valid-price-push",
                productName = "Task 131 Valid Price Push",
                purchasePrice = 21.0,
                retailPrice = 23.0
            )
        )
        val validLocal = repository.findProductByBarcode("task131-valid-price-push")!!
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016().apply {
            allowedProductIdsProvider = { remote.upsertedProducts.flatten().map { it.id }.toSet() }
        }
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        assertEquals(2, summary.pushedProductPrices)
        val validRemoteProductId = db.productRemoteRefDao().getByProductId(validLocal.id)!!.remoteId
        assertEquals(setOf(validRemoteProductId), priceRemote.upsertBatches.flatten().map { it.productId }.toSet())
        assertEquals(2, syncEvents.recordedParams.size)
        val priceEvent = syncEvents.recordedParams.single { it.domain == SyncEventDomains.PRICES }
        assertEquals(2, priceEvent.entityIds!!.priceIds.size)
        assertEquals(
            2,
            db.productPriceDao().getAllForCloudPush().count { it.productId == staleLocal.id }
        )
    }

    @Test
    fun `045 generated import batch emits at most catalog and price events with shared batch`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000452"
        repeat(30) { index ->
            repository.addProduct(
                Product(
                    barcode = "sync-event-045-batch-$index",
                    productName = "Batch $index",
                    purchasePrice = index + 1.0,
                    retailPrice = index + 2.0
                )
            )
        }
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val syncEvents = FakeSyncEventRemote()

        repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(2, syncEvents.recordedParams.size)
        assertEquals(30, syncEvents.recordedParams[0].entityIds!!.productIds.size)
        assertEquals(60, syncEvents.recordedParams[1].entityIds!!.priceIds.size)
        assertEquals(syncEvents.recordedParams[0].batchId, syncEvents.recordedParams[1].batchId)
    }

    @Test
    fun `139 bulk product push chunks complete catalog events at 250 ids`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000681"
        repeat(260) { index ->
            repository.addProduct(
                Product(
                    barcode = "068-bulk-success-${index.toString().padStart(3, '0')}",
                    productName = "Bulk Success $index",
                    purchasePrice = 10.0 + index,
                    retailPrice = 20.0 + index
                )
            )
        }
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(260, summary.pushedProducts)
        assertEquals(listOf(100, 100, 60), remote.upsertedProducts.map { it.size })
        assertEquals(listOf(100, 100, 60), remote.productUpsertAttemptSizes)
        assertEquals(3, remote.productUpsertCallCount)
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
        assertEquals(2, syncEvents.recordedParams.size)
        val catalogEvents = syncEvents.recordedParams
        assertTrue(catalogEvents.all { it.domain == SyncEventDomains.CATALOG })
        assertEquals(listOf(250, 10), catalogEvents.map { it.changedCount })
        assertEquals(listOf(250, 10), catalogEvents.map { it.entityIds!!.productIds.size })
        assertEquals(
            260,
            catalogEvents.flatMap { it.entityIds!!.productIds }.distinct().size
        )
        assertTrue(catalogEvents.none { it.entityIds!!.isEmpty })
        assertEquals(1, catalogEvents.map { it.batchId }.distinct().size)
        assertEquals(2, catalogEvents.map { it.clientEventId }.distinct().size)
    }

    @Test
    fun `139 offline bulk event keeps complete ids in two durable outbox chunks`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000685"
        repeat(260) { index ->
            repository.addProduct(
                Product(
                    barcode = "068-compact-outbox-${index.toString().padStart(3, '0')}",
                    productName = "Compact Outbox $index",
                    purchasePrice = 4.0 + index,
                    retailPrice = 7.0 + index
                )
            )
        }
        val syncEvents = FakeSyncEventRemote().apply {
            alwaysFailRecordForDomains += SyncEventDomains.CATALOG
        }

        val summary = repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(260, summary.pushedProducts)
        assertEquals(2, summary.syncEventOutboxPending)
        val pending = db.syncEventOutboxDao().listPending(owner, 10)
        val syncEventJson = Json { ignoreUnknownKeys = true }
        val decodedIds = pending.map {
            syncEventJson.decodeFromString(
                SyncEventEntityIds.serializer(),
                it.entityIdsJson
            )
        }
        assertTrue(pending.all { it.domain == SyncEventDomains.CATALOG })
        assertEquals(listOf(250, 10), pending.map { it.changedCount })
        assertEquals(listOf(250, 10), decodedIds.map { it.productIds.size })
        assertEquals(260, decodedIds.flatMap { it.productIds }.distinct().size)
        assertTrue(decodedIds.none { it.isEmpty })
        assertEquals(1, pending.map { it.batchId }.distinct().size)
        assertEquals(2, pending.map { it.clientEventId }.distinct().size)

        syncEvents.alwaysFailRecordForDomains.clear()
        val retryDue = pending.maxOf {
            requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(it.lastErrorType))).nextEligibleAtMs
        }
        repository.syncEventRetryNowMs = { retryDue }
        val retrySummary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(2, retrySummary.syncEventOutboxRetried)
        assertEquals(0, retrySummary.syncEventOutboxPending)
        assertEquals(listOf(250, 10), syncEvents.recordedParams.map { it.changedCount })
        assertTrue(db.syncEventOutboxDao().listPending(owner, 10).isEmpty())
    }

    @Test
    fun `139 bulk price push chunks complete price events at 250 ids`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000686"
        repeat(130) { index ->
            repository.addProduct(
                Product(
                    barcode = "139-price-chunk-${index.toString().padStart(3, '0')}",
                    productName = "Price chunk $index",
                    purchasePrice = 10.0 + index,
                    retailPrice = 20.0 + index
                )
            )
        }
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(130, summary.pushedProducts)
        assertEquals(260, summary.pushedProductPrices)
        val priceEvents = syncEvents.recordedParams.filter { it.domain == SyncEventDomains.PRICES }
        assertEquals(listOf(250, 10), priceEvents.map { it.changedCount })
        assertEquals(listOf(250, 10), priceEvents.map { it.entityIds!!.priceIds.size })
        assertEquals(260, priceEvents.flatMap { it.entityIds!!.priceIds }.distinct().size)
        assertTrue(priceEvents.none { it.entityIds!!.isEmpty })
        assertEquals(1, priceEvents.map { it.batchId }.distinct().size)
    }

    @Test
    fun `068 bulk product push falls back to single rows after definitive split rejections`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000682"
        repeat(30) { index ->
            repository.addProduct(
                Product(
                    barcode = "068-bulk-single-fallback-${index.toString().padStart(2, '0')}",
                    productName = "Single Fallback $index",
                    purchasePrice = 5.0 + index,
                    retailPrice = 8.0 + index
                )
            )
        }
        val remote = FakeCatalogRemote016().apply {
            productUpsertFailure = { rows, _ ->
                // A PostgreSQL constraint rejection proves the statement did not commit.
                if (rows.size > 1) IllegalStateException("HTTP 409 23505 duplicate key") else null
            }
        }

        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(30, summary.pushedProducts)
        assertTrue(remote.productUpsertAttemptSizes.containsAll(listOf(30, 25, 5)))
        assertEquals(30, remote.upsertedProducts.size)
        assertTrue(remote.upsertedProducts.all { it.size == 1 })
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
    }

    @Test
    fun `068 bulk product push keeps failed tail dirty and retries idempotently`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000683"
        repeat(150) { index ->
            repository.addProduct(
                Product(
                    barcode = "068-bulk-partial-${index.toString().padStart(3, '0')}",
                    productName = "Partial Retry $index",
                    purchasePrice = 3.0 + index,
                    retailPrice = 6.0 + index
                )
            )
        }
        val firstRemote = FakeCatalogRemote016().apply {
            productUpsertFailure = { _, call ->
                if (call >= 2) IOException("offline after first batch") else null
            }
        }

        val first = repository.pushDirtyCatalogDeltaToRemote(
            remote = firstRemote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(first.isFailure)
        assertEquals(listOf(100), firstRemote.upsertedProducts.map { it.size })
        assertEquals(50, db.productDao().getCatalogPushCandidates().size)

        val retryRemote = FakeCatalogRemote016()
        val retry = repository.pushDirtyCatalogDeltaToRemote(
            remote = retryRemote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(50, retry.pushedProducts)
        assertEquals(listOf(50), retryRemote.upsertedProducts.map { it.size })
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
    }

    @Test
    fun `068 bulk product push leaves all rows dirty for offline retry`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000684"
        repeat(80) { index ->
            repository.addProduct(
                Product(
                    barcode = "068-bulk-offline-${index.toString().padStart(2, '0')}",
                    productName = "Offline Retry $index",
                    purchasePrice = 7.0 + index,
                    retailPrice = 9.0 + index
                )
            )
        }
        val offlineRemote = FakeCatalogRemote016().apply {
            productUpsertFailure = { _, _ -> IOException("network unavailable") }
        }

        val first = repository.pushDirtyCatalogDeltaToRemote(
            remote = offlineRemote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(first.isFailure)
        assertTrue(offlineRemote.upsertedProducts.isEmpty())
        assertEquals(80, db.productDao().getCatalogPushCandidates().size)

        val retryRemote = FakeCatalogRemote016()
        val retry = repository.pushDirtyCatalogDeltaToRemote(
            remote = retryRemote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(80, retry.pushedProducts)
        assertEquals(listOf(80), retryRemote.upsertedProducts.map { it.size })
        assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
    }

    @Test
    fun `068 quick sync does not let stale event overwrite product pushed in same local commit`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000680"
        val product = seedSyncedProductWithPriceBridge(
            barcode = "068-protect-local-commit",
            productName = "Remote Stale Product",
            purchasePrice = 9.0,
            retailPrice = 19.0
        )
        val productRemoteId = stableUuid("product-${product.barcode}")
        db.productDao().update(product.copy(productName = "Local Fresh Product"))
        db.productRemoteRefDao().incrementLocalRevision(product.id)

        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = product.barcode,
                        productName = "Remote Stale Product",
                        purchasePrice = 9.0,
                        retailPrice = 19.0
                    )
                )
            )
        )
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 100L,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(productIds = listOf(productRemoteId)),
                createdAt = "2026-04-27T21:00:00Z"
            )
        }

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        assertEquals("Local Fresh Product", repository.findProductByBarcode(product.barcode)!!.productName)
        assertEquals("Local Fresh Product", remote.upsertedProducts.single().single().productName)
        assertEquals(0, remote.targetedFetchCount)
        assertEquals(0, summary.pulledProducts)
    }

    @Test
    fun `114 dirty local catalog event does not advance watermark before retryable apply`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001148"
        val product = seedSyncedProductWithPriceBridge(
            barcode = "114-dirty-checkpoint",
            productName = "Local Original",
            purchasePrice = 9.0,
            retailPrice = 19.0
        )
        val productRemoteId = stableUuid("product-${product.barcode}")
        db.productDao().update(product.copy(productName = "Local Pending"))
        db.productRemoteRefDao().incrementLocalRevision(product.id)
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = product.barcode,
                        productName = "Remote Update",
                        purchasePrice = 9.0,
                        retailPrice = 19.0
                    )
                )
            )
        )
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1148L,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(productIds = listOf(productRemoteId)),
                createdAt = "2026-07-06T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.syncEventsSkippedDirtyLocal)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        assertEquals("Local Pending", repository.findProductByBarcode(product.barcode)!!.productName)
        assertEquals(0, remote.targetedFetchCount)

        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1148L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.DIRTY_LOCAL, applyStatus.reason)
        assertEquals(1, applyStatus.attemptCount)
        assertNotNull(applyStatus.nextRetryAtMs)
        assertTrue(applyStatus.entityIdsJson.contains(productRemoteId))

        val immediateRetry = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()
        assertEquals(1, immediateRetry.syncEventsSkippedDirtyLocal)
        assertEquals(0, remote.targetedFetchCount)
        assertEquals(
            1,
            db.syncEventApplyStatusDao().get(owner, "", 1148L)!!.attemptCount
        )
    }

    @Test
    fun `045 capability false keeps quick sync push-only without hidden full pull`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000453"
        repository.addProduct(
            Product(
                barcode = "sync-event-045-fallback",
                productName = "Fallback",
                purchasePrice = 1.0,
                retailPrice = 2.0
            )
        )
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val syncEvents = FakeSyncEventRemote(
            capabilities = SyncEventRemoteCapabilities.disabled("test_schema_missing")
        )

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.syncEventsFallback044)
        assertTrue(summary.syncEventsDisabled)
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, priceRemote.fetchCount)
        assertTrue(syncEvents.recordedParams.isEmpty())
    }

    @Test
    fun `139 transient capability failure is fail closed before catalog writes`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001396"
        repository.addProduct(
            Product(
                barcode = "sync-event-139-capability-failure",
                productName = "Remain local",
                purchasePrice = 1.0,
                retailPrice = 2.0
            )
        )
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            capabilityFailure = IOException("offline capability probe")
        }

        val result = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = RecordingPriceRemote016(),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(result.isFailure)
        assertTrue(remote.upsertedSuppliers.isEmpty())
        assertTrue(remote.upsertedCategories.isEmpty())
        assertTrue(remote.upsertedProducts.isEmpty())
        assertTrue(syncEvents.recordedParams.isEmpty())
    }

    @Test
    fun `045 drain fetches targeted product and price ids then advances watermark`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000454"
        val productRemoteId = "00000000-0000-4000-8000-000000000455"
        val priceRemoteId = "00000000-0000-4000-8000-000000000456"
        val imageVersionId = "00000000-0000-4000-8000-000000000457"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "sync-event-045-target",
                        productName = "Target",
                        retailPrice = 9.0,
                        primaryImageVersionId = imageVersionId,
                        primaryImageUpdatedAt = "2026-04-24T10:00:00Z"
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = priceRemoteId,
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "RETAIL",
                    price = 10.0,
                    effectiveAt = "2026-04-24 10:00:00",
                    source = "REMOTE",
                    createdAt = "2026-04-24 10:00:00"
                )
            )
        }
        val syncEvents = FakeSyncEventRemote()
        syncEvents.externalEvents += SyncEventRemoteRow(
            id = 1,
            ownerUserId = owner,
            domain = SyncEventDomains.CATALOG,
            eventType = SyncEventTypes.CATALOG_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = 1,
            entityIds = SyncEventEntityIds(productIds = listOf(productRemoteId)),
            createdAt = "2026-04-24T10:00:00Z"
        )
        syncEvents.externalEvents += SyncEventRemoteRow(
            id = 2,
            ownerUserId = owner,
            domain = SyncEventDomains.PRICES,
            eventType = SyncEventTypes.PRICES_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = 1,
            entityIds = SyncEventEntityIds(priceIds = listOf(priceRemoteId)),
            createdAt = "2026-04-24T10:00:01Z"
        )
        val remoteAppliedIds = async { repository.remoteAppliedProductIds.first() }
        runCurrent()

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(0, remote.fetchCount)
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(1, remote.targetedFetchCount)
        assertEquals(setOf(productRemoteId), remote.targetedProductIds.first())
        assertEquals(1, priceRemote.targetedFetchCount)
        assertEquals(setOf(priceRemoteId), priceRemote.targetedPriceIds.single())
        assertEquals(2, summary.syncEventsProcessed)
        assertEquals(2, summary.syncEventsWatermarkAfter)
        val firstStatus = db.syncEventApplyStatusDao().get(owner, "", 1L)!!
        val secondStatus = db.syncEventApplyStatusDao().get(owner, "", 2L)!!
        assertEquals(SyncEventApplyStatusValues.APPLIED, firstStatus.status)
        assertEquals(SyncEventApplyStatusReasons.APPLIED, firstStatus.reason)
        assertEquals(SyncEventApplyStatusValues.APPLIED, secondStatus.status)
        assertEquals(SyncEventApplyStatusReasons.APPLIED, secondStatus.reason)
        assertNull(firstStatus.nextRetryAtMs)
        assertNull(secondStatus.nextRetryAtMs)
        val product = repository.findProductByBarcode("sync-event-045-target")!!
        assertEquals("Target", product.productName)
        assertEquals(imageVersionId, product.primaryImageVersionId)
        assertEquals("2026-04-24T10:00:00Z", product.primaryImageUpdatedAt)
        assertEquals(1, repository.getPriceSeries(product.id, "RETAIL").first().size)
        assertEquals(setOf(product.id), remoteAppliedIds.await())
    }

    @Test
    fun `125 catalog sync event pulls prices for affected products without full price pull`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001250"
        val productRemoteId = "00000000-0000-4000-8000-000000001251"
        val purchasePriceRemoteId = "00000000-0000-4000-8000-000000001252"
        val retailPriceRemoteId = "00000000-0000-4000-8000-000000001253"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "task125-catalog-price-target",
                        productName = "Task125 price target",
                        purchasePrice = 12.0,
                        retailPrice = 18.0
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = purchasePriceRemoteId,
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "PURCHASE",
                    price = 12.0,
                    effectiveAt = "2026-05-26 00:00:00",
                    source = "REMOTE",
                    createdAt = "2026-05-26 00:00:00"
                ),
                InventoryProductPriceRow(
                    id = retailPriceRemoteId,
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "RETAIL",
                    price = 18.0,
                    effectiveAt = "2026-05-26 00:00:00",
                    source = "REMOTE",
                    createdAt = "2026-05-26 00:00:00"
                )
            )
        }
        val syncEvents = FakeSyncEventRemote()
        syncEvents.externalEvents += SyncEventRemoteRow(
            id = 1250,
            ownerUserId = owner,
            domain = SyncEventDomains.CATALOG,
            eventType = SyncEventTypes.CATALOG_CHANGED,
            sourceDeviceId = "ios-device",
            changedCount = 1,
            entityIds = SyncEventEntityIds(productIds = listOf(productRemoteId)),
            createdAt = "2026-05-26T00:00:00Z"
        )

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(0, priceRemote.fetchCount)
        assertEquals(1, priceRemote.targetedFetchByProductCount)
        assertEquals(setOf(productRemoteId), priceRemote.targetedProductIds.single())
        assertEquals(2, summary.pulledProductPrices)
        val product = repository.findProductByBarcode("task125-catalog-price-target")!!
        assertEquals(1, repository.getPriceSeries(product.id, "PURCHASE").first().size)
        assertEquals(1, repository.getPriceSeries(product.id, "RETAIL").first().size)
    }

    @Test
    fun `143 late catalog ACK preserves fields from a second actual Save`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000457"
        repository.addProduct(Product(barcode="143-late-ack", productName="Original"))
        val remote = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016()
        val events = FakeSyncEventRemote()
        repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter=CatalogSyncProgressReporter { }).getOrThrow()
        val original = requireNotNull(repository.findProductByBarcode("143-late-ack"))
        repository.updateProduct(original.copy(productName="First Save"))
        val sent = requireNotNull(db.productRemoteRefDao().getByProductId(original.id))
        var secondSaved = false
        val held = object : CatalogRemoteDataSource by remote {
            override suspend fun patchProduct(id: String, ownerUserId: String, shopId: String?, patch: InventoryProductPatch): Result<Unit> =
                patchProduct(id, ownerUserId, patch)
            override suspend fun patchProduct(id: String, ownerUserId: String, patch: InventoryProductPatch): Result<Unit> {
                val accepted = remote.patchProduct(id, ownerUserId, patch)
                assertEquals("First Save", patch.productName)
                repository.updateProduct(requireNotNull(db.productDao().getById(original.id)).copy(productName="Second Save"))
                secondSaved = true
                return accepted // First ACK arrives only after second Save committed.
            }
        }
        repository.syncCatalogQuickWithEvents(held, prices, events, owner,
            progressReporter=CatalogSyncProgressReporter { }).getOrThrow()
        assertTrue(secondSaved)
        val pending = requireNotNull(db.productRemoteRefDao().getByProductId(original.id))
        assertEquals("Second Save", db.productDao().getById(original.id)?.productName)
        assertEquals(sent.localChangeRevision, pending.lastSyncedLocalRevision)
        assertTrue(pending.localChangeRevision > pending.lastSyncedLocalRevision)
        assertEquals("productname", pending.localChangedFields)
        assertTrue(db.productRemoteRefDao().hasPendingWork())
        repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter=CatalogSyncProgressReporter { }).getOrThrow()
        assertEquals("Second Save", remote.fetchCatalog().getOrThrow().products.single().productName)
        assertFalse(db.productRemoteRefDao().hasPendingWork())
        val sentCount = remote.patchedProducts.size
        repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter=CatalogSyncProgressReporter { }).getOrThrow()
        assertEquals("an additional drain must not resend confirmed revisions", sentCount, remote.patchedProducts.size)
        assertEquals(1, remote.fetchCatalog().getOrThrow().products.size)
    }

    @Test
    fun `143 lost business ACK replays original before confirming same field Save after reopen`() = runTest {
        proveLostBusinessAckAfterReopen(differentField = false)
    }

    @Test
    fun `143 lost business ACK replays original before confirming different field Save after reopen`() = runTest {
        proveLostBusinessAckAfterReopen(differentField = true)
    }

    private suspend fun proveLostBusinessAckAfterReopen(differentField: Boolean) {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "143-business-ack-${if (differentField) "different" else "same"}.db"
        db.close(); context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build()
        db = open(); repository = DefaultInventoryRepository(db)
        val owner = "00000000-0000-4000-8000-000000000457"
        val remote = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016()
        val events = FakeSyncEventRemote()
        val report = CatalogSyncProgressReporter { }
        try {
            repository.addProduct(Product(barcode="143-replay", productName="Original", itemNumber="Original item"))
            repository.syncCatalogQuickWithEvents(remote, prices, events, owner, progressReporter=report).getOrThrow()
            val original = requireNotNull(repository.findProductByBarcode("143-replay"))
            repository.updateProduct(original.copy(productName="Save A"))
            val lost = object : CatalogRemoteDataSource by remote {
                override suspend fun patchProduct(id: String, ownerUserId: String, shopId: String?, patch: InventoryProductPatch): Result<Unit> {
                    remote.patchProduct(id, ownerUserId, patch).getOrThrow()
                    return Result.failure(IOException("fixture committed A but lost response"))
                }
            }
            assertTrue(repository.syncCatalogQuickWithEvents(lost, prices, events, owner, progressReporter=report).isFailure)
            val sentA = remote.patchedProducts.single()
            val later = if (differentField) requireNotNull(db.productDao().getById(original.id)).copy(itemNumber="Save B item")
                else requireNotNull(db.productDao().getById(original.id)).copy(productName="Save B")
            repository.updateProduct(later)
            val revisionB = requireNotNull(db.productRemoteRefDao().getByProductId(original.id)).localChangeRevision
            db.close(); db = open(); repository = DefaultInventoryRepository(db)
            repository.syncCatalogQuickWithEvents(remote, prices, events, owner, progressReporter=report).getOrThrow()
            assertEquals("reopen must replay the exact original A before current B", sentA, remote.patchedProducts[1])
            assertEquals(3, remote.patchedProducts.size)
            val cloud = remote.fetchCatalog().getOrThrow().products.single()
            assertEquals(if (differentField) "Save A" else "Save B", cloud.productName)
            assertEquals(if (differentField) "Save B item" else "Original item", cloud.itemNumber)
            val ref = requireNotNull(db.productRemoteRefDao().getByProductId(original.id))
            assertEquals(revisionB, ref.lastSyncedLocalRevision)
            assertEquals(revisionB, ref.localChangeRevision)
            assertNull(ref.localChangedFields)
            assertEquals(later, db.productDao().getById(original.id))
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            val calls = remote.patchedProducts.size
            repository.syncCatalogQuickWithEvents(remote, prices, events, owner, progressReporter=report).getOrThrow()
            assertEquals(calls, remote.patchedProducts.size)
            assertEquals(0, db.productPriceDao().countAll())
            assertEquals(0, db.historyEntryDao().countUserVisible())
        } finally { db.close(); context.deleteDatabase(name); db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build() }
    }

    @Test
    fun `143 lost ACK replays exact complete persisted sync event payload`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000457"
        repository.addProduct(Product(barcode = "143-lost-ack", productName = "Lost ACK", purchasePrice = 4.0, retailPrice = 6.0))
        val remote = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016()
        val events = FakeSyncEventRemote().apply { commitThenLoseAckDomains += SyncEventDomains.CATALOG }
        val first = repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
        assertEquals(1, first.syncEventOutboxPending)
        val original = events.recordedParams.single { it.domain == SyncEventDomains.CATALOG }
        assertTrue(original.metadata.size > 1)
        val queued = db.syncEventOutboxDao().listPending(owner, 10).single()
        assertEquals(original.clientEventId, queued.clientEventId)
        val retryMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(queued.lastErrorType)))
        assertEquals(1, queued.attemptCount)
        assertEquals(1, retryMetadata.windowAttempts)
        assertEquals(SyncErrorCategory.NetworkOfflineOrTimeout, retryMetadata.category)
        assertEquals("waiting", retryMetadata.phase)
        val attemptsBefore = events.allRecordAttempts.size
        repository.syncEventRetryNowMs = { retryMetadata.nextEligibleAtMs - 1L }
        val beforeDue = repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
        assertEquals("An acknowledged operation still respects its persisted retry deadline", 1, beforeDue.syncEventOutboxPending)
        assertEquals(attemptsBefore, events.allRecordAttempts.size)
        assertEquals(queued, db.syncEventOutboxDao().getById(queued.id))
        repository.syncEventRetryNowMs = { retryMetadata.nextEligibleAtMs }
        val second = repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
        val retry = events.allRecordAttempts.last { it.domain == SyncEventDomains.CATALOG }
        assertEquals("The exact payload assertion must cover an actual retry", attemptsBefore + 1, events.allRecordAttempts.size)
        assertEquals("retry must preserve all parameters, including metadata, under the same key", original, retry)
        assertEquals(0, second.syncEventOutboxPending)
        assertEquals(1, events.emittedRows.count { it.clientEventId == original.clientEventId })
    }

    @Test
    fun `045 emit failure stores outbox and retry records only pending event`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000457"
        repository.addProduct(
            Product(
                barcode = "sync-event-045-outbox",
                productName = "Outbox",
                purchasePrice = 4.0,
                retailPrice = 6.0
            )
        )
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            failRecordForDomains += SyncEventDomains.PRICES
        }

        val first = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, first.syncEventOutboxPending)
        assertEquals(listOf(SyncEventDomains.CATALOG), syncEvents.recordedParams.map { it.domain })

        val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
        val retryMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(pending.lastErrorType)))
        assertEquals(1, pending.attemptCount)
        assertEquals(1, retryMetadata.windowAttempts)
        assertEquals(SyncErrorCategory.NetworkOfflineOrTimeout, retryMetadata.category)
        assertEquals("waiting", retryMetadata.phase)
        repository.syncEventRetryNowMs = { retryMetadata.nextEligibleAtMs }
        val second = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, second.syncEventOutboxRetried)
        assertEquals(0, second.syncEventOutboxPending)
        assertEquals(2, syncEvents.recordedParams.size)
        assertEquals(SyncEventDomains.PRICES, syncEvents.recordedParams.last().domain)
    }

    @Test
    fun `070 listPendingRetryable excludes max attempts and preserves retryable fifo`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000700"
        val dao = db.syncEventOutboxDao()
        val maxAttemptId = dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "max-attempt",
                createdAtMs = 1L,
                attemptCount = 5
            )
        )
        dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = "00000000-0000-4000-8000-000000000701",
                clientEventId = "other-owner",
                createdAtMs = 2L,
                attemptCount = 0
            )
        )
        val firstRetryableId = dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retryable-first",
                createdAtMs = 10L,
                attemptCount = 0
            )
        )
        val sameTimestampRetryableId = dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retryable-same-created",
                createdAtMs = 10L,
                attemptCount = 4
            )
        )
        val laterRetryableId = dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retryable-later",
                createdAtMs = 20L,
                attemptCount = 1
            )
        )

        val retryable = dao.listPendingRetryable(owner, maxAttempts = 5, limit = 10)
        val auditPending = dao.listPending(owner, limit = 10)

        assertEquals(
            listOf(firstRetryableId, sameTimestampRetryableId, laterRetryableId),
            retryable.map { it.id }
        )
        assertTrue(retryable.none { it.attemptCount >= 5 })
        assertEquals(maxAttemptId, auditPending.first().id)
    }

    @Test
    fun q01CanonicalOutboxHonorsServerRetryAfterFloorAndBlocksInvalidHeader() = runTest {
        for ((scenario, header) in listOf("server-floor" to "601", "invalid-header" to "not-a-delay")) {
            withQualifiedQ01CatalogOutbox(scenario) { owner, shop, tracker, catalog ->
                val now = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                repository.syncEventRetryNowMs = now::get
                repository.syncEventRetryJitter = { 1.0 }
                val failure = q01RetryAfterException(header)
                val calls = mutableListOf<JsonObject>()
                var reject = true
                val events = guardedV6Events(shop.shopId, tracker) { function, payload ->
                    assertEquals("record_sync_event_v6", function)
                    calls += payload
                    val accepted = deployedV6ShopEventContract(owner, payload)
                    assertTrue("The failed request still has a canonical V6 body", accepted.isSuccess)
                    if (reject) Result.failure(failure) else accepted
                }
                repository.addProduct(Product(barcode = "q01-$scenario", productName = "Acknowledged $scenario"))
                val produced = tracker.withBusinessDataScopeFlight(owner, shop) {
                    repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), events, owner,
                        progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                }
                assertEquals(1, produced.pushedProducts)
                assertFalse("Only the notification may remain pending", db.productRemoteRefDao().hasPendingWork())
                assertEquals(1, calls.size)
                val queued = db.syncEventOutboxDao().listPending(owner, 10).single()
                val metadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(queued.lastErrorType)))
                assertEquals(1, queued.attemptCount)
                assertEquals(1, metadata.windowAttempts)
                assertEquals(SyncErrorCategory.RateLimited, metadata.category)
                val completed = requireNotNull(metadata.lastCompletedAtMs)
                reject = false
                suspend fun drain() = tracker.withBusinessDataScopeFlight(owner, shop) {
                    repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                        progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                }
                if (scenario == "server-floor") {
                    val floor = completed + 601_000L
                    assertEquals("waiting", metadata.phase)
                    assertFalse(metadata.retryAfterInvalid)
                    assertEquals(floor, metadata.retryAfterAtMs)
                    assertEquals("The server minimum must survive the local 60-second cap", floor, metadata.nextEligibleAtMs)
                    now.set(completed + 60_000L)
                    drain()
                    assertEquals(1, calls.size)
                    assertEquals(queued, db.syncEventOutboxDao().getById(queued.id))
                    now.set(floor - 1L)
                    drain()
                    assertEquals("Retry-After is an inclusive minimum", 1, calls.size)
                    assertEquals(queued, db.syncEventOutboxDao().getById(queued.id))
                    now.set(floor)
                    assertEquals(1, drain().syncEventOutboxRetried)
                    assertEquals(listOf(calls.first(), calls.first()), calls)
                    assertNull(db.syncEventOutboxDao().getById(queued.id))
                } else {
                    assertEquals("blocked", metadata.phase)
                    assertTrue(metadata.retryAfterInvalid)
                    assertNull(metadata.retryAfterAtMs)
                    now.set(completed + 86_400_000L)
                    drain()
                    assertEquals("An invalid server minimum must never become a short local retry", 1, calls.size)
                    assertEquals(queued, db.syncEventOutboxDao().getById(queued.id))
                }
                assertFalse(db.productRemoteRefDao().hasPendingWork())
                assertEquals("Acknowledged $scenario", repository.findProductByBarcode("q01-$scenario")?.productName)
            }
        }
    }

    @Test
    fun q01CanonicalOutboxActiveClaimCannotOverlapAcrossRepositoryInstancesAfterReplayDeadline() = runTest {
        withQualifiedQ01CatalogOutbox("active-claim") { owner, shop, tracker, catalog ->
            val now = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            repository.syncEventRetryNowMs = now::get
            repository.syncEventRetryJitter = { 1.0 }
            val calls = mutableListOf<JsonObject>()
            val entered = CompletableDeferred<SyncEventOutboxEntry>()
            val release = CompletableDeferred<Unit>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                val accepted = deployedV6ShopEventContract(owner, payload)
                assertTrue(accepted.isSuccess)
                if (calls.size == 1) Result.failure(IOException("synthetic transient before held retry"))
                else {
                    if (calls.size == 2) {
                        entered.complete(requireNotNull(db.syncEventOutboxDao().getByOperationKey(owner,
                            payload.getValue("p_client_event_id").jsonPrimitive.content)))
                        release.await()
                    }
                    accepted
                }
            }
            repository.addProduct(Product(barcode = "q01-active-claim", productName = "Acknowledged active claim"))
            tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            assertEquals(1, calls.size)
            val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
            val waiting = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(pending.lastErrorType)))
            now.set(waiting.nextEligibleAtMs)
            val first = async {
                tracker.withBusinessDataScopeFlight(owner, shop) {
                    repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                        progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                }
            }
            try {
                val claimed = entered.await()
                val claim = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(claimed.lastErrorType)))
                assertEquals("in_flight", claim.phase)
                assertEquals(2, claimed.attemptCount)
                assertEquals(2, claim.windowAttempts)
                now.set(claim.nextEligibleAtMs)
                val secondRepository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                    businessDataScopeRuntimeGuard = tracker).apply { syncEventRetryNowMs = now::get }
                tracker.withBusinessDataScopeFlight(owner, shop) {
                    secondRepository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                        progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                }
                assertEquals("Elapsed replay time cannot steal an invocation still active in this process", 2, calls.size)
                assertEquals(claimed, db.syncEventOutboxDao().getById(claimed.id))
                release.complete(Unit)
                assertEquals(1, first.await().syncEventOutboxRetried)
                assertNull(db.syncEventOutboxDao().getById(claimed.id))
                assertEquals(calls.first(), calls.last())
            } finally {
                release.complete(Unit)
                first.cancel()
                first.join()
            }
        }
    }

    @Test
    fun q01CanonicalOutboxKeysetSkipsMoreThanOneBatchOfRealFutureAndBlockedHeads() = runTest {
        withQualifiedQ01CatalogOutbox("keyset-heads") { owner, shop, tracker, catalog ->
            val now = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            repository.syncEventRetryNowMs = now::get
            repository.syncEventRetryJitter = { 1.0 }
            var failure: Throwable? = null
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                val accepted = deployedV6ShopEventContract(owner, payload)
                assertTrue(accepted.isSuccess)
                failure?.let { Result.failure(it) } ?: accepted
            }
            suspend fun produce(index: Int, error: Throwable) {
                now.incrementAndGet()
                failure = error
                repository.addProduct(Product(barcode = "q01-keyset-$index", productName = "Acknowledged keyset $index"))
                tracker.withBusinessDataScopeFlight(owner, shop) {
                    repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), events, owner,
                        progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                }
            }
            repeat(21) { produce(it, q01RetryAfterException("3600")) }
            repeat(21) { produce(it + 21, SerializationException("synthetic stable event payload")) }
            produce(42, IOException("synthetic transient eligible tail"))
            val queued = db.syncEventOutboxDao().listPending(owner, 100)
            assertEquals("Each pending operation must come from one actual producer invocation", 43, calls.size)
            assertEquals(43, queued.size)
            assertTrue(queued.all { it.eventType == SyncEventTypes.CATALOG_CHANGED && it.attemptCount == 1 })
            assertEquals(43, catalog.upsertedProducts.flatten().map { it.id }.distinct().size)
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            val heads = queued.dropLast(1)
            assertEquals(21, heads.count {
                SyncEventRetryMetadata.decode(requireNotNull(it.lastErrorType))?.phase == "waiting"
            })
            assertEquals(21, heads.count {
                SyncEventRetryMetadata.decode(requireNotNull(it.lastErrorType))?.phase == "blocked"
            })
            val tail = queued.last()
            val tailMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(tail.lastErrorType)))
            val originalTail = calls.last()
            val productsBefore = db.productDao().getAll()
            val refsBefore = productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) }
            now.set(tailMetadata.nextEligibleAtMs)
            assertTrue(heads.take(21).all {
                requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(it.lastErrorType))).nextEligibleAtMs > now.get()
            })
            failure = null
            val drained = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            assertEquals("An eligible acknowledged tail cannot starve behind more than 20 future/blocked rows", 1,
                drained.syncEventOutboxRetried)
            assertEquals(44, calls.size)
            assertEquals(originalTail, calls.last())
            assertNull(db.syncEventOutboxDao().getById(tail.id))
            assertEquals(heads, db.syncEventOutboxDao().listPending(owner, 100))
            assertEquals(productsBefore, db.productDao().getAll())
            assertEquals(refsBefore, productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) })
        }
    }

    @Test
    fun q01CanonicalOutboxCheckingAuthorityRejectsHeldAckWithoutClaimReplacement() = runTest {
        withQualifiedQ01CatalogOutbox("checking-stale-ack") { owner, shop, tracker, catalog ->
            val now = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            repository.syncEventRetryNowMs = now::get
            repository.syncEventRetryJitter = { 1.0 }
            val entered = CompletableDeferred<SyncEventOutboxEntry>()
            val release = CompletableDeferred<Unit>()
            val responseReturned = CompletableDeferred<Unit>()
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                val accepted = deployedV6ShopEventContract(owner, payload)
                assertTrue(accepted.isSuccess)
                if (calls.size == 1) Result.failure(IOException("synthetic transient before stale ACK"))
                else kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    entered.complete(requireNotNull(db.syncEventOutboxDao().getByOperationKey(owner,
                        payload.getValue("p_client_event_id").jsonPrimitive.content)))
                    release.await()
                    responseReturned.complete(Unit)
                    accepted
                }
            }
            repository.addProduct(Product(barcode = "q01-checking-stale-ack", productName = "Acknowledged before checking"))
            tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
            val waiting = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(pending.lastErrorType)))
            val productsBefore = db.productDao().getAll()
            val refsBefore = productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) }
            val baselineBefore = db.syncRecoveryBaselineDao().get()
            now.set(waiting.nextEligibleAtMs)
            val attempt = async {
                runCatching {
                    tracker.withBusinessDataScopeFlight(owner, shop) {
                        repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                            progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                    }
                }
            }
            try {
                val claimed = entered.await()
                val claim = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(claimed.lastErrorType)))
                assertEquals("in_flight", claim.phase)
                assertEquals(2, claimed.attemptCount)
                tracker.updateBusinessDataScopeState(Task126BusinessDataScopeState.checking())
                assertFalse(tracker.allowsBusinessDataScope(owner, shop))
                release.complete(Unit)
                val result = attempt.await()
                assertTrue("The controlled transport returned its accepted response after authority changed", responseReturned.isCompleted)
                assertTrue(result.exceptionOrNull() is Task126BusinessDataScopeChangedException)
                assertEquals(2, calls.size)
                assertEquals("Stale ACK cannot delete, complete or refund the consumed current claim", claimed,
                    db.syncEventOutboxDao().getById(claimed.id))
                val denied = runCatching {
                    tracker.withBusinessDataScopeFlight(owner, shop) {
                        repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                            progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
                    }
                }
                assertTrue(denied.exceptionOrNull() is Task126BusinessDataScopeChangedException)
                assertEquals("Checking authority cannot admit a replacement RPC", 2, calls.size)
                assertEquals(claimed, db.syncEventOutboxDao().getById(claimed.id))
                assertEquals(baselineBefore, db.syncRecoveryBaselineDao().get())
                assertEquals(productsBefore, db.productDao().getAll())
                assertEquals(refsBefore, productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) })
            } finally {
                release.complete(Unit)
                attempt.cancel()
                attempt.join()
            }
        }
    }

    private suspend fun withQualifiedQ01CatalogOutbox(
        scenario: String,
        block: suspend (String, SelectedShop, CatalogSyncStateTracker, FakeCatalogRemote016) -> Unit
    ) {
        val context: Context = RuntimeEnvironment.getApplication()
        val databaseName = "task144-q01-negative-$scenario.db"
        val owner = "00000000-0000-4000-8000-000000000811"
        val shop = selectedShop("00000000-0000-4000-8000-000000000812")
        db.close()
        context.deleteDatabase(databaseName)
        db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).allowMainThreadQueries().build()
        try {
            shopSyncReader.checkpointFixture = activateEmptyV6EventRecoveryFixture(context, db, owner, shop)
            val initialRepository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            val qualified = initialRepository.resolveBusinessDataScope(task126ActiveOwnerStoreScope(owner, shop))
            assertEquals(Task126BusinessDataScopeStatus.READY, qualified.status)
            val tracker = CatalogSyncStateTracker(qualified)
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = tracker)
            block(owner, shop, tracker, FakeCatalogRemote016())
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    private fun q01RetryAfterException(value: String): ClientRequestException {
        val response = mockk<HttpResponse>()
        val call = mockk<HttpClientCall>()
        val request = mockk<HttpRequest>()
        every { response.status } returns HttpStatusCode.TooManyRequests
        every { response.headers } returns io.ktor.http.Headers.build { append("Retry-After", value) }
        every { response.call } returns call
        every { call.request } returns request
        every { request.url } returns Url("https://example.test")
        every { request.headers } returns io.ktor.http.Headers.Empty
        every { request.method } returns HttpMethod.Post
        return ClientRequestException(response, "synthetic rate limited response")
    }

    @Test
    fun legacyTransientEventUsesOnlyItsRemainingFiveAttemptBudget() = runTest {
        val owner = "00000000-0000-4000-8000-000000000752"
        val initial = testSyncEventOutboxEntry(ownerUserId = owner, clientEventId = "task144-legacy-transient-residual",
            createdAtMs = 1_000_000L, attemptCount = 3, lastErrorType = SyncErrorCategory.NetworkOfflineOrTimeout.name)
        val id = db.syncEventOutboxDao().insert(initial)
        val legacy = requireNotNull(db.syncEventOutboxDao().getById(id))
        assertNull("This is a historical raw category, not a new structured retry record",
            SyncEventRetryMetadata.decode(requireNotNull(legacy.lastErrorType)))
        var retryNow = requireNotNull(legacy.lastAttemptAtMs) + 60_000L
        repository.syncEventRetryNowMs = { retryNow }
        val events = FakeSyncEventRemote().apply { alwaysFailRecordForDomains += SyncEventDomains.CATALOG }
        suspend fun drain() = repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
            events, owner, progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

        drain()
        assertEquals("AND-Q01: a classified under-cap legacy transient retains its two remaining attempts", 1,
            events.allRecordAttempts.size)
        val fourth = requireNotNull(db.syncEventOutboxDao().getById(id))
        assertEquals("Legacy diagnostic attempts are never refunded", 4, fourth.attemptCount)
        val fourthMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(fourth.lastErrorType)))
        assertEquals(4, fourthMetadata.windowAttempts)
        assertEquals("waiting", fourthMetadata.phase)
        assertEquals(legacy.entityIdsJson, fourth.entityIdsJson)
        assertEquals(legacy.metadataJson, fourth.metadataJson)
        retryNow += 60_000L
        drain()
        assertEquals(2, events.allRecordAttempts.size)
        val exhausted = requireNotNull(db.syncEventOutboxDao().getById(id))
        assertEquals(5, exhausted.attemptCount)
        val exhaustedMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(exhausted.lastErrorType)))
        assertEquals(5, exhaustedMetadata.windowAttempts)
        assertEquals("cooldown", exhaustedMetadata.phase)
        assertTrue(events.allRecordAttempts.all { it == events.allRecordAttempts.first() })
        assertEquals(legacy.clientEventId, events.allRecordAttempts.first().clientEventId)
        retryNow += 60_000L
        drain()
        assertEquals("A legacy prefix cannot silently acquire five fresh attempts", 2, events.allRecordAttempts.size)
        assertEquals(exhausted, db.syncEventOutboxDao().getById(id))
    }

    @Test
    fun legacyShopPriceEventWithoutFrozenParentsNeverReconstructsEnvelope() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val databaseName = "task144-legacy-price-frozen-envelope.db"
        db.close()
        context.deleteDatabase(databaseName)
        db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).allowMainThreadQueries().build()
        repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
        try {
            val owner = "00000000-0000-4000-8000-000000000753"
            val shop = selectedShop("00000000-0000-4000-8000-000000000754")
            val scope = task126ActiveOwnerStoreScope(owner, shop)
            shopSyncReader.checkpointFixture = activateEmptyV6EventRecoveryFixture(context, db, owner, shop)
            val qualified = repository.resolveBusinessDataScope(scope)
            assertEquals(Task126BusinessDataScopeStatus.READY, qualified.status)
            val tracker = CatalogSyncStateTracker(qualified)
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = tracker)
            repository.addProduct(Product(barcode = "task144-legacy-price-envelope", productName = "Acknowledged legacy parent",
                purchasePrice = 4.0, retailPrice = 6.0))
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop.shopId, tracker) { function, payload ->
                assertEquals("record_sync_event_v6", function)
                calls += payload
                deployedV6ShopEventContract(owner, payload)
            }
            assertTrue("The fixture must exercise the actual guarded canonical V6 boundary", events.usesCanonicalShopV6Boundary)
            val catalog = FakeCatalogRemote016()
            val prices = RecordingPriceRemote016()
            val pushed = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            assertEquals("The parent and both price writes must really be acknowledged first", 2, pushed.pushedProductPrices)
            assertEquals(0, db.syncEventOutboxDao().countAll())
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            assertEquals(Task126BusinessDataScopeStatus.READY, repository.resolveBusinessDataScope(scope).status)
            val acknowledged = prices.upsertBatches.flatten()
            assertEquals(2, acknowledged.size)
            val frozenMissingParents = SyncEventEntityIds(priceIds = acknowledged.map { it.id }.distinct().sorted())
            assertTrue(frozenMissingParents.productIds.isEmpty())
            val batch = "00000000-0000-4000-8000-000000000755"
            val fingerprint = listOf("", "", "", frozenMissingParents.priceIds.joinToString(","), "")
                .joinToString("|").hashCode().toUInt().toString(16)
            val clientEventId = "android-$batch-prices-prices_changed-0-$fingerprint"
            val legacyMetadata = kotlinx.serialization.json.buildJsonObject {
                put("task", kotlinx.serialization.json.JsonPrimitive("045"))
                put("source", kotlinx.serialization.json.JsonPrimitive("android_repository"))
                put("chunk_index", kotlinx.serialization.json.JsonPrimitive(0))
                put("chunk_count", kotlinx.serialization.json.JsonPrimitive(1))
                put("entity_ids_compacted", kotlinx.serialization.json.JsonPrimitive(false))
            }
            // Explicit historical Room shape: no structured retry metadata and no product parents in the persisted body.
            val legacyId = db.syncEventOutboxDao().insert(SyncEventOutboxEntry(ownerUserId = owner,
                storeScope = scope.storeId, domain = SyncEventDomains.PRICES, eventType = SyncEventTypes.PRICES_CHANGED,
                source = "android", sourceDeviceId = requireNotNull(db.syncEventDeviceStateDao().get()).deviceId,
                batchId = batch, clientEventId = clientEventId, changedCount = frozenMissingParents.priceIds.size,
                entityIdsJson = Json.encodeToString(frozenMissingParents), metadataJson = legacyMetadata.toString(),
                createdAtMs = 1_000_000L))
            val legacy = requireNotNull(db.syncEventOutboxDao().getById(legacyId))
            assertNull(legacy.lastErrorType)
            assertEquals(0, legacy.attemptCount)
            assertEquals(frozenMissingParents, Json.decodeFromString<SyncEventEntityIds>(legacy.entityIdsJson))
            val productsBefore = db.productDao().getAll()
            val refsBefore = productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) }
            val before = calls.size
            repository.syncEventRetryNowMs = { 1_060_000L }
            tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(configured = false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            val reconstructed = calls.drop(before).filter { it["p_client_event_id"]?.jsonPrimitive?.content == clientEventId }

            assertEquals("AND-Q01: current parent bridges cannot qualify a legacy operation whose original envelope omitted them", 0,
                reconstructed.size)
            val retained = requireNotNull(db.syncEventOutboxDao().getById(legacyId))
            assertEquals(legacy.clientEventId, retained.clientEventId)
            assertEquals(legacy.batchId, retained.batchId)
            assertEquals(legacy.sourceDeviceId, retained.sourceDeviceId)
            assertEquals(legacy.entityIdsJson, retained.entityIdsJson)
            assertEquals(legacy.metadataJson, retained.metadataJson)
            assertEquals("An unqualified legacy envelope never consumes a transport attempt", 0, retained.attemptCount)
            assertEquals(productsBefore, db.productDao().getAll())
            assertEquals(refsBefore, productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) })
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    @Test
    fun historyStablePayloadEventStopsAfterOneAttemptAndPreservesAcknowledgedSession() = runTest {
        val owner = "00000000-0000-4000-8000-000000000750"
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("task144-history-stable-event.xlsx"))
        val remoteId = requireNotNull(repository.getOrCreateRemoteId(uid))
        val sessions = FakeSessionBackupRemote023()
        val attempts = mutableListOf<SyncEventRecordRpcParams>()
        val events = object : SyncEventRemoteDataSource by FakeSyncEventRemote() {
            override suspend fun recordSyncEvent(params: SyncEventRecordRpcParams): Result<SyncEventRemoteRow> {
                attempts += params
                return Result.failure(SerializationException("fixture stable event payload"))
            }
        }
        val coordinator = HistorySessionPushCoordinator(
            repository = repository, remote = sessions, syncEventRemote = events,
            syncEventOutboxDao = db.syncEventOutboxDao(),
            authFlow = MutableStateFlow<AuthState>(AuthState.SignedIn(owner, "fixture@example.test")),
            flightOwner = SessionCloudSessionFlightOwner(), scope = backgroundScope, debounceMs = Long.MAX_VALUE)
        try {
            coordinator.runPushCycle("debounce_fired")
            assertEquals("The session upload must be real and acknowledged before its event fails", remoteId,
                sessions.upsertedChunks.flatten().single().remoteId)
            assertEquals("Stable payload failures must not spend History's transient retry budget", 1, attempts.size)
            assertTrue(repository.getPendingHistorySessionPushUids().isEmpty())
            val original = attempts.single()
            val retained = db.syncEventOutboxDao().listPending(owner, 10).single()
            assertEquals(original.clientEventId, retained.clientEventId)
            assertEquals(original.entityIds, Json.decodeFromString<SyncEventEntityIds>(retained.entityIdsJson))
            assertEquals(original.metadata, Json.decodeFromString<JsonObject>(retained.metadataJson))
            val retryNow = maxOf(System.currentTimeMillis(), retained.lastAttemptAtMs ?: 0L) + 86_400_000L
            repository.syncEventRetryNowMs = { retryNow }
            repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
                events, owner, progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
            assertEquals("Time alone never renews a stable notification failure", 1, attempts.size)
            assertEquals(retained, db.syncEventOutboxDao().getById(retained.id))
            assertNotNull(repository.getHistoryEntryByUid(uid))
        } finally { coordinator.shutdown() }
    }

    @Test
    fun legacyNetworkOutboxUpgradeReopensAtCooldownBoundaryWithOriginalEnvelope() = runTest {
        withLegacyNetworkOutbox("boundary") { owner, shop, tracker, catalog, legacy, originalWire, completedAt ->
            var now = completedAt + 299_999L
            repository.syncEventRetryNowMs = { now }
            val calls = mutableListOf<JsonObject>()
            val claimed = mutableListOf<SyncEventOutboxEntry>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                claimed += requireNotNull(db.syncEventOutboxDao().getById(legacy.id))
                deployedV6ShopEventContract(owner, payload)
            }
            suspend fun drain() = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            val products = db.productDao().getAll()
            val baseline = db.syncRecoveryBaselineDao().get()
            repeat(3) { drain() }
            assertTrue("Poll cannot shorten the legacy completion cooldown", calls.isEmpty())
            assertEquals(legacy, db.syncEventOutboxDao().getById(legacy.id))
            now++
            val resumed = drain()
            assertEquals("Upgrade must resume the old typed network failure through the actual V6 drain", 1, calls.size)
            assertEquals(originalWire, calls.single())
            assertEquals(1, resumed.syncEventOutboxRetried)
            val claim = claimed.single()
            assertEquals("The historical diagnostic retry count is preserved and incremented", 6, claim.attemptCount)
            assertEquals("Legacy diagnostic has no unproven attempts left after this send", 5,
                SyncEventRetryMetadata.decode(requireNotNull(claim.lastErrorType))?.windowAttempts)
            assertEquals(legacy.copy(attemptCount = claim.attemptCount, lastAttemptAtMs = claim.lastAttemptAtMs,
                lastErrorType = claim.lastErrorType), claim)
            assertNull(db.syncEventOutboxDao().getById(legacy.id))
            assertEquals(products, db.productDao().getAll())
            assertEquals(baseline, db.syncRecoveryBaselineDao().get())
        }
    }

    @Test
    fun legacyNetworkOutboxUpgradePersistsNewWindowAndStopsForFreshStableFailure() = runTest {
        withLegacyNetworkOutbox("stable-after-upgrade") { owner, shop, tracker, catalog, legacy, originalWire, completedAt ->
            var now = completedAt + 300_000L
            repository.syncEventRetryNowMs = { now }
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                Result.failure(SerializationException("current stable payload rejection"))
            }
            suspend fun drain() = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            drain()
            assertEquals("The admitted legacy attempt must reach the transport exactly once", listOf(originalWire), calls)
            val blocked = requireNotNull(db.syncEventOutboxDao().getById(legacy.id))
            val metadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(blocked.lastErrorType)))
            assertEquals(6, blocked.attemptCount)
            assertEquals(5, metadata.windowAttempts)
            assertEquals("blocked", metadata.phase)
            assertEquals(SyncErrorCategory.PayloadValidation, metadata.category)
            now += 86_400_000L
            repeat(3) { drain() }
            assertEquals(1, calls.size)
            assertEquals(blocked, db.syncEventOutboxDao().getById(legacy.id))
        }
    }

    @Test
    fun legacyNetworkOutboxUpgradeRejectsAmbiguousMetadataTimesAndAuthority() = runTest {
        withLegacyNetworkOutbox("invalid") { owner, shop, tracker, catalog, legacy, _, completedAt ->
            repository.syncEventRetryNowMs = { completedAt + 86_400_000L }
            var calls = 0
            val events = guardedV6Events(shop.shopId, tracker) { _, _ -> calls++; error("Invalid legacy row sent") }
            suspend fun drain() = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            for (invalid in listOf(legacy.copy(lastErrorType = "Unknown"),
                legacy.copy(lastErrorType = "RemoteForbiddenRls"), legacy.copy(lastErrorType = "RemoteSchemaUnexpected"),
                legacy.copy(lastErrorType = "NetworkOfflineOrTimeout "),
                legacy.copy(lastErrorType = "{\"v\":2}"), legacy.copy(lastErrorType = null),
                legacy.copy(lastAttemptAtMs = null), legacy.copy(lastAttemptAtMs = -1),
                legacy.copy(lastAttemptAtMs = legacy.createdAtMs - 1),
                legacy.copy(lastAttemptAtMs = Long.MAX_VALUE), legacy.copy(attemptCount = 6))) {
                db.syncEventOutboxDao().update(invalid)
                drain()
                assertEquals("Invalid legacy evidence remains byte-for-byte intact", invalid,
                    db.syncEventOutboxDao().getById(legacy.id))
            }
            db.syncEventOutboxDao().update(legacy)
            val foreign = runCatching { tracker.withBusinessDataScopeFlight(
                "00000000-0000-4000-8000-000000000899", shop) { drain() } }
            assertTrue(foreign.exceptionOrNull() is Task126BusinessDataScopeChangedException)
            tracker.updateBusinessDataScopeState(Task126BusinessDataScopeState.checking())
            assertTrue(runCatching { drain() }.exceptionOrNull() is Task126BusinessDataScopeChangedException)
            assertEquals(0, calls)
            assertEquals(legacy, db.syncEventOutboxDao().getById(legacy.id))
        }
    }

    @Test
    fun legacyNetworkOutboxUpgradeCancellationConsumesOnlyDiagnosticOpportunityAfterReopen() = runTest {
        withLegacyNetworkOutbox("cancel") { owner, shop, tracker, catalog, legacy, originalWire, completedAt ->
            var now = completedAt + 300_000L
            repository.syncEventRetryNowMs = { now }
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                throw CancellationException("diagnostic response unavailable")
            }
            val first = runCatching { tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            } }
            assertTrue(first.exceptionOrNull() is CancellationException)
            assertEquals(listOf(originalWire), calls)
            val consumed = requireNotNull(db.syncEventOutboxDao().getById(legacy.id))
            assertEquals(6, consumed.attemptCount)
            val metadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(consumed.lastErrorType)))
            assertEquals(SyncErrorCategory.Unknown, metadata.category)
            assertTrue(metadata.phase in setOf("uncertain", "in_flight"))
            val context: Context = RuntimeEnvironment.getApplication()
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java,
                "task144-q01-negative-legacy-cancel.db").allowMainThreadQueries().build()
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = tracker)
            now += 86_400_000L
            repository.syncEventRetryNowMs = { now }
            val healthy = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                deployedV6ShopEventContract(owner, payload)
            }
            repeat(3) { tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), healthy, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            } }
            assertEquals("Uncertain legacy diagnostic never receives another unproven retry budget", 1, calls.size)
            assertEquals(consumed, db.syncEventOutboxDao().getById(legacy.id))
        }
    }

    @Test
    fun legacyNetworkOutboxUpgradeInterruptedClaimCannotRestartAfterReopen() = runTest {
        withLegacyNetworkOutbox("interrupted") { owner, shop, tracker, catalog, legacy, _, completedAt ->
            var now = completedAt + 300_000L
            repository.syncEventRetryNowMs = { now }
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            var calls = 0
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls++
                entered.complete(Unit)
                hold.await()
                deployedV6ShopEventContract(owner, payload)
            }
            val flight = async { tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            } }
            entered.await()
            val claimed = requireNotNull(db.syncEventOutboxDao().getById(legacy.id))
            assertEquals("in_flight", SyncEventRetryMetadata.decode(requireNotNull(claimed.lastErrorType))?.phase)
            flight.cancel()
            flight.join()
            assertEquals("Interrupted transport preserves its already consumed durable claim", claimed,
                db.syncEventOutboxDao().getById(legacy.id))
            val context: Context = RuntimeEnvironment.getApplication()
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java,
                "task144-q01-negative-legacy-interrupted.db").allowMainThreadQueries().build()
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = tracker)
            now += 86_400_000L
            repository.syncEventRetryNowMs = { now }
            val healthy = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls++
                deployedV6ShopEventContract(owner, payload)
            }
            repeat(3) { tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), healthy, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            } }
            assertEquals("A reopened in-flight diagnostic never gains another send", 1, calls)
            assertEquals(claimed, db.syncEventOutboxDao().getById(legacy.id))
        }
    }

    @Test
    fun legacyNetworkOutboxUpgradeFreshTransientRequiresNewCooldownAndServerFloor() = runTest {
        withLegacyNetworkOutbox("fresh-transient") { owner, shop, tracker, catalog, legacy, originalWire, completedAt ->
            var now = completedAt + 300_000L
            val probeAt = now
            repository.syncEventRetryNowMs = { now }
            repository.syncEventRetryJitter = { 1.0 }
            val calls = mutableListOf<JsonObject>()
            var failure = true
            val events = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                if (failure) Result.failure(q01RetryAfterException("601"))
                else deployedV6ShopEventContract(owner, payload)
            }
            suspend fun drain() = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.drainSyncEventsFromRemote(catalog, RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            drain()
            assertEquals(listOf(originalWire), calls)
            val completed = requireNotNull(db.syncEventOutboxDao().getById(legacy.id))
            val metadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(completed.lastErrorType)))
            assertEquals("A fresh transient completes the single diagnostic opportunity", "cooldown", metadata.phase)
            assertEquals(probeAt + 601_000L, metadata.nextEligibleAtMs)
            failure = false
            for (time in listOf(probeAt + 299_999L, probeAt + 300_000L, probeAt + 600_999L)) {
                now = time
                drain()
                assertEquals("Current server floor is never shortened by cooldown or polling", 1, calls.size)
                assertEquals(completed, db.syncEventOutboxDao().getById(legacy.id))
            }
            now = probeAt + 601_000L
            drain()
            assertEquals(listOf(originalWire, originalWire), calls)
            assertNull(db.syncEventOutboxDao().getById(legacy.id))
        }
    }

    private suspend fun withLegacyNetworkOutbox(
        scenario: String,
        block: suspend (String, SelectedShop, CatalogSyncStateTracker, FakeCatalogRemote016,
            SyncEventOutboxEntry, JsonObject, Long) -> Unit
    ) {
        withQualifiedQ01CatalogOutbox("legacy-$scenario") { owner, shop, tracker, catalog ->
            val completedAt = System.currentTimeMillis() + 10_000L
            repository.syncEventRetryNowMs = { completedAt }
            val calls = mutableListOf<JsonObject>()
            val failing = guardedV6Events(shop.shopId, tracker) { _, payload ->
                calls += payload
                assertTrue(deployedV6ShopEventContract(owner, payload).isSuccess)
                Result.failure(IOException("synthetic historical network failure"))
            }
            repository.addProduct(Product(barcode = "legacy-$scenario", productName = "Acknowledged legacy $scenario"))
            tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), failing, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            assertEquals(1, calls.size)
            assertFalse(db.productRemoteRefDao().hasPendingWork())
            val produced = db.syncEventOutboxDao().listPending(owner, 10).single()
            // Pre-PR30 persisted the classifier enum plus the failure completion timestamp, not JSON.
            db.openHelper.writableDatabase.execSQL(
                "UPDATE sync_event_outbox SET attemptCount=5, lastAttemptAtMs=?, lastErrorType='NetworkOfflineOrTimeout' WHERE id=?",
                arrayOf<Any>(completedAt, produced.id))
            val legacy = requireNotNull(db.syncEventOutboxDao().getById(produced.id))
            assertNull(SyncEventRetryMetadata.decode(requireNotNull(legacy.lastErrorType)))
            val context: Context = RuntimeEnvironment.getApplication()
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java,
                "task144-q01-negative-legacy-$scenario.db").allowMainThreadQueries().build()
            assertEquals("The upgrade fixture must survive a physical Room reopen", legacy,
                db.syncEventOutboxDao().getById(legacy.id))
            val reopened = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            val currentTracker = CatalogSyncStateTracker(reopened.resolveBusinessDataScope(task126ActiveOwnerStoreScope(owner, shop)))
            assertEquals(Task126BusinessDataScopeStatus.READY, currentTracker.businessDataScopeState.value.status)
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = currentTracker)
            block(owner, shop, currentTracker, catalog, legacy, calls.single(), completedAt)
        }
    }

    @Test
    fun exhaustedLegacyUnclassifiedAndStableEventRowsNeverInventTransientRenewalFromElapsedTime() = runTest {
        val owner = "00000000-0000-4000-8000-000000000751"
        val categories = listOf(SyncErrorCategory.Unknown.name, SyncErrorCategory.PayloadValidation.name)
        categories.forEachIndexed { index, category ->
            db.syncEventOutboxDao().insert(testSyncEventOutboxEntry(ownerUserId = owner,
                clientEventId = "task144-exhausted-legacy-$index", createdAtMs = index + 1L,
                attemptCount = 5, lastErrorType = category))
        }
        val before = db.syncEventOutboxDao().listPending(owner, 10)
        repository.syncEventRetryNowMs = { 86_400_000L }
        val events = FakeSyncEventRemote()
        val summary = repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
            events, owner, progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

        assertTrue("Unclassified or stable legacy categories cannot renew", events.allRecordAttempts.isEmpty())
        assertEquals(0, summary.syncEventOutboxRetried)
        assertEquals(before, db.syncEventOutboxDao().listPending(owner, 10))
    }

    @Test
    fun catalogProducerInitialSendCountsTowardFiveAttemptWindow() = runTest {
        val owner = "00000000-0000-4000-8000-000000000746"
        val catalog = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016(configured = false)
        val events = FakeSyncEventRemote().apply { alwaysFailRecordForDomains += SyncEventDomains.CATALOG }
        var retryNow = System.currentTimeMillis()
        repository.syncEventRetryNowMs = { retryNow }
        repository.addProduct(Product(barcode = "task144-catalog-window", productName = "Catalog window"))

        val produced = repository.syncCatalogQuickWithEvents(catalog, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
        assertEquals("The actual Catalog producer must send the initial event", 1, events.allRecordAttempts.size)
        assertEquals(1, produced.syncEventOutboxPending)
        val first = events.allRecordAttempts.single()
        val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
        assertEquals(SyncEventTypes.CATALOG_CHANGED, pending.eventType)
        assertEquals(first.clientEventId, pending.clientEventId)
        assertFalse(db.productRemoteRefDao().hasPendingWork())
        retryNow = requireNotNull(pending.lastAttemptAtMs)
        repeat(4) { retry ->
            retryNow += 60_000L
            repository.drainSyncEventsFromRemote(catalog, prices, events, owner,
                progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
            assertEquals("Initial Catalog send plus each real retry counts toward the same five attempts",
                retry + 2, events.allRecordAttempts.size)
        }
        val exhausted = requireNotNull(db.syncEventOutboxDao().getById(pending.id))
        assertTrue(events.allRecordAttempts.all { it == first })
        retryNow += 60_000L // Still four minutes before a new window may begin.
        repository.drainSyncEventsFromRemote(catalog, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

        assertEquals("AND-Q01: the initial Catalog RPC must not grant a sixth send inside the first window",
            5, events.allRecordAttempts.size)
        assertEquals("The exhausted intent is retained without a hidden extra attempt", exhausted,
            db.syncEventOutboxDao().getById(pending.id))
    }

    @Test
    fun historyProducerInitialSendsCountTowardSameFiveAttemptWindow() = runTest {
        val owner = "00000000-0000-4000-8000-000000000747"
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("task144-history-window.xlsx"))
        val remoteId = requireNotNull(repository.getOrCreateRemoteId(uid))
        assertTrue("The actual repository must admit the unsent History session", uid in repository.getPendingHistorySessionPushUids())
        val sessions = FakeSessionBackupRemote023()
        val events = FakeSyncEventRemote().apply { alwaysFailRecordForDomains += SyncEventDomains.HISTORY }
        val coordinator = HistorySessionPushCoordinator(
            repository = repository, remote = sessions, syncEventRemote = events,
            syncEventOutboxDao = db.syncEventOutboxDao(),
            authFlow = MutableStateFlow<AuthState>(AuthState.SignedIn(owner, "fixture@example.test")),
            flightOwner = SessionCloudSessionFlightOwner(), scope = backgroundScope, debounceMs = Long.MAX_VALUE)
        try {
            coordinator.runPushCycle("debounce_fired")
            assertEquals("The real History upload precedes notification retries", remoteId,
                sessions.upsertedChunks.flatten().single().remoteId)
            assertEquals("All three initial producer RPCs must be traversed", 3, events.allRecordAttempts.size)
            val first = events.allRecordAttempts.first()
            assertEquals(SyncEventDomains.HISTORY, first.domain)
            assertEquals(listOf(remoteId), requireNotNull(first.entityIds).sessionIds)
            val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
            assertEquals(SyncEventTypes.HISTORY_CHANGED, pending.eventType)
            assertEquals(first.clientEventId, pending.clientEventId)
            assertTrue("The underlying session is acknowledged; only its event is pending",
                repository.getPendingHistorySessionPushUids().isEmpty())
            var retryNow = requireNotNull(pending.lastAttemptAtMs)
            repository.syncEventRetryNowMs = { retryNow }
            repeat(2) { retry ->
                retryNow += 60_000L
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
                    events, owner, progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
                assertEquals("Initial History sends and outbox sends share a five-attempt window",
                    retry + 4, events.allRecordAttempts.size)
            }
            val exhausted = requireNotNull(db.syncEventOutboxDao().getById(pending.id))
            assertTrue(events.allRecordAttempts.all { it == first })
            retryNow += 60_000L
            repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
                events, owner, progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

            assertEquals("AND-Q01: History's three initial RPCs must not be forgotten when the queue drains",
                5, events.allRecordAttempts.size)
            assertEquals(exhausted, db.syncEventOutboxDao().getById(pending.id))
        } finally { coordinator.shutdown() }
    }

    @Test
    fun catalogEventCancellationKeepsDurableIntentBeforeRpcAndExactReplayAfterReopen() = runTest {
        verifyCatalogEventIntentBeforeRpcAndReplayAfterReopen(cancelAfterCommit = true)
    }

    @Test
    fun catalogEventUnknownAckKeepsDurableIntentBeforeRpcAndExactReplayAfterReopen() = runTest {
        verifyCatalogEventIntentBeforeRpcAndReplayAfterReopen(cancelAfterCommit = false)
    }

    private suspend fun verifyCatalogEventIntentBeforeRpcAndReplayAfterReopen(cancelAfterCommit: Boolean) {
        val scenario = if (cancelAfterCommit) "cancel" else "unknown-ack"
        val context: Context = RuntimeEnvironment.getApplication()
        val databaseName = "task144-catalog-event-$scenario.db"
        val owner = "00000000-0000-4000-8000-000000000748"
        db.close()
        context.deleteDatabase(databaseName)
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).allowMainThreadQueries().build()
        db = open()
        try {
            var retryNow = System.currentTimeMillis()
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.syncEventRetryNowMs = { retryNow }
            repository.addProduct(Product(barcode = "task144-event-$scenario", productName = "Durable $scenario"))
            val catalog = FakeCatalogRemote016()
            val prices = RecordingPriceRemote016(configured = false)
            val server = FakeSyncEventRemote()
            var durableAtTransport: SyncEventOutboxEntry? = null
            var committed: SyncEventRecordRpcParams? = null
            val lostReply = object : SyncEventRemoteDataSource by server {
                override suspend fun recordSyncEvent(params: SyncEventRecordRpcParams): Result<SyncEventRemoteRow> {
                    durableAtTransport = db.syncEventOutboxDao().getByOperationKey(owner, requireNotNull(params.clientEventId))
                    val accepted = server.recordSyncEvent(params).getOrThrow()
                    committed = params
                    check(accepted.clientEventId == params.clientEventId)
                    return Result.failure(if (cancelAfterCommit) CancellationException("fixture cancelled after event commit")
                        else IOException("fixture lost event ACK after commit"))
                }
            }
            val produced = runCatching {
                repository.syncCatalogQuickWithEvents(catalog, prices, lostReply, owner,
                    progressReporter = CatalogSyncProgressReporter { }).getOrThrow()
            }
            val original = requireNotNull(committed)
            assertEquals("The real producer must reach and commit exactly one Catalog event", 1, server.allRecordAttempts.size)
            assertEquals(1, server.emittedRows.count { it.clientEventId == original.clientEventId })
            assertEquals("Only the response is lost; local product ACK must already be durable", false,
                db.productRemoteRefDao().hasPendingWork())
            if (cancelAfterCommit) assertTrue(produced.exceptionOrNull() is CancellationException)
            else assertTrue(produced.isSuccess)
            assertNotNull("AND-Q01: the Catalog event intent must be durable before the first RPC, including cancellation",
                durableAtTransport)
            val beforeRpc = requireNotNull(durableAtTransport)
            assertEquals(original.clientEventId, beforeRpc.clientEventId)
            assertEquals(original.batchId, beforeRpc.batchId)
            assertEquals(original.sourceDeviceId, beforeRpc.sourceDeviceId)
            assertEquals(original.entityIds, Json.decodeFromString<SyncEventEntityIds>(beforeRpc.entityIdsJson))
            assertEquals(original.metadata, Json.decodeFromString<JsonObject>(beforeRpc.metadataJson))
            val queued = requireNotNull(db.syncEventOutboxDao().getByOperationKey(owner, requireNotNull(original.clientEventId)))
            db.close()
            db = open()
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.syncEventRetryNowMs = { retryNow }
            assertEquals("Restart preserves the original event intent and retry evidence", queued,
                db.syncEventOutboxDao().getById(queued.id))
            retryNow = maxOf(retryNow, queued.lastAttemptAtMs ?: retryNow) + 300_000L
            val replay = repository.drainSyncEventsFromRemote(catalog, prices, server, owner,
                progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

            assertEquals("Restart must retry the exact original committed operation", listOf(original, original), server.allRecordAttempts)
            assertEquals("Unknown ACK replay cannot duplicate the server event", 1,
                server.emittedRows.count { it.clientEventId == original.clientEventId })
            assertEquals(1, replay.syncEventOutboxRetried)
            assertNull(db.syncEventOutboxDao().getById(queued.id))
            assertEquals("Durable $scenario", repository.findProductByBarcode("task144-event-$scenario")?.productName)
        } finally {
            if (db.isOpen) db.close()
            context.deleteDatabase(databaseName)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    @Test
    fun legacyInvalidSupplierRetainsDependentProductAndAcknowledgesIndependentSiblingInSamePush() = runTest {
        withQualifiedQ01CatalogOutbox("t11-local-text-dependent-independent") { owner, shop, tracker, catalog ->
            // All three business rows are genuine local writes in a qualified same-shop Room store.
            // Creation legitimately starts at revision 0/0 with appliedAt null; perform real edits
            // to establish the strictly newer revisions asserted below, without replacing identities.
            assertNull(repository.onCatalogChanged)
            assertNull(repository.onProductCatalogChanged)
            val createdSupplier = requireNotNull(repository.addSupplier("T11 rejected supplier draft"))
            repository.addProduct(Product(barcode = "t11-dependent", productName = "Dependent product draft",
                supplierId = createdSupplier.id))
            repository.addProduct(Product(barcode = "t11-independent", productName = "Independent sibling draft"))
            val createdDependent = requireNotNull(repository.findProductByBarcode("t11-dependent"))
            val createdIndependent = requireNotNull(repository.findProductByBarcode("t11-independent"))
            val supplierIdentity = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(createdSupplier.id)).remoteId
            val dependentCreatedRef = requireNotNull(db.productRemoteRefDao().getByProductId(createdDependent.id))
            val independentCreatedRef = requireNotNull(db.productRemoteRefDao().getByProductId(createdIndependent.id))
            val dependentIdentity = dependentCreatedRef.remoteId
            val independentIdentity = independentCreatedRef.remoteId
            repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, createdSupplier.id, "T11 rejected supplier")
            repository.updateProduct(createdDependent.copy(productName = "Dependent product"))
            repository.updateProduct(createdIndependent.copy(productName = "Independent sibling"))
            // Synthetic persisted legacy input only: the real repository writes above already
            // established identity and a pending revision. No fake dirty flag or extra row is added.
            val legacyInvalidName = "X".repeat(CatalogTextPolicy.Limits.SUPPLIER_NAME + 1)
            db.supplierDao().rename(createdSupplier.id, legacyInvalidName)
            val supplier = requireNotNull(repository.getSupplierById(createdSupplier.id))
            val dependent = requireNotNull(repository.findProductByBarcode("t11-dependent"))
            val independent = requireNotNull(repository.findProductByBarcode("t11-independent"))
            val supplierBefore = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            val dependentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(dependent.id))
            val independentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
            assertEquals(createdSupplier.id, supplier.id)
            assertEquals(createdDependent.id, dependent.id)
            assertEquals(createdIndependent.id, independent.id)
            assertEquals(supplierIdentity, supplierBefore.remoteId)
            assertEquals(dependentIdentity, dependentBefore.remoteId)
            assertEquals(independentIdentity, independentBefore.remoteId)
            assertEquals(1, db.supplierDao().count())
            assertEquals(2, db.productDao().count())
            val productsBefore = db.productDao().getAll().sortedBy { it.id }
            val baselineBefore = requireNotNull(db.syncRecoveryBaselineDao().get())
            val bindingBefore = requireNotNull(db.businessDataScopeBindingDao().get())
            assertEquals(supplier.id, dependent.supplierId)
            assertNull(independent.supplierId)
            assertNull(supplierBefore.lastRemoteAppliedAt)
            assertNull(dependentBefore.lastRemoteAppliedAt)
            assertNull(independentBefore.lastRemoteAppliedAt)
            assertTrue(supplierBefore.localChangeRevision > supplierBefore.lastSyncedLocalRevision)
            assertTrue(dependentBefore.localChangeRevision > dependentBefore.lastSyncedLocalRevision)
            assertTrue(independentBefore.localChangeRevision > independentBefore.lastSyncedLocalRevision)
            // Genuine edits append local intent evidence; these rows are neither cloud work nor ACKs.
            val intentEntriesBefore = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(2, intentEntriesBefore.size)
            assertEquals(intentEntriesBefore.size, db.syncEventOutboxDao().countAll())
            assertTrue(intentEntriesBefore.all { it.eventType == BUSINESS_RESOLUTION_EVENT })
            val intentsBefore = intentEntriesBefore.map { BusinessResolutionLedger.decode(it) }
            assertEquals(setOf("intent_provenance"), intentsBefore.map { it.kind }.toSet())
            assertEquals(setOf(dependent.id, independent.id), intentsBefore.map { it.productId }.toSet())
            assertEquals(2, intentsBefore.map { it.recordId }.distinct().size)
            val expectedIntentScope = BusinessResolutionScope(owner, bindingBefore.storeId, shop.shopId,
                bindingBefore.localStoreId, bindingBefore.syncProtocolVersion, bindingBefore.schemaVersion,
                bindingBefore.storeEpoch, baselineBefore.deviceId)
            for ((product, currentRef, createdRef) in listOf(
                Triple(dependent, dependentBefore, dependentCreatedRef),
                Triple(independent, independentBefore, independentCreatedRef)
            )) {
                val record = intentsBefore.single { it.productId == product.id }
                assertEquals(expectedIntentScope, record.scope)
                assertEquals(baselineBefore.generationId, record.generationId)
                assertEquals(decodeRecoveryCheckpointJson(baselineBefore.checkpointJson).checkpointDigest,
                    record.checkpointDigest)
                assertEquals(currentRef.remoteId, record.remoteId)
                assertEquals(CatalogIntentProvenance(currentRef.localChangeRevision, createdRef.localChangeRevision,
                    CatalogProductSnapshot.from(product), listOf("productname"), null, emptyList()), record.intent)
                assertNull(record.decision)
                assertNull(record.transfer)
                assertNull(record.acknowledgement)
            }

            val localRejection = runCatching { CatalogTextCanonicalizer.supplierName(supplier.name) }.exceptionOrNull()
            assertTrue(localRejection is CatalogTextValidationException)
            localRejection as CatalogTextValidationException
            assertEquals(CatalogTextField.SUPPLIER_NAME, localRejection.rejection.field)
            assertEquals(CatalogTextPolicy.RejectionReason.TOO_LONG, localRejection.rejection.reason)
            val supplierAttempts = mutableListOf<List<InventorySupplierRow>>()
            val productAttempts = mutableListOf<List<InventoryProductRow>>()
            val order = mutableListOf<String>()
            var independentReceiptAtTransport: SyncEventOutboxEntry? = null
            val remote = object : CatalogRemoteDataSource by catalog {
                override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>): Result<Unit> {
                    supplierAttempts += rows.toList()
                    order += "supplier_sent_unexpectedly"
                    return catalog.upsertSuppliers(rows)
                }
                override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertSuppliers(rows)
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> {
                    productAttempts += rows.toList()
                    order += "products_acknowledged"
                    assertTrue(rows.all { it.ownerUserId == owner && it.shopId == shop.shopId })
                    // Do not filter the dependent row here: the production admission must exclude it.
                    val receipt = db.syncEventOutboxDao().listPending(owner, 10)
                        .single { it.eventType == BUSINESS_WRITE_EVENT && it.domain == "PRODUCTS" }
                    val attempt = Json.decodeFromString<BusinessWriteAttempt>(receipt.metadataJson)
                    validateBusinessWritePayload(attempt)
                    assertEquals(owner, attempt.owner)
                    assertEquals(shop.shopId, attempt.shop)
                    assertEquals(bindingBefore.storeId, attempt.store)
                    assertEquals(baselineBefore.generationId, attempt.generation)
                    assertEquals(baselineBefore.deviceId, attempt.device)
                    assertEquals(rows, attempt.payload.products)
                    assertEquals(listOf(independentBefore.remoteId), attempt.payload.revisions.map { it.remoteId })
                    assertEquals("PRODUCT", attempt.payload.revisions.single().domain)
                    assertEquals(independentBefore.localChangeRevision.toLong(), attempt.payload.revisions.single().revision)
                    assertEquals(1, receipt.attemptCount)
                    independentReceiptAtTransport = receipt
                    return catalog.upsertProducts(rows)
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertProducts(rows)
                }
            }
            val events = FakeSyncEventRemote()
            val prices = RecordingPriceRemote016(configured = false)
            val result = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop)
            }
            val supplierAfter = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            val dependentAfter = requireNotNull(db.productRemoteRefDao().getByProductId(dependent.id))
            val independentAfter = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
            val retained = db.syncEventOutboxDao().listPending(owner, 10)
            val pendingProductIds = db.productDao().getCatalogPushCandidates().map { it.product.id }.toSet()
            println("t11_local_typed result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"} " +
                "supplierAttempts=${supplierAttempts.size} productAttemptIds=${productAttempts.flatten().map { it.id }} " +
                "acceptedProductIds=${catalog.upsertedProducts.flatten().map { it.id }} " +
                "pendingProductIds=$pendingProductIds retainedKinds=${retained.map { it.domain }}")

            // The exact local typed failure must survive the independent work; no false success.
            val failure = result.exceptionOrNull()
            assertTrue(failure is CatalogTextValidationException)
            failure as CatalogTextValidationException
            assertEquals(localRejection.rejection, failure.rejection)
            assertEquals(0, supplierAttempts.size)
            assertTrue("Text validation must not manufacture a supplier business receipt",
                retained.none { it.eventType == BUSINESS_WRITE_EVENT && it.domain == "SUPPLIERS" })
            assertEquals(supplierBefore, supplierAfter)
            assertEquals(dependentBefore, dependentAfter)
            assertTrue("A dependent product must never reach transport while its supplier is rejected",
                productAttempts.flatten().none { it.id == dependentBefore.remoteId })
            assertTrue(catalog.upsertedSuppliers.isEmpty())

            // Positive: Q receives a real repository ACK in this SAME invocation; no second push or Retry.
            // The aggregate failure was asserted above; only Q is acknowledged here.
            assertEquals("T11 independent sibling must progress despite a local typed supplier rejection; order=$order",
                listOf(independentBefore.remoteId), catalog.upsertedProducts.flatten().map { it.id })
            assertEquals(listOf("products_acknowledged"), order)
            assertEquals(1, productAttempts.size)
            assertEquals(independentBefore.localChangeRevision, independentAfter.localChangeRevision)
            assertEquals(independentBefore.localChangeRevision, independentAfter.lastSyncedLocalRevision)
            assertNotNull(independentAfter.lastRemoteAppliedAt)
            assertNotNull(independentAfter.lastRemotePayloadFingerprint)
            assertNull(independentAfter.localChangedFields)
            assertEquals(setOf(dependent.id), pendingProductIds)
            // Initial provenance is immutable; only Q's genuine dispatch appends its exact lineage successor.
            val initialIntentIds = intentEntriesBefore.map { it.id }.toSet()
            assertEquals(intentEntriesBefore.sortedBy { it.id },
                retained.filter { it.id in initialIntentIds }.sortedBy { it.id })
            val dispatchedIntentEntry = retained.single { it.id !in initialIntentIds }
            val dispatchedIntent = BusinessResolutionLedger.decode(dispatchedIntentEntry)
            val independentIntent = intentsBefore.single { it.remoteId == independentBefore.remoteId }
            val acknowledgedReceipt = requireNotNull(independentReceiptAtTransport)
            assertEquals(independentIntent.copy(recordId = dispatchedIntent.recordId,
                intent = requireNotNull(independentIntent.intent).copy(
                    dispatchOperationKeys = listOf(acknowledgedReceipt.clientEventId),
                    supersedesProvenanceId = independentIntent.recordId)), dispatchedIntent)
            assertEquals(intentEntriesBefore.size + 1, retained.size)
            assertEquals(retained.size, db.syncEventOutboxDao().countAll())
            assertNull(db.syncEventOutboxDao().getById(acknowledgedReceipt.id))
            val notification = events.recordedParams.single { it.domain == SyncEventDomains.CATALOG }
            assertEquals(SyncEventEntityIds(productIds = listOf(independentBefore.remoteId)), notification.entityIds)
            assertEquals(1, events.recordedParams.size)
            assertEquals(1, events.emittedRows.size)
            assertEquals(productsBefore, db.productDao().getAll().sortedBy { it.id })
            assertEquals(listOf(supplier), db.supplierDao().getAll())
            assertEquals(baselineBefore, db.syncRecoveryBaselineDao().get())
            assertEquals(bindingBefore, db.businessDataScopeBindingDao().get())
            assertNull(db.syncRecoveryJournalDao().get())
            assertEquals(0, db.productPriceDao().countAll())
            assertEquals(0, db.historyEntryDao().countUserVisible())
            assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
            db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use {
                assertFalse("The persisted supplier relation remains valid", it.moveToFirst())
            }
        }
    }

    @Test
    fun supplierResponseDecodeAfterCommitRetainsReceiptAndStopsProtectedPush() = runTest {
        withQualifiedQ01CatalogOutbox("t11-response-decode-global") { owner, shop, tracker, catalog ->
            // All three business rows are genuine local writes in a qualified same-shop Room store.
            // Creation legitimately starts at revision 0/0 with appliedAt null; perform real edits
            // to establish the strictly newer revisions asserted below, without replacing identities.
            assertNull(repository.onCatalogChanged)
            assertNull(repository.onProductCatalogChanged)
            val createdSupplier = requireNotNull(repository.addSupplier("T11 rejected supplier draft"))
            repository.addProduct(Product(barcode = "t11-dependent", productName = "Dependent product draft",
                supplierId = createdSupplier.id))
            repository.addProduct(Product(barcode = "t11-independent", productName = "Independent sibling draft"))
            val createdDependent = requireNotNull(repository.findProductByBarcode("t11-dependent"))
            val createdIndependent = requireNotNull(repository.findProductByBarcode("t11-independent"))
            val supplierIdentity = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(createdSupplier.id)).remoteId
            val dependentCreatedRef = requireNotNull(db.productRemoteRefDao().getByProductId(createdDependent.id))
            val independentCreatedRef = requireNotNull(db.productRemoteRefDao().getByProductId(createdIndependent.id))
            val dependentIdentity = dependentCreatedRef.remoteId
            val independentIdentity = independentCreatedRef.remoteId
            repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, createdSupplier.id, "T11 rejected supplier")
            repository.updateProduct(createdDependent.copy(productName = "Dependent product"))
            repository.updateProduct(createdIndependent.copy(productName = "Independent sibling"))
            val supplier = requireNotNull(repository.getSupplierById(createdSupplier.id))
            val dependent = requireNotNull(repository.findProductByBarcode("t11-dependent"))
            val independent = requireNotNull(repository.findProductByBarcode("t11-independent"))
            val supplierBefore = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            val dependentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(dependent.id))
            val independentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
            assertEquals(createdSupplier.id, supplier.id)
            assertEquals(createdDependent.id, dependent.id)
            assertEquals(createdIndependent.id, independent.id)
            assertEquals(supplierIdentity, supplierBefore.remoteId)
            assertEquals(dependentIdentity, dependentBefore.remoteId)
            assertEquals(independentIdentity, independentBefore.remoteId)
            assertEquals(1, db.supplierDao().count())
            assertEquals(2, db.productDao().count())
            val productsBefore = db.productDao().getAll().sortedBy { it.id }
            val baselineBefore = requireNotNull(db.syncRecoveryBaselineDao().get())
            val bindingBefore = requireNotNull(db.businessDataScopeBindingDao().get())
            assertEquals(supplier.id, dependent.supplierId)
            assertNull(independent.supplierId)
            assertNull(supplierBefore.lastRemoteAppliedAt)
            assertNull(dependentBefore.lastRemoteAppliedAt)
            assertNull(independentBefore.lastRemoteAppliedAt)
            assertTrue(supplierBefore.localChangeRevision > supplierBefore.lastSyncedLocalRevision)
            assertTrue(dependentBefore.localChangeRevision > dependentBefore.lastSyncedLocalRevision)
            assertTrue(independentBefore.localChangeRevision > independentBefore.lastSyncedLocalRevision)
            // Genuine edits append local intent evidence; these rows are neither cloud work nor ACKs.
            val intentEntriesBefore = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(2, intentEntriesBefore.size)
            assertEquals(intentEntriesBefore.size, db.syncEventOutboxDao().countAll())
            assertTrue(intentEntriesBefore.all { it.eventType == BUSINESS_RESOLUTION_EVENT })
            val intentsBefore = intentEntriesBefore.map { BusinessResolutionLedger.decode(it) }
            assertEquals(setOf("intent_provenance"), intentsBefore.map { it.kind }.toSet())
            assertEquals(setOf(dependent.id, independent.id), intentsBefore.map { it.productId }.toSet())
            assertEquals(2, intentsBefore.map { it.recordId }.distinct().size)
            val expectedIntentScope = BusinessResolutionScope(owner, bindingBefore.storeId, shop.shopId,
                bindingBefore.localStoreId, bindingBefore.syncProtocolVersion, bindingBefore.schemaVersion,
                bindingBefore.storeEpoch, baselineBefore.deviceId)
            for ((product, currentRef, createdRef) in listOf(
                Triple(dependent, dependentBefore, dependentCreatedRef),
                Triple(independent, independentBefore, independentCreatedRef)
            )) {
                val record = intentsBefore.single { it.productId == product.id }
                assertEquals(expectedIntentScope, record.scope)
                assertEquals(baselineBefore.generationId, record.generationId)
                assertEquals(decodeRecoveryCheckpointJson(baselineBefore.checkpointJson).checkpointDigest,
                    record.checkpointDigest)
                assertEquals(currentRef.remoteId, record.remoteId)
                assertEquals(CatalogIntentProvenance(currentRef.localChangeRevision, createdRef.localChangeRevision,
                    CatalogProductSnapshot.from(product), listOf("productname"), null, emptyList()), record.intent)
                assertNull(record.decision)
                assertNull(record.transfer)
                assertNull(record.acknowledgement)
            }

            val stableFailure = SerializationException("fixture response decode failed after supplier commit")
            assertEquals(SyncErrorCategory.PayloadValidation, SyncErrorClassifier.classify(stableFailure).category)
            val supplierAttempts = mutableListOf<List<InventorySupplierRow>>()
            val productAttempts = mutableListOf<List<InventoryProductRow>>()
            val order = mutableListOf<String>()
            var supplierReceiptAtTransport: SyncEventOutboxEntry? = null
            val remote = object : CatalogRemoteDataSource by catalog {
                override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>): Result<Unit> {
                    supplierAttempts += rows.toList()
                    order += "supplier_committed_response_decode_failed"
                    assertEquals(listOf(supplierBefore.remoteId), rows.map { it.id })
                    assertTrue(rows.all { it.ownerUserId == owner && it.shopId == shop.shopId })
                    // Observe the real sealed receipt before committing remotely and losing response decoding.
                    val receipt = db.syncEventOutboxDao().listPending(owner, 10)
                        .single { it.eventType == BUSINESS_WRITE_EVENT && it.domain == "SUPPLIERS" }
                    val attempt = Json.decodeFromString<BusinessWriteAttempt>(receipt.metadataJson)
                    validateBusinessWritePayload(attempt)
                    assertEquals(owner, attempt.owner)
                    assertEquals(shop.shopId, attempt.shop)
                    assertEquals("shop:${shop.shopId}", attempt.store)
                    assertEquals(baselineBefore.generationId, attempt.generation)
                    assertEquals(rows, attempt.payload.suppliers)
                    assertEquals(supplierBefore.localChangeRevision.toLong(), attempt.payload.revisions.single().revision)
                    assertEquals(1, receipt.attemptCount)
                    supplierReceiptAtTransport = receipt
                    catalog.upsertSuppliers(rows).getOrThrow()
                    return Result.failure(stableFailure)
                }
                override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertSuppliers(rows)
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> {
                    productAttempts += rows.toList()
                    order += "products_acknowledged"
                    assertTrue(rows.all { it.ownerUserId == owner && it.shopId == shop.shopId })
                    // Do not filter the dependent row here: the production admission must exclude it.
                    return catalog.upsertProducts(rows)
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertProducts(rows)
                }
            }
            val events = FakeSyncEventRemote()
            val prices = RecordingPriceRemote016(configured = false)
            val result = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop)
            }
            val supplierAfter = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            val dependentAfter = requireNotNull(db.productRemoteRefDao().getByProductId(dependent.id))
            val independentAfter = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
            val retained = db.syncEventOutboxDao().listPending(owner, 10)
            val pendingProductIds = db.productDao().getCatalogPushCandidates().map { it.product.id }.toSet()
            println("t11_response_decode_global result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"} " +
                "supplierAttempts=${supplierAttempts.size} productAttemptIds=${productAttempts.flatten().map { it.id }} " +
                "acceptedProductIds=${catalog.upsertedProducts.flatten().map { it.id }} " +
                "pendingProductIds=$pendingProductIds retainedKinds=${retained.map { it.domain }}")

            // Negative: S remains diagnosed and P cannot escape through a merely allocated supplier bridge.
            assertEquals(1, supplierAttempts.size)
            val originalReceipt = requireNotNull(supplierReceiptAtTransport)
            val rejected = retained.single { it.eventType == BUSINESS_WRITE_EVENT && it.domain == "SUPPLIERS" }
            assertEquals(originalReceipt.clientEventId, rejected.clientEventId)
            assertEquals(originalReceipt.metadataJson, rejected.metadataJson)
            assertEquals(originalReceipt.entityIdsJson, rejected.entityIdsJson)
            assertEquals(originalReceipt.sourceDeviceId, rejected.sourceDeviceId)
            assertEquals(originalReceipt.storeScope, rejected.storeScope)
            assertEquals(1, rejected.attemptCount)
            assertFalse(rejected.lastErrorType.isNullOrBlank())
            assertEquals(supplierBefore, supplierAfter)
            assertEquals(dependentBefore, dependentAfter)
            assertTrue("A dependent product must never reach transport while its supplier is rejected",
                productAttempts.flatten().none { it.id == dependentBefore.remoteId })
            assertEquals(listOf(supplierBefore.remoteId), catalog.upsertedSuppliers.flatten().map { it.id })
            assertTrue(stableFailure === result.exceptionOrNull())
            assertTrue("A response decode failure has unknown local ACK outcome, not a per-item noncommit proof",
                productAttempts.isEmpty())
            assertTrue(catalog.upsertedProducts.isEmpty())
            assertEquals(listOf("supplier_committed_response_decode_failed"), order)
            assertEquals(independentBefore, independentAfter)
            assertEquals(setOf(dependent.id, independent.id), pendingProductIds)
            val initialIntentIds = intentEntriesBefore.map { it.id }.toSet()
            assertEquals(intentEntriesBefore.sortedBy { it.id },
                retained.filter { it.id in initialIntentIds }.sortedBy { it.id })
            assertEquals(listOf(rejected), retained.filterNot { it.id in initialIntentIds })
            assertEquals(intentEntriesBefore.size + 1, db.syncEventOutboxDao().countAll())
            assertTrue(events.recordedParams.isEmpty())
            assertTrue(events.emittedRows.isEmpty())
            assertEquals(productsBefore, db.productDao().getAll().sortedBy { it.id })
            assertEquals(listOf(supplier), db.supplierDao().getAll())
            assertEquals(baselineBefore, db.syncRecoveryBaselineDao().get())
            assertEquals(bindingBefore, db.businessDataScopeBindingDao().get())
            assertNull(db.syncRecoveryJournalDao().get())
            assertEquals(0, db.productPriceDao().countAll())
            assertEquals(0, db.historyEntryDao().countUserVisible())
            assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
            db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use {
                assertFalse("The persisted supplier relation remains valid", it.moveToFirst())
            }
        }
    }

    @Test
    fun acknowledgedSupplierWithInvalidLocalRenameStillAllowsFreshDependentProduct() = runTest {
        withQualifiedQ01CatalogOutbox("t11-acknowledged-supplier-invalid-rename") { owner, shop, tracker, catalog ->
            val supplier = requireNotNull(repository.addSupplier("Previously acknowledged supplier"))
            val events = FakeSyncEventRemote()
            val prices = RecordingPriceRemote016(configured = false)
            tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop).getOrThrow()
            }
            val acknowledged = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            assertNotNull(acknowledged.lastRemoteAppliedAt)
            assertNotNull(acknowledged.lastRemotePayloadFingerprint)
            assertEquals(1, catalog.upsertedSuppliers.size)
            repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, "New valid local rename")
            // Persisted legacy input; the real rename already established its dirty revision.
            db.supplierDao().rename(supplier.id, "X".repeat(CatalogTextPolicy.Limits.SUPPLIER_NAME + 1))
            val dirtySupplier = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            assertTrue(dirtySupplier.localChangeRevision > dirtySupplier.lastSyncedLocalRevision)
            assertEquals(acknowledged.lastRemoteAppliedAt, dirtySupplier.lastRemoteAppliedAt)
            assertEquals(acknowledged.lastRemotePayloadFingerprint, dirtySupplier.lastRemotePayloadFingerprint)
            repository.addProduct(Product(barcode = "t11-prior-ack-dependent", productName = "Fresh dependent",
                supplierId = supplier.id))
            val product = requireNotNull(repository.findProductByBarcode("t11-prior-ack-dependent"))
            val before = requireNotNull(db.productRemoteRefDao().getByProductId(product.id))
            assertNull(before.lastRemoteAppliedAt)
            val result = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(catalog, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop)
            }
            assertTrue(result.exceptionOrNull() is CatalogTextValidationException)
            assertEquals("Dirty rename does not erase the supplier's prior remote existence proof",
                listOf(before.remoteId), catalog.upsertedProducts.flatten().map { it.id })
            assertEquals(acknowledged.remoteId, catalog.upsertedProducts.single().single().supplierId)
            assertEquals(1, catalog.upsertedSuppliers.size)
            val after = requireNotNull(db.productRemoteRefDao().getByProductId(product.id))
            assertNotNull(after.lastRemoteAppliedAt)
            assertEquals(before.localChangeRevision, after.lastSyncedLocalRevision)
            assertEquals(dirtySupplier, db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            assertEquals(product, db.productDao().getById(product.id))
            assertEquals(SyncEventEntityIds(productIds = listOf(before.remoteId)), events.recordedParams.last().entityIds)
            assertTrue(db.productDao().getCatalogPushCandidates().isEmpty())
            assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
        }
    }

    @Test
    fun sealedProductWithoutSupplierReplaysAfterDatabaseReopenBeforeCurrentEditWithRejectedSupplier() = runTest {
        val scenario = "t11-sealed-nil-a-related-b"
        withQualifiedQ01CatalogOutbox(scenario) { owner, shop, tracker, catalog ->
            repository.addProduct(Product(barcode = "t11-sealed-a", productName = "Sealed A"))
            val productA = requireNotNull(repository.findProductByBarcode("t11-sealed-a"))
            val refA = requireNotNull(db.productRemoteRefDao().getByProductId(productA.id))
            var sentReceipt: SyncEventOutboxEntry? = null
            val lostAck = object : CatalogRemoteDataSource by catalog {
                override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> {
                    sentReceipt = db.syncEventOutboxDao().listPending(owner, 10)
                        .single { it.eventType == BUSINESS_WRITE_EVENT && it.domain == "PRODUCTS" }
                    assertNull(rows.single().supplierId)
                    catalog.upsertProducts(rows).getOrThrow()
                    return Result.failure(IOException("synthetic committed A with lost ACK"))
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertProducts(rows)
                }
            }
            val events = FakeSyncEventRemote()
            val prices = RecordingPriceRemote016(configured = false)
            val first = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(lostAck, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop)
            }
            assertTrue(first.exceptionOrNull() is IOException)
            val wireA = catalog.upsertedProducts.single()
            val retainedA = requireNotNull(db.syncEventOutboxDao().getById(requireNotNull(sentReceipt).id))
            assertEquals(requireNotNull(sentReceipt).metadataJson, retainedA.metadataJson)
            assertNull(db.productRemoteRefDao().getByProductId(productA.id)?.lastRemoteAppliedAt)

            val supplierB = requireNotNull(repository.addSupplier("Supplier for current B"))
            repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplierB.id, "Supplier B edited")
            repository.updateProduct(productA.copy(productName = "Current B", supplierId = supplierB.id))
            db.supplierDao().rename(supplierB.id, "X".repeat(CatalogTextPolicy.Limits.SUPPLIER_NAME + 1))
            val bodyB = requireNotNull(repository.findProductByBarcode("t11-sealed-a"))
            val refB = requireNotNull(db.productRemoteRefDao().getByProductId(productA.id))
            val supplierRefB = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplierB.id))
            assertTrue(refB.localChangeRevision > refA.localChangeRevision)
            assertNull(supplierRefB.lastRemoteAppliedAt)
            val context: Context = RuntimeEnvironment.getApplication()
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java,
                "task144-q01-negative-$scenario.db").allowMainThreadQueries().build()
            assertEquals(retainedA, db.syncEventOutboxDao().getById(retainedA.id))
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader,
                businessDataScopeRuntimeGuard = tracker)
            var replays = 0
            val healthy = object : CatalogRemoteDataSource by catalog {
                override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> {
                    val replay = requireNotNull(db.syncEventOutboxDao().getById(retainedA.id))
                    assertEquals(retainedA.clientEventId, replay.clientEventId)
                    assertEquals(retainedA.metadataJson, replay.metadataJson)
                    assertEquals(retainedA.attemptCount + 1, replay.attemptCount)
                    assertEquals(wireA, rows)
                    assertNull(rows.single().supplierId)
                    replays++
                    return catalog.upsertProducts(rows)
                }
                override suspend fun upsertProducts(rows: List<InventoryProductRow>, shopId: String?): Result<Unit> {
                    assertEquals(shop.shopId, shopId)
                    return upsertProducts(rows)
                }
            }
            val result = tracker.withBusinessDataScopeFlight(owner, shop) {
                repository.syncCatalogQuickWithEvents(healthy, prices, events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = shop)
            }
            assertTrue(result.exceptionOrNull() is CatalogTextValidationException)
            assertEquals("Replay admission for sealed A must not inspect B's new supplier", 1, replays)
            assertEquals(listOf(wireA, wireA), catalog.upsertedProducts)
            assertTrue(catalog.upsertedSuppliers.isEmpty())
            val after = requireNotNull(db.productRemoteRefDao().getByProductId(productA.id))
            assertEquals(refB.localChangeRevision, after.localChangeRevision)
            assertEquals(refA.localChangeRevision, after.lastSyncedLocalRevision)
            assertNotNull(after.lastRemoteAppliedAt)
            assertEquals(refB.localChangedFields, after.localChangedFields)
            assertEquals(bodyB, repository.findProductByBarcode("t11-sealed-a"))
            assertEquals(supplierRefB, db.supplierRemoteRefDao().getBySupplierId(supplierB.id))
            assertNull(db.syncEventOutboxDao().getById(retainedA.id))
            assertEquals(setOf(productA.id), db.productDao().getCatalogPushCandidates().map { it.product.id }.toSet())
            assertEquals(SyncEventEntityIds(productIds = listOf(refA.remoteId)), events.recordedParams.single().entityIds)
            assertTrue(repository.hasCatalogCloudPendingWorkInclusive())
        }
    }

    @Test
    fun localTextRejectionCannotHideRecoveryRequiredFromActualPushCoordinator() = runTest {
        withQualifiedQ01CatalogOutbox("t11-local-text-recovery-precedence") { owner, shop, tracker, catalog ->
            val supplier = requireNotNull(repository.addSupplier("Recovery precedence supplier"))
            repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, "Edited supplier")
            repository.addProduct(Product(barcode = "t11-recovery-dependent", productName = "Dependent",
                supplierId = supplier.id))
            repository.addProduct(Product(barcode = "t11-recovery-independent", productName = "Independent"))
            db.supplierDao().rename(supplier.id, "X".repeat(CatalogTextPolicy.Limits.SUPPLIER_NAME + 1))
            val invalidSupplier = requireNotNull(repository.getSupplierById(supplier.id))
            val supplierBefore = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id))
            val dependent = requireNotNull(repository.findProductByBarcode("t11-recovery-dependent"))
            val independent = requireNotNull(repository.findProductByBarcode("t11-recovery-independent"))
            val dependentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(dependent.id))
            val independentBefore = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
            assertTrue(supplierBefore.localChangeRevision > supplierBefore.lastSyncedLocalRevision)
            assertNull(supplierBefore.lastRemoteAppliedAt)
            assertNull(independentBefore.lastRemoteAppliedAt)
            assertTrue(runCatching { CatalogTextCanonicalizer.supplierName(invalidSupplier.name) }
                .exceptionOrNull() is CatalogTextValidationException)
            assertNull(db.syncRecoveryJournalDao().get())
            val checkpoint = requireNotNull(shopSyncReader.checkpointFixture)
            shopSyncReader.checkpointFixture = checkpoint.copy(syncEvents = checkpoint.syncEvents.copy(
                requiresFullRecovery = true))
            val triggers = mutableListOf<String>()
            val events = FakeSyncEventRemote()
            tracker.updateNetworkAvailability(true)
            val auto = CatalogAutoSyncCoordinator(repository, catalog, RecordingPriceRemote016(configured = false),
                syncEventRemote = events,
                authFlow = MutableStateFlow<AuthState>(AuthState.SignedIn(owner, null)),
                selectedShopProvider = { shop }, syncStateTracker = tracker,
                scope = backgroundScope, debounceMs = Long.MAX_VALUE,
                onRecoveryRequired = { triggers += it })
            try {
                auto.runPushCycle("local_commit")
                // Qualify the whole causal path before the decisive callback assertion.
                assertEquals(listOf(independentBefore.remoteId), catalog.upsertedProducts.flatten().map { it.id })
                assertTrue(catalog.upsertedSuppliers.isEmpty())
                assertEquals(supplierBefore, db.supplierRemoteRefDao().getBySupplierId(supplier.id))
                assertEquals(dependentBefore, db.productRemoteRefDao().getByProductId(dependent.id))
                val independentAfter = requireNotNull(db.productRemoteRefDao().getByProductId(independent.id))
                assertNotNull(independentAfter.lastRemoteAppliedAt)
                assertEquals(independentBefore.localChangeRevision, independentAfter.lastSyncedLocalRevision)
                assertEquals(SyncEventEntityIds(productIds = listOf(independentBefore.remoteId)),
                    events.recordedParams.single().entityIds)
                val journal = requireNotNull(db.syncRecoveryJournalDao().get())
                assertEquals(SyncRecoveryJournalPhases.REQUIRED, journal.phase)
                assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, journal.reason)
                assertEquals(shop.shopId, journal.shopId)
                println("t11_recovery_precedence independentAck=true journal=${journal.phase} " +
                    "triggers=$triggers scope=${tracker.businessDataScopeState.value.status}")
                assertEquals("A local text rejection must not hide the admitted global recovery request",
                    listOf("catalog_push"), triggers)
                assertTrue(requireNotNull(tracker.lastOutcome.value).summary.manualFullSyncRequired)
                assertEquals(Task126BusinessDataScopeStatus.ERROR_RECOVERABLE, tracker.businessDataScopeState.value.status)
                assertEquals("sync_recovery_required", tracker.businessDataScopeState.value.errorCode)
                assertFalse(tracker.allowsBusinessDataScope(owner, shop))
                assertEquals(CatalogSyncStatus.FAILED, tracker.state.value.status)
                assertFalse(tracker.isSyncing.value)
                assertEquals(invalidSupplier, repository.getSupplierById(supplier.id))
            } finally { auto.shutdown() }
        }
    }

    @Test
    fun malformedCatalogEventHeadDoesNotBlockSeparatelyAcknowledgedCatalogEvent() = runTest {
        val owner = "00000000-0000-4000-8000-000000000749"
        val catalog = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016(configured = false)
        val events = FakeSyncEventRemote().apply { alwaysFailRecordForDomains += SyncEventDomains.CATALOG }
        val report = CatalogSyncProgressReporter { }
        repository.addProduct(Product(barcode = "task144-malformed-head", productName = "Acknowledged first"))
        repository.syncCatalogQuickWithEvents(catalog, prices, events, owner, progressReporter = report).getOrThrow()
        repository.addProduct(Product(barcode = "task144-independent-event", productName = "Acknowledged second"))
        repository.syncCatalogQuickWithEvents(catalog, prices, events, owner, progressReporter = report).getOrThrow()
        val pending = db.syncEventOutboxDao().listPending(owner, 10)
        assertEquals(2, pending.size)
        assertTrue("Only ordinary notification events are under test", pending.all { it.eventType == SyncEventTypes.CATALOG_CHANGED })
        val firstIds = Json.decodeFromString<SyncEventEntityIds>(pending[0].entityIdsJson)
        val secondIds = Json.decodeFromString<SyncEventEntityIds>(pending[1].entityIdsJson)
        assertTrue(firstIds.productIds.toSet().intersect(secondIds.productIds.toSet()).isEmpty())
        assertEquals("Both unrelated product writes were actually acknowledged before their notifications", 2,
            catalog.upsertedProducts.flatten().map { it.id }.distinct().size)
        assertFalse(db.productRemoteRefDao().hasPendingWork())
        val productsBefore = db.productDao().getAll()
        val refsBefore = productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) }
        val corrupted = pending.first().copy(entityIdsJson = "{not-valid-json")
        db.syncEventOutboxDao().update(corrupted) // Synthetic corruption of one event, never of a business-write receipt.
        events.alwaysFailRecordForDomains.clear()
        val retryNow = maxOf(System.currentTimeMillis(), pending.mapNotNull { it.lastAttemptAtMs }.maxOrNull() ?: 0L) + 60_000L
        repository.syncEventRetryNowMs = { retryNow } // Both ordinary notification retries are due before decode isolation is tested.
        val attemptsBefore = events.allRecordAttempts.size
        val result = repository.drainSyncEventsFromRemote(catalog, prices, events, owner, progressReporter = report)

        assertTrue("AND-Q02: malformed event IDs must be isolated without aborting an unrelated acknowledged event", result.isSuccess)
        assertEquals(attemptsBefore + 1, events.allRecordAttempts.size)
        assertEquals(pending[1].clientEventId, events.allRecordAttempts.last().clientEventId)
        assertNull(db.syncEventOutboxDao().getById(pending[1].id))
        val retained = requireNotNull(db.syncEventOutboxDao().getById(corrupted.id))
        assertEquals(corrupted.entityIdsJson, retained.entityIdsJson)
        assertEquals(corrupted.metadataJson, retained.metadataJson)
        assertEquals(corrupted.clientEventId, retained.clientEventId)
        assertEquals(productsBefore, db.productDao().getAll())
        assertEquals(refsBefore, productsBefore.map { requireNotNull(db.productRemoteRefDao().getByProductId(it.id)) })
    }

    @Test
    fun transientOutboxResumesAfterExhaustedWindowAndReopenWithOriginalEnvelope() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val databaseName = "task144-transient-outbox-window.db"
        val owner = "00000000-0000-4000-8000-000000000744"
        var retryNow = 1_000_000L
        db.close()
        context.deleteDatabase(databaseName)
        db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).allowMainThreadQueries().build()
        try {
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.syncEventRetryNowMs = { retryNow }
            val clockBefore = repository.syncEventRetryNowMs()
            retryNow += 1L
            assertEquals("Fixture must control the clock used by production retry completion", clockBefore + 1L,
                repository.syncEventRetryNowMs())
            val id = db.syncEventOutboxDao().insert(testSyncEventOutboxEntry(
                ownerUserId = owner, clientEventId = "task144-original-operation", createdAtMs = retryNow,
                attemptCount = 0))
            val original = requireNotNull(db.syncEventOutboxDao().getById(id))
            val transport = FakeSyncEventRemote().apply { alwaysFailRecordForDomains += SyncEventDomains.CATALOG }
            suspend fun drain() = repository.drainSyncEventsFromRemote(
                remote = FakeCatalogRemote016(), priceRemote = RecordingPriceRemote016(configured = false),
                syncEventRemote = transport, ownerUserId = owner,
                progressReporter = CatalogSyncProgressReporter { }).getOrThrow()

            repeat(5) { attempt ->
                if (attempt > 0) retryNow += 60_000L
                drain()
                assertEquals("Every counted attempt must cross the real queue and transport", attempt + 1,
                    transport.allRecordAttempts.size)
                assertEquals("Every real failure must persist the controlled completion time", retryNow,
                    db.syncEventOutboxDao().getById(id)?.lastAttemptAtMs)
            }
            val exhausted = requireNotNull(db.syncEventOutboxDao().getById(id))
            assertEquals(5, exhausted.attemptCount)
            assertEquals(retryNow, exhausted.lastAttemptAtMs)
            assertEquals(original.clientEventId, exhausted.clientEventId)
            assertEquals(original.entityIdsJson, exhausted.entityIdsJson)
            assertEquals(original.metadataJson, exhausted.metadataJson)
            val stableId = db.syncEventOutboxDao().insert(testSyncEventOutboxEntry(
                ownerUserId = owner, clientEventId = "task144-stable-operation", createdAtMs = retryNow,
                attemptCount = 5, lastErrorType = SyncErrorCategory.PayloadValidation.name))
            val stable = requireNotNull(db.syncEventOutboxDao().getById(stableId))
            val foreignId = db.syncEventOutboxDao().insert(original.copy(id = 0,
                clientEventId = "task144-other-scope", storeScope = "shop:00000000-0000-4000-8000-000000000745"))
            val foreign = requireNotNull(db.syncEventOutboxDao().getById(foreignId))
            val persisted = db.syncEventOutboxDao().listPending(owner, 10)
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).allowMainThreadQueries().build()
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.syncEventRetryNowMs = { retryNow }
            assertEquals("Restart preserves the exhausted queue and retry evidence", persisted,
                db.syncEventOutboxDao().listPending(owner, 10))
            transport.alwaysFailRecordForDomains.clear()

            retryNow += 299_999L
            drain()
            assertEquals("No new window before five minutes from the fifth completion", 5, transport.allRecordAttempts.size)
            assertEquals(exhausted, db.syncEventOutboxDao().getById(id))
            retryNow += 1L
            val resumed = drain() // Ordinary admission, without a manual retry/reset or a changed operation.

            assertEquals("AND-Q01: a healthy ordinary drain must resume the due transient window after restart",
                6, transport.allRecordAttempts.size)
            assertTrue("Every retry must use the exact original RPC envelope",
                transport.allRecordAttempts.all { it == transport.allRecordAttempts.first() })
            assertEquals(1, resumed.syncEventOutboxRetried)
            assertNull(db.syncEventOutboxDao().getById(id))
            assertEquals("Stable failures never renew because time passed", stable, db.syncEventOutboxDao().getById(stableId))
            assertEquals("Other scopes are never sent or dropped", foreign, db.syncEventOutboxDao().getById(foreignId))
            assertEquals(2, db.syncEventOutboxDao().countAll())
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    @Test
    fun `070 retry reaches retryable rows behind exhausted fifo head`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000702"
        val dao = db.syncEventOutboxDao()
        repeat(20) { index ->
            dao.insert(
                testSyncEventOutboxEntry(
                    ownerUserId = owner,
                    clientEventId = "max-head-$index",
                    createdAtMs = index.toLong(),
                    attemptCount = 5
                )
            )
        }
        dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retryable-after-head-1",
                createdAtMs = 100L,
                attemptCount = 0
            )
        )
        dao.insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retryable-after-head-2",
                createdAtMs = 101L,
                attemptCount = 2,
                domain = SyncEventDomains.PRICES,
                eventType = SyncEventTypes.PRICES_CHANGED,
                ids = SyncEventEntityIds(
                    priceIds = listOf("00000000-0000-4000-8000-000000000704")
                )
            )
        )
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(2, summary.syncEventOutboxRetried)
        assertEquals(20, summary.syncEventOutboxPending)
        assertEquals(
            listOf("retryable-after-head-1", "retryable-after-head-2"),
            syncEvents.recordedParams.map { it.clientEventId }
        )
        assertTrue(db.syncEventOutboxDao().listPending(owner, 25).all { it.attemptCount >= 5 })
    }

    @Test
    fun `070 retry failure increments attempt count and records error type`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000703"
        db.syncEventOutboxDao().insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "retry-fails",
                createdAtMs = 1L,
                attemptCount = 0
            )
        )
        val syncEvents = FakeSyncEventRemote().apply {
            failRecordForDomains += SyncEventDomains.CATALOG
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
        assertEquals(0, summary.syncEventOutboxRetried)
        assertEquals(1, summary.syncEventOutboxPending)
        assertEquals(1, pending.attemptCount)
        val retryMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(pending.lastErrorType)))
        assertEquals(SyncErrorCategory.NetworkOfflineOrTimeout, retryMetadata.category)
        assertEquals("waiting", retryMetadata.phase)
        assertEquals(1, retryMetadata.windowAttempts)
        assertEquals(pending.lastAttemptAtMs, retryMetadata.lastCompletedAtMs)
        assertTrue(retryMetadata.nextEligibleAtMs > requireNotNull(retryMetadata.lastCompletedAtMs))
        assertTrue(syncEvents.recordedParams.isEmpty())
    }

    @Test
    fun `139 retry rejects legacy compact outbox without sending malformed event`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000739"
        db.syncEventOutboxDao().insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "legacy-compact-no-ids",
                createdAtMs = 1L,
                attemptCount = 0,
                ids = SyncEventEntityIds(),
                changedCount = 260
            )
        )
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        val pending = db.syncEventOutboxDao().listPending(owner, 10).single()
        assertEquals(0, summary.syncEventOutboxRetried)
        assertEquals(1, summary.syncEventOutboxPending)
        assertEquals(1, pending.attemptCount)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, pending.lastErrorType)
        assertTrue(syncEvents.recordedParams.isEmpty())
    }

    @Test
    fun `070 no op sync event does not insert outbox rows`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000704"
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(0, summary.pushedProducts)
        assertEquals(0, summary.syncEventOutboxPending)
        assertTrue(syncEvents.recordedParams.isEmpty())
        assertTrue(db.syncEventOutboxDao().listPending(owner, 10).isEmpty())
    }

    @Test
    fun shopScopedFreshEventsUseOnlyShopScopeOnActualV6Wire() = runTest {
        val owner = "00000000-0000-4000-8000-000000000801"
        val shop = "00000000-0000-4000-8000-000000000802"
        repository.addProduct(Product(barcode = "v6-fresh", productName = "V6 Fresh", purchasePrice = 4.0, retailPrice = 6.0))
        val calls = mutableListOf<JsonObject>()
        val events = SupabaseSyncEventRemoteDataSource { function, payload ->
            assertEquals("record_sync_event_v6", function)
            calls += payload
            deployedV6ShopEventContract(owner, payload)
        }
        val remote = FakeCatalogRemote016()
        val prices = RecordingPriceRemote016()

        val summary = repository.syncCatalogQuickWithEvents(remote, prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        assertEquals(setOf(SyncEventDomains.CATALOG, SyncEventDomains.PRICES), calls.map { it.getValue("p_domain").jsonPrimitive.content }.toSet())
        assertTrue(calls.all { it.getValue("p_shop_id").jsonPrimitive.content == shop })
        assertTrue(calls.all { Json.decodeFromJsonElement<SyncEventRecordRpcParams>(it).let { p -> SyncEventContract.hasCompletePrimaryIds(p.domain, p.changedCount, requireNotNull(p.entityIds)) } })
        assertEquals("validated shop events must publish without a legacy store scope", 0, summary.syncEventOutboxPending)
        assertTrue(calls.all { it["p_store_id"] == null || it["p_store_id"] == JsonNull })
    }

    @Test
    fun shopScopedPersistedRetryUsesOnlyShopScopeOnActualV6Wire() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "v6-shop-event-retry.db"
        val owner = "00000000-0000-4000-8000-000000000803"
        val shop = "00000000-0000-4000-8000-000000000804"
        db.close()
        context.deleteDatabase(name)
        db = Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.addProduct(Product(barcode = "v6-retry", productName = "V6 Retry", purchasePrice = 4.0, retailPrice = 6.0))
            val initialCalls = mutableListOf<JsonObject>()
            val unavailable = SupabaseSyncEventRemoteDataSource { function, payload ->
                assertEquals("record_sync_event_v6", function)
                initialCalls += payload
                Result.failure(IOException("offline"))
            }
            repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(), RecordingPriceRemote016(), unavailable, owner,
                progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            val queued = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(2, queued.size)
            assertTrue(queued.all { it.storeScope == "shop:$shop" && it.attemptCount == 1 })
            val retryMetadata = queued.map {
                requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(it.lastErrorType)))
            }
            assertTrue(retryMetadata.all {
                it.category == SyncErrorCategory.NetworkOfflineOrTimeout && it.phase == "waiting" && it.windowAttempts == 1
            })
            val retryDue = retryMetadata.maxOf { it.nextEligibleAtMs }
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build()
            assertEquals(queued, db.syncEventOutboxDao().listPending(owner, 10))
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            repository.syncEventRetryNowMs = { retryDue }
            val retryCalls = mutableListOf<JsonObject>()
            val events = SupabaseSyncEventRemoteDataSource { function, payload ->
                assertEquals("record_sync_event_v6", function)
                retryCalls += payload
                deployedV6ShopEventContract(owner, payload)
            }

            val summary = repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(configured = false), events, owner,
                progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()

            assertEquals(initialCalls, retryCalls)
            assertEquals(queued.map { it.clientEventId }, retryCalls.map { it.getValue("p_client_event_id").jsonPrimitive.content })
            assertEquals("persisted shop retries must publish under their original operation IDs", 2, summary.syncEventOutboxRetried)
            assertEquals(0, summary.syncEventOutboxPending)
            assertTrue(retryCalls.all { it["p_store_id"] == null || it["p_store_id"] == JsonNull })
        } finally {
            db.close()
            context.deleteDatabase(name)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    @Test
    fun actualV6WireUsesOnlyKeysPermittedByEachDomain() = runTest {
        val calls = mutableListOf<JsonObject>()
        val events = SupabaseSyncEventRemoteDataSource { _, payload ->
            calls += payload
            Result.success(v6AcceptedWireRow("00000000-0000-4000-8000-000000000850", payload))
        }
        val id = "00000000-0000-4000-8000-000000000851"
        val cases = listOf(
            Triple(SyncEventDomains.CATALOG, SyncEventTypes.CATALOG_CHANGED, SyncEventEntityIds(productIds = listOf(id))),
            Triple(SyncEventDomains.PRICES, SyncEventTypes.PRICES_CHANGED, SyncEventEntityIds(priceIds = listOf(id), productIds = listOf(id))),
            Triple(SyncEventDomains.HISTORY, SyncEventTypes.HISTORY_CHANGED, SyncEventEntityIds(sessionIds = listOf(id)))
        )
        for ((domain, type, ids) in cases) {
            events.recordSyncEvent(SyncEventRecordRpcParams(domain, type, 1, ids,
                source = "android", sourceDeviceId = id, batchId = id, clientEventId = "$domain-fixture")).getOrThrow()
        }
        val allowed = listOf(setOf("supplier_ids", "category_ids", "product_ids"),
            setOf("price_ids", "product_ids"), setOf("session_ids"))
        calls.forEachIndexed { index, wire ->
            assertTrue("V6 rejects even empty keys outside the actual domain", wire.getValue("p_entity_ids").jsonObject.keys.all { it in allowed[index] })
        }
    }

    @Test
    fun actualGuardedV6PriceEventsCarryTheirExactAcknowledgedProductParents() = runTest {
        val owner = "00000000-0000-4000-8000-000000000852"
        val shop = "00000000-0000-4000-8000-000000000853"
        repeat(2) { repository.addProduct(Product(barcode = "v6-parent-$it", productName = "Parent $it", purchasePrice = 4.0, retailPrice = 6.0)) }
        val calls = mutableListOf<JsonObject>()
        val events = guardedV6Events(shop) { _, payload -> calls += payload; Result.success(v6AcceptedWireRow(owner, payload)) }
        val prices = RecordingPriceRemote016()
        val summary = repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(), prices, events, owner,
            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
        assertEquals(4, summary.pushedProductPrices)
        val sent = Json.decodeFromJsonElement<SyncEventRecordRpcParams>(calls.single { it.getValue("p_domain").jsonPrimitive.content == SyncEventDomains.PRICES })
        val acknowledged = prices.upsertBatches.flatten().associateBy { it.id }
        val entityIds = requireNotNull(sent.entityIds)
        assertEquals(acknowledged.keys, entityIds.priceIds.toSet())
        assertEquals("secondary parents must match the actual typed price ACKs", acknowledged.values.map { it.productId }.toSet(), entityIds.productIds.toSet())
        assertEquals("parents do not increase changed_count", entityIds.priceIds.size, sent.changedCount)
        assertEquals(0, db.syncEventOutboxDao().countAll())
    }

    @Test
    fun actualGuardedV6Chunks251PricesWithOnlyTheirExactParentsAndPrimaryCounts() = runTest {
        val owner = "00000000-0000-4000-8000-000000000856"
        val shop = "00000000-0000-4000-8000-000000000857"
        repeat(126) { repository.addProduct(Product(barcode="v6-chunk-$it", productName="Chunk $it", purchasePrice=4.0,
            retailPrice=if (it < 125) 6.0 else null)) }
        val calls = mutableListOf<JsonObject>()
        val events = guardedV6Events(shop) { _, payload -> calls += payload; deployedV6ShopEventContract(owner,payload) }
        val prices = RecordingPriceRemote016()
        val summary = repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(),prices,events,owner,
            CatalogSyncProgressReporter { },selectedShop=selectedShop(shop)).getOrThrow()
        val acknowledged = prices.upsertBatches.flatten().associateBy { it.id }
        assertEquals(251,summary.pushedProductPrices)
        val wires = calls.map { Json.decodeFromJsonElement<SyncEventRecordRpcParams>(it) }.filter { it.domain==SyncEventDomains.PRICES }
        assertEquals(listOf(250,1),wires.map { it.changedCount })
        assertEquals(acknowledged.keys,wires.flatMap { requireNotNull(it.entityIds).priceIds }.toSet())
        for (wire in wires) {
            val ids = requireNotNull(wire.entityIds)
            assertEquals(ids.priceIds.size,wire.changedCount)
            assertEquals(ids.priceIds.map { acknowledged.getValue(it).productId }.toSet(),ids.productIds.toSet())
        }
        assertEquals(0,db.syncEventOutboxDao().countAll())
    }

    @Test
    fun actualGuardedV6PriceChunksStayWithinTheDeployedJsonbByteLimit() = runTest {
        val owner = "00000000-0000-4000-8000-000000000858"
        val shop = "00000000-0000-4000-8000-000000000859"
        repeat(205) { repository.addProduct(Product(barcode="v6-byte-$it",productName="Byte $it",purchasePrice=4.0)) }
        val calls = mutableListOf<JsonObject>()
        val events = guardedV6Events(shop) { _,payload -> calls+=payload;deployedV6ShopEventContract(owner,payload) }
        val prices = RecordingPriceRemote016()
        val summary = repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(),prices,events,owner,
            CatalogSyncProgressReporter { },selectedShop=selectedShop(shop)).getOrThrow()
        val acknowledged = prices.upsertBatches.flatten().associateBy { it.id }
        assertEquals(205,summary.pushedProductPrices)
        val unsplit = kotlinx.serialization.json.buildJsonObject {
            put("price_ids", JsonArray(acknowledged.keys.map(::JsonPrimitive)))
            put("product_ids", JsonArray(acknowledged.values.map { JsonPrimitive(it.productId) }))
        }
        assertTrue("compact JSON alone fits this distinguishing boundary", unsplit.toString().toByteArray(Charsets.UTF_8).size <= 16_384)
        assertTrue("PostgreSQL JSONB text exceeds the deployed boundary", deployedV6EntityJsonbTextSize(unsplit) > 16_384)
        val wires = calls.filter { it.getValue("p_domain").jsonPrimitive.content==SyncEventDomains.PRICES }
        assertEquals(2,wires.size)
        assertEquals(205,wires.sumOf { Json.decodeFromJsonElement<SyncEventRecordRpcParams>(it).changedCount })
        for (wire in wires) {
            assertTrue(deployedV6EntityEnvelopeIsComplete(wire))
            val ids = requireNotNull(Json.decodeFromJsonElement<SyncEventRecordRpcParams>(wire).entityIds)
            assertEquals(ids.priceIds.map { acknowledged.getValue(it).productId }.toSet(),ids.productIds.toSet())
        }
        assertEquals(acknowledged.keys,wires.flatMap { requireNotNull(Json.decodeFromJsonElement<SyncEventRecordRpcParams>(it).entityIds).priceIds }.toSet())
        assertEquals(0,db.syncEventOutboxDao().countAll())
    }

    @Test
    fun actualRepositoryLegacyPriceFallbackRetainsItsOriginalEnvelope() = runTest {
        assertLegacyV6PriceFallback(parentMissing=false)
    }

    @Test
    fun actualRepositoryLegacyPriceFallbackDoesNotRequireAParentBridge() = runTest {
        assertLegacyV6PriceFallback(parentMissing=true)
    }

    private suspend fun assertLegacyV6PriceFallback(parentMissing: Boolean) {
        val owner = "00000000-0000-4000-8000-000000000860"
        repository.addProduct(Product(barcode="legacy-price",productName="Legacy price",purchasePrice=4.0,retailPrice=6.0))
        val calls = mutableListOf<Pair<String,JsonObject>>()
        val events = SupabaseSyncEventRemoteDataSource { name,payload ->
            calls+=name to payload
            if (name=="record_sync_event_v6") {
                if (parentMissing && payload.getValue("p_domain").jsonPrimitive.content==SyncEventDomains.CATALOG)
                    db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs")
                Result.failure(SyncEventRpcCodedException("PGRST202"))
            } else Result.success(v6AcceptedWireRow(owner,payload))
        }
        val prices=RecordingPriceRemote016()
        val result=repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(),prices,events,owner,
            CatalogSyncProgressReporter { },selectedShop=null)
        // The writer completes before the intentionally forbidden unscoped direct read boundary.
        assertEquals("sync_event_direct_read_forbidden",(result.exceptionOrNull() as? ShopSyncContractException)?.code)
        val actual = calls.filter { it.first=="record_sync_event" && it.second.getValue("p_domain").jsonPrimitive.content==SyncEventDomains.PRICES }
        assertEquals("a truly unscoped legacy price event must reach the unchanged fallback",1,actual.size)
        val wire = actual.single().second
        val params=Json.decodeFromJsonElement<SyncEventRecordRpcParams>(wire)
        val ids=SyncEventEntityIds(priceIds=prices.upsertBatches.flatten().map { it.id }.distinct())
        assertEquals(2,ids.priceIds.size)
        assertEquals(ids,params.entityIds)
        val fingerprint=listOf("","","",ids.priceIds.sorted().joinToString(","),"").joinToString("|").hashCode().toUInt().toString(16)
        assertEquals("android-${params.batchId}-prices-prices_changed-0-$fingerprint",params.clientEventId)
        val metadata=kotlinx.serialization.json.buildJsonObject {
            put("task",JsonPrimitive("045"));put("source",JsonPrimitive("android_repository"))
            put("chunk_index",JsonPrimitive(0));put("chunk_count",JsonPrimitive(1));put("entity_ids_compacted",JsonPrimitive(false))
        }
        val expected=params.copy(entityIds=ids,metadata=metadata,shopId=null,storeId=null,changedCount=2)
        val original=Json.encodeToJsonElement(SyncEventRecordRpcParams.serializer(),expected).jsonObject
        assertEquals(JsonObject(original.filterKeys { it!="p_shop_id" }),wire)
        assertEquals(0,db.syncEventOutboxDao().countAll())
    }

    @Test
    fun actualGuardedV6SeparatesLiveChangesFromAcknowledgedCatalogTombstones() = runTest {
        val owner = "00000000-0000-4000-8000-000000000854"
        val shop = "00000000-0000-4000-8000-000000000855"
        val supplier = requireNotNull(repository.addSupplier("V6 old supplier"))
        val catalog = FakeCatalogRemote016()
        repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), FakeSyncEventRemote(), owner,
            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
        val deletedId = requireNotNull(db.supplierRemoteRefDao().getBySupplierId(supplier.id)).remoteId
        repository.deleteCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, CatalogDeleteStrategy.DeleteIfUnused)
        repository.addProduct(Product(barcode = "v6-mixed", productName = "Live product"))
        val calls = mutableListOf<JsonObject>()
        val events = guardedV6Events(shop) { _, payload -> calls += payload; Result.success(v6AcceptedWireRow(owner, payload)) }
        repository.syncCatalogQuickWithEvents(catalog, RecordingPriceRemote016(false), events, owner,
            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
        assertEquals(listOf(deletedId), catalog.supplierTombstones.map { it.id })
        val sent = calls.map { Json.decodeFromJsonElement<SyncEventRecordRpcParams>(it) }.filter { it.domain == SyncEventDomains.CATALOG }
        assertEquals("changed and tombstone are distinct deployed operations", setOf(SyncEventTypes.CATALOG_CHANGED, SyncEventTypes.CATALOG_TOMBSTONE), sent.map { it.eventType }.toSet())
        assertEquals(listOf(deletedId), requireNotNull(sent.single { it.eventType == SyncEventTypes.CATALOG_TOMBSTONE }.entityIds).supplierIds)
        assertTrue(requireNotNull(sent.single { it.eventType == SyncEventTypes.CATALOG_CHANGED }.entityIds).supplierIds.isEmpty())
        assertEquals(0, db.syncEventOutboxDao().countAll())
    }

    @Test
    fun actualDeviceGuardedV6FreshEventsMeetDeployedMetadataContract() = runTest {
        val owner = "00000000-0000-4000-8000-000000000901"
        val shop = "00000000-0000-4000-8000-000000000902"
        repository.addProduct(Product(barcode = "v6-guarded", productName = "V6 Guarded", purchasePrice = 4.0, retailPrice = 6.0))
        val calls = mutableListOf<JsonObject>()
        val events = guardedV6Events(shop) { function, payload ->
            assertEquals("record_sync_event_v6", function)
            calls += payload
            deployedV6ShopEventContract(owner, payload)
        }
        val summary = repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(), RecordingPriceRemote016(), events, owner,
            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
        assertEquals(1, summary.pushedProducts)
        assertEquals(2, calls.size)
        assertTrue(calls.all { it["p_store_id"] == null || it["p_store_id"] == JsonNull })
        assertEquals("actual guarded V6 must accept recognized Android producer metadata", 0, summary.syncEventOutboxPending)
        assertTrue(calls.all { deployedV6MetadataIsRedacted(it.getValue("p_metadata").jsonObject) })
    }

    @Test
    fun actualDeviceGuardedV6RepairsOldPersistedEventsUnderTheSameOperationIDs() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            val calls = mutableListOf<JsonObject>()
            val events = guardedV6Events(shop, tracker) { _, payload ->
                calls += payload
                deployedV6ShopEventContract(owner, payload)
            }
            val summary = tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            assertEquals("the production wrapper must expose the corrected V6 route", 2, summary.syncEventOutboxRetried)
            assertEquals(queued.map { it.clientEventId }, calls.map { it.getValue("p_client_event_id").jsonPrimitive.content })
            assertEquals(0, db.syncEventOutboxDao().countAll())
            assertTrue(calls.all { deployedV6MetadataIsRedacted(it.getValue("p_metadata").jsonObject) })
        }
    }

    @Test
    fun shopScopedExhaustedProducerEventsGetOneCorrectionAttemptAfterReopen() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            val calls = mutableListOf<JsonObject>()
            val events = SupabaseSyncEventRemoteDataSource { _, payload ->
                calls += payload
                val row = queued.single { it.clientEventId == payload.getValue("p_client_event_id").jsonPrimitive.content }
                assertEquals(row.copy(attemptCount = 6), db.syncEventOutboxDao().getById(row.id))
                deployedV6ShopEventContract(owner, payload)
            }
            val summary = tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            assertEquals("two exhausted producer rows need one corrected publication", 2, summary.syncEventOutboxRetried)
            assertEquals(queued.map { it.clientEventId }, calls.map { it.getValue("p_client_event_id").jsonPrimitive.content })
            assertTrue(calls.all { it["p_store_id"] == null || it["p_store_id"] == JsonNull })
            assertEquals(0, db.syncEventOutboxDao().countAll())
        }
    }

    @Test
    fun exhaustedShopCorrectionFailureOrCancellationNeverReopensRetryBudget() = runTest {
        for (cancel in listOf(false, true)) withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            var calls = 0
            val events = SupabaseSyncEventRemoteDataSource { _, _ ->
                calls++
                Result.failure(if (cancel) CancellationException("cancelled") else v6BadRequest())
            }
            val result = runCatching { tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            } }
            assertEquals(if (cancel) 1 else 2, calls)
            assertEquals(cancel, result.exceptionOrNull() is CancellationException)
            val after = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(queued.map { it.clientEventId }, after.map { it.clientEventId })
            assertEquals(if (cancel) listOf(6, 5) else listOf(6, 6), after.map { it.attemptCount })
            val acknowledged = mutableListOf<JsonObject>()
            val success = SupabaseSyncEventRemoteDataSource { _, payload -> acknowledged += payload; deployedV6ShopEventContract(owner, payload) }
            tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), success, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            assertEquals(if (cancel) 1 else 0, acknowledged.size)
            assertTrue(db.syncEventOutboxDao().listPending(owner, 10).all { it.attemptCount == 6 })
        }
    }

    @Test
    fun futurePostfixPayloadValidationAtMaxNeverGetsLegacyCorrectionAttempt() = runTest {
        withExhaustedV6ShopEvents(legacyFormat = false) { owner, shop, tracker, queued ->
            var calls = 0
            val events = SupabaseSyncEventRemoteDataSource { _, payload -> calls++; deployedV6ShopEventContract(owner, payload) }
            tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            assertEquals("post-fix validation failures must keep the ordinary maximum", 0, calls)
            assertEquals(queued, db.syncEventOutboxDao().listPending(owner, 10))
        }
    }

    @Test
    fun exhaustedShopCorrectionRejectsForeignMalformedAndOtherProducerRows() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            queued.forEach { db.syncEventOutboxDao().update(it.copy(attemptCount = 6)) }
            val base = queued.first()
            val invalid = listOf<(SyncEventOutboxEntry) -> SyncEventOutboxEntry>(
                { it.copy(ownerUserId = "00000000-0000-4000-8000-000000000811") },
                { it.copy(storeScope = "shop:00000000-0000-4000-8000-000000000812") },
                { it.copy(sourceDeviceId = "00000000-0000-4000-8000-000000000813") },
                { it.copy(sourceDeviceId = null) },
                { it.copy(source = "other") },
                { it.copy(lastErrorType = SyncErrorCategory.NetworkOfflineOrTimeout.name) },
                { it.copy(attemptCount = 6) },
                { it.copy(entityIdsJson = "invalid") },
                { it.copy(metadataJson = "{}") },
                { it.copy(changedCount = 251) },
                { it.copy(eventType = "LOCAL_BUSINESS_WRITE_V1") }
            )
            invalid.forEachIndexed { index, change ->
                val batch = "00000000-0000-4000-8000-${(820 + index).toString().padStart(12, '0')}"
                db.syncEventOutboxDao().insert(change(base.copy(id = 0, batchId = batch,
                    clientEventId = base.clientEventId.replace(requireNotNull(base.batchId), batch))))
            }
            val before = db.syncEventOutboxDao().listPending(owner, 30)
            var calls = 0
            val events = SupabaseSyncEventRemoteDataSource { _, _ -> calls++; error("ineligible row sent") }
            val result = tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop))
            }
            assertEquals("ordinary_outbox_scope_mismatch", (result.exceptionOrNull() as? ShopSyncContractException)?.code)
            assertEquals(0, calls)
            assertEquals(before, db.syncEventOutboxDao().listPending(owner, 30))
        }
    }

    @Test
    fun exhaustedShopCorrectionRequiresTheCorrectedV6Writer() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            val events = FakeSyncEventRemote()
            tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            assertTrue(events.recordedParams.isEmpty())
            assertEquals(queued, db.syncEventOutboxDao().listPending(owner, 10))
        }
    }

    @Test
    fun concurrentExhaustedShopCorrectionClaimsEachOperationOnlyOnce() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = mutableListOf<String>()
            val events = SupabaseSyncEventRemoteDataSource { _, payload ->
                calls += payload.getValue("p_client_event_id").jsonPrimitive.content
                if (calls.size == 1) { entered.complete(Unit); release.await() }
                deployedV6ShopEventContract(owner, payload)
            }
            val first = async { tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            } }
            try {
                entered.await()
                val second = tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                    DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader, businessDataScopeRuntimeGuard = tracker)
                        .drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                            progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
                }
                release.complete(Unit)
                assertEquals(2, first.await().syncEventOutboxRetried + second.syncEventOutboxRetried)
                assertEquals(queued.map { it.clientEventId }.toSet(), calls.toSet())
                assertEquals(2, calls.size)
                assertEquals(0, db.syncEventOutboxDao().countAll())
            } finally { release.complete(Unit); first.cancel() }
        }
    }

    @Test
    fun exhaustedShopCorrectionRejectsUnavailableOrChangedAuthorization() = runTest {
        withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
            var calls = 0
            val events = SupabaseSyncEventRemoteDataSource { _, payload ->
                calls++
                tracker.updateBusinessDataScopeState(Task126BusinessDataScopeState.checking())
                deployedV6ShopEventContract(owner, payload)
            }
            val foreign = runCatching { tracker.withBusinessDataScopeFlight("00000000-0000-4000-8000-000000000899", selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            } }
            assertTrue(foreign.exceptionOrNull() is Task126BusinessDataScopeChangedException)
            assertEquals(0, calls)
            assertEquals(queued, db.syncEventOutboxDao().listPending(owner, 10))
            val stale = runCatching { tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(), RecordingPriceRemote016(false), events, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            } }
            assertTrue(stale.exceptionOrNull() is Task126BusinessDataScopeChangedException)
            assertEquals(1, calls)
            assertEquals(queued.mapIndexed { i, row -> if (i == 0) row.copy(attemptCount = 6) else row }, db.syncEventOutboxDao().listPending(owner, 10))
            val unavailable = runCatching { tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) { error("unavailable flight admitted") } }
            assertTrue(unavailable.exceptionOrNull() is Task126BusinessDataScopeChangedException)
        }
    }

    @Test
    fun exhaustedV6CorrectionRequiresCurrentCanonicalGenerationAndExactAcknowledgedBody() = runTest {
        for (mode in listOf("baseline", "generation", "journal", "ack", "ack_scope", "price_body", "parent_bridge", "parent_body", "preclaim_generation")) {
            withExhaustedV6ShopEvents { owner, shop, tracker, queued ->
                val baseline = requireNotNull(db.syncRecoveryBaselineDao().get())
                val priceEntry = queued.single { it.domain==SyncEventDomains.PRICES }
                val ids = Json.decodeFromString<SyncEventEntityIds>(priceEntry.entityIdsJson)
                val bridge = requireNotNull(db.productPriceRemoteRefDao().getByRemoteId(ids.priceIds.first()))
                val parent = db.openHelper.readableDatabase.query("SELECT productId FROM product_prices WHERE id=?",
                    arrayOf<Any>(bridge.productPriceId)).use { assertTrue(it.moveToFirst()); it.getLong(0) }
                when (mode) {
                    "baseline" -> db.syncRecoveryBaselineDao().deleteAll()
                    "generation" -> db.syncRecoveryBaselineDao().upsert(baseline.copy(generationId="foreign-generation"))
                    "journal" -> db.syncRecoveryJournalDao().upsert(SyncRecoveryJournal(ownerHash=baseline.ownerHash,
                        storeScope=baseline.storeScope,shopId=shop,deviceId=baseline.deviceId,
                        authorizationMode=SyncRecoveryAuthorizationModes.SAME_SCOPE,
                        phase=SyncRecoveryJournalPhases.REQUIRED,reason="fixture",blockingEventId=null,attemptCount=0,
                        createdAtMs=1,updatedAtMs=1,nextRetryAtMs=1))
                    "ack" -> db.syncRecoveryManifestDao().deleteByRemoteIds(baseline.generationId,
                        LOCAL_ACK_BODY_PREFIX+ShopSyncRowDomain.PRICES.wireValue,ids.priceIds)
                    "ack_scope" -> {
                        val proof = requireNotNull(db.syncRecoveryManifestDao().get(baseline.generationId,
                            LOCAL_ACK_BODY_PREFIX+ShopSyncRowDomain.PRICES.wireValue,ids.priceIds.first()))
                        val identity = Json.decodeFromString<LocalAcknowledgedBodyIdentity>(proof.versionLine)
                        db.syncRecoveryManifestDao().upsertAll(listOf(proof.copy(versionLine=Json.encodeToString(identity.copy(device="foreign-device")))))
                    }
                    "price_body" -> db.openHelper.writableDatabase.execSQL("UPDATE product_prices SET price=price+1 WHERE id=?",arrayOf(bridge.productPriceId))
                    "parent_bridge" -> db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs WHERE productId=?",arrayOf(parent))
                    "parent_body" -> db.openHelper.writableDatabase.execSQL("UPDATE products SET productName='changed-after-ACK' WHERE id=?",arrayOf(parent))
                }
                if (mode=="preclaim_generation") {
                    val guard = object : Task126BusinessDataScopeRuntimeGuard by tracker {
                        var armed=false
                        var checks=0
                        override fun captureBusinessDataScopeSignal(ownerUserId: String,shopId: String?): Task126BusinessDataScopeSignalToken {
                            armed=true
                            return tracker.captureBusinessDataScopeSignal(ownerUserId,shopId)
                        }
                        override suspend fun requireCurrentBusinessDataScope() {
                            tracker.requireCurrentBusinessDataScope()
                            if (armed && ++checks==2) db.syncRecoveryBaselineDao().upsert(baseline.copy(generationId="changed-before-claim"))
                        }
                    }
                    repository = DefaultInventoryRepository(db=db,shopSyncReadRemoteDataSource=shopSyncReader,businessDataScopeRuntimeGuard=guard)
                }
                val calls = mutableListOf<JsonObject>()
                val events = guardedV6Events(shop,tracker) { _,payload -> calls+=payload; deployedV6ShopEventContract(owner,payload) }
                tracker.withBusinessDataScopeFlight(owner,selectedShop(shop)) {
                    repository.drainSyncEventsFromRemote(FakeCatalogRemote016(),RecordingPriceRemote016(false),events,owner,
                        CatalogSyncProgressReporter { },selectedShop=selectedShop(shop))
                }
                assertTrue("$mode cannot claim/send a sixth price event",calls.none { it.getValue("p_domain").jsonPrimitive.content==SyncEventDomains.PRICES })
                assertEquals("$mode retains the complete old durable intent",priceEntry,db.syncEventOutboxDao().getById(priceEntry.id))
                if (mode in listOf("baseline","generation","journal","parent_bridge","parent_body","preclaim_generation")) {
                    assertTrue("$mode cannot claim catalog either",calls.isEmpty())
                    assertEquals(queued,db.syncEventOutboxDao().listPending(owner,10))
                }
            }
        }
    }

    @Test
    fun exhaustedV6CorrectionNeverRelabelsMixedActiveAndDeletedCatalogOperation() = runTest {
        withExhaustedV6ShopEvents(products=2) { owner,shop,tracker,queued ->
            val catalog = queued.single { it.domain==SyncEventDomains.CATALOG }
            val ids = Json.decodeFromString<SyncEventEntityIds>(catalog.entityIdsJson)
            assertEquals(2,ids.productIds.size)
            val ref = requireNotNull(db.productRemoteRefDao().getByRemoteId(ids.productIds.first()))
            repository.deleteProduct(requireNotNull(db.productDao().getById(ref.productId)))
            assertEquals(1,db.productDao().count())
            var calls=0
            val events=guardedV6Events(shop,tracker) { _,_ -> calls++;error("mixed old operation must not be sent") }
            tracker.withBusinessDataScopeFlight(owner,selectedShop(shop)) {
                repository.drainSyncEventsFromRemote(FakeCatalogRemote016(),RecordingPriceRemote016(false),events,owner,
                    CatalogSyncProgressReporter { },selectedShop=selectedShop(shop))
            }
            assertEquals(0,calls)
            assertEquals(queued,db.syncEventOutboxDao().listPending(owner,10))
        }
    }

    @Test
    fun exhaustedV6CorrectionRejectsEachInvalidProducerBeforeAnyClaimOrHttp() = runTest {
        for (mode in listOf("producer","device","device_absent","batch","metadata_extra","metadata_compacted",
            "chunk_count","chunk_index","prices_tombstone","parents","entity_ids")) {
            withExhaustedV6ShopEvents { owner,shop,tracker,queued ->
                val target=queued.single { it.domain==if (mode in listOf("prices_tombstone","parents")) SyncEventDomains.PRICES else SyncEventDomains.CATALOG }
                queued.filter { it.id!=target.id }.forEach { db.syncEventOutboxDao().update(it.copy(attemptCount=6)) }
                val metadata=Json.decodeFromString<JsonObject>(target.metadataJson)
                fun metadata(key: String,value: JsonPrimitive)=target.copy(metadataJson=Json.encodeToString(JsonObject(metadata+(key to value))))
                fun reidentified(ids: SyncEventEntityIds,index: Int=0,type: String=target.eventType): SyncEventOutboxEntry {
                    val fingerprint=listOf(ids.supplierIds,ids.categoryIds,ids.productIds,ids.priceIds,ids.sessionIds)
                        .joinToString("|") { it.sorted().joinToString(",") }.hashCode().toUInt().toString(16)
                    return target.copy(entityIdsJson=Json.encodeToString(ids),eventType=type,
                        clientEventId="android-${target.batchId}-${target.domain}-$type-$index-$fingerprint")
                }
                val invalid=when(mode) {
                    "producer" -> target.copy(source="other")
                    "device" -> target.copy(sourceDeviceId="00000000-0000-4000-8000-000000000888")
                    "device_absent" -> target.copy(sourceDeviceId=null)
                    "batch" -> target.copy(batchId=null)
                    "metadata_extra" -> metadata("unexpected",JsonPrimitive(true))
                    "metadata_compacted" -> metadata("entity_ids_compacted",JsonPrimitive(true))
                    "chunk_count" -> metadata("chunk_count",JsonPrimitive(100001))
                    "chunk_index" -> reidentified(Json.decodeFromString(target.entityIdsJson),100001).copy(metadataJson=Json.encodeToString(
                        JsonObject(metadata+("chunk_index" to JsonPrimitive(100001))+("chunk_count" to JsonPrimitive(100002)))))
                    "prices_tombstone" -> reidentified(Json.decodeFromString(target.entityIdsJson),type=SyncEventTypes.PRICES_TOMBSTONE)
                    "parents" -> reidentified(Json.decodeFromString<SyncEventEntityIds>(target.entityIdsJson)
                        .copy(productIds=listOf("00000000-0000-4000-8000-000000000889")))
                    else -> target.copy(entityIdsJson="invalid")
                }
                db.syncEventOutboxDao().update(invalid)
                val before=db.syncEventOutboxDao().listPending(owner,10)
                var calls=0
                val events=guardedV6Events(shop,tracker) { _,_ -> calls++;error("$mode cannot be sent") }
                tracker.withBusinessDataScopeFlight(owner,selectedShop(shop)) {
                    repository.drainSyncEventsFromRemote(FakeCatalogRemote016(),RecordingPriceRemote016(false),events,owner,
                        CatalogSyncProgressReporter { },selectedShop=selectedShop(shop))
                }
                assertEquals("$mode cannot reach HTTP",0,calls)
                assertEquals("$mode retains original attempt5 and every durable field",before,db.syncEventOutboxDao().listPending(owner,10))
            }
        }
    }

    private suspend fun withExhaustedV6ShopEvents(
        legacyFormat: Boolean = true,
        products: Int = 1,
        block: suspend (String, String, CatalogSyncStateTracker, List<SyncEventOutboxEntry>) -> Unit
    ) {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "v6-exhausted-events.db"
        val owner = "00000000-0000-4000-8000-000000000805"
        val shop = "00000000-0000-4000-8000-000000000806"
        db.close(); context.deleteDatabase(name)
        db = Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            val scope = task126ActiveOwnerStoreScope(owner, selectedShop(shop))
            shopSyncReader.checkpointFixture = activateEmptyV6EventRecoveryFixture(context,db,owner,selectedShop(shop))
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            val tracker = CatalogSyncStateTracker(repository.resolveBusinessDataScope(scope))
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader, businessDataScopeRuntimeGuard = tracker)
            repeat(products) { repository.addProduct(Product(barcode = "v6-exhausted-$it", productName = "V6 Exhausted", purchasePrice = 4.0, retailPrice = 6.0)) }
            val producerCalls = mutableListOf<JsonObject>()
            val failed = guardedV6Events(shop, tracker) { _, payload ->
                producerCalls += payload
                Result.failure(v6BadRequest())
            }
            tracker.withBusinessDataScopeFlight(owner, selectedShop(shop)) {
                repository.syncCatalogQuickWithEvents(FakeCatalogRemote016(), RecordingPriceRemote016(), failed, owner,
                    progressReporter = CatalogSyncProgressReporter { }, selectedShop = selectedShop(shop)).getOrThrow()
            }
            val produced = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(2, produced.size)
            assertEquals(produced.map { it.clientEventId }, producerCalls.map { it.getValue("p_client_event_id").jsonPrimitive.content })
            assertTrue(produced.all { row ->
                val retry = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(row.lastErrorType)))
                row.attemptCount == 1 && retry.category == SyncErrorCategory.PayloadValidation &&
                    retry.phase == "blocked" && retry.windowAttempts == 1
            })
            assertFalse("Catalog bodies must really be acknowledged before constructing historical event rows", db.productRemoteRefDao().hasPendingWork())
            // A historical exhausted row is a persisted fixture, not five retries of a newly stable failure.
            // Old PRICES envelopes froze only primary price IDs; their original key has that fingerprint.
            // The exceptional legacy correction may recover parents from the real current ACK evidence.
            val historicalJson = Json { encodeDefaults = true }
            val historical = produced.map { row ->
                val producedIds = Json.decodeFromString<SyncEventEntityIds>(row.entityIdsJson)
                val originalIds = if (row.domain == SyncEventDomains.PRICES) producedIds.copy(productIds = emptyList()) else producedIds
                val fingerprint = listOf(originalIds.supplierIds.sorted().joinToString(","),
                    originalIds.categoryIds.sorted().joinToString(","), originalIds.productIds.sorted().joinToString(","),
                    originalIds.priceIds.sorted().joinToString(","), originalIds.sessionIds.sorted().joinToString(","))
                    .joinToString("|").hashCode().toUInt().toString(16)
                val chunkIndex = Json.parseToJsonElement(row.metadataJson).jsonObject.getValue("chunk_index").jsonPrimitive.int
                assertEquals("The fixture must retain the key of the original historical body",
                    "android-${row.batchId}-${row.domain}-${row.eventType}-$chunkIndex-$fingerprint", row.clientEventId)
                row.copy(attemptCount = 5, lastErrorType = "PayloadValidationV6ShopScope",
                    entityIdsJson = historicalJson.encodeToString(originalIds))
            }
            historical.forEach { db.syncEventOutboxDao().update(it) }
            val current = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(SyncErrorCategory.PayloadValidation, SyncErrorClassifier.classify(v6BadRequest()).category)
            assertEquals(2, current.size)
            assertTrue(current.all { it.attemptCount == 5 && it.lastErrorType == "PayloadValidationV6ShopScope" })
            assertEquals(historical, current)
            // Historical Room format: retain every operation/body field; only the old error tag differs.
            if (legacyFormat) current.forEach { db.syncEventOutboxDao().update(it.copy(lastErrorType = SyncErrorCategory.PayloadValidation.name)) }
            val queued = db.syncEventOutboxDao().listPending(owner, 10)
            assertEquals(current.map { it.copy(lastErrorType = if (legacyFormat) SyncErrorCategory.PayloadValidation.name else "PayloadValidationV6ShopScope") }, queued)
            val device = requireNotNull(db.syncEventDeviceStateDao().get()).deviceId
            assertTrue(queued.all { it.sourceDeviceId == device && it.storeScope == "shop:$shop" })
            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build()
            assertEquals(queued, db.syncEventOutboxDao().listPending(owner, 10))
            val reopened = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader)
            val freshTracker = CatalogSyncStateTracker(reopened.resolveBusinessDataScope(scope))
            repository = DefaultInventoryRepository(db = db, shopSyncReadRemoteDataSource = shopSyncReader, businessDataScopeRuntimeGuard = freshTracker)
            block(owner, shop, freshTracker, queued)
        } finally {
            db.close(); context.deleteDatabase(name)
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        }
    }

    @Test
    fun `shop scoped catalog event sends remote store id without local scope prefix`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000725"
        val shopId = "00000000-0000-4000-8000-000000000726"
        repository.addProduct(
            Product(
                barcode = "shop-scope-record",
                productName = "Shop Scope Record",
                purchasePrice = 4.0,
                retailPrice = 6.0
            )
        )
        val syncEvents = FakeSyncEventRemote()

        repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            sessionRemote = null,
            selectedShop = selectedShop(shopId)
        ).getOrThrow()

        val catalogEvent = syncEvents.recordedParams.single { it.domain == SyncEventDomains.CATALOG }
        assertEquals(shopId, catalogEvent.storeId)
        assertEquals(shopId, catalogEvent.shopId)
        assertFalse(catalogEvent.storeId.orEmpty().startsWith("shop:"))
        assertTrue(db.syncEventOutboxDao().listPending(owner, 10).isEmpty())
    }

    @Test
    fun `shop scoped outbox retry sends remote store id while retaining local scope row`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000727"
        val shopId = "00000000-0000-4000-8000-000000000728"
        val storeScope = "shop:$shopId"
        db.syncEventOutboxDao().insert(
            testSyncEventOutboxEntry(
                ownerUserId = owner,
                clientEventId = "shop-scope-retry",
                createdAtMs = 1L,
                attemptCount = 0,
                storeScope = storeScope,
                ids = SyncEventEntityIds(productIds = listOf("00000000-0000-4000-8000-000000000729"))
            )
        )
        val syncEvents = FakeSyncEventRemote()

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            sessionRemote = null,
            selectedShop = selectedShop(shopId)
        ).getOrThrow()

        val retryEvent = syncEvents.recordedParams.single()
        assertEquals(1, summary.syncEventOutboxRetried)
        assertEquals(0, summary.syncEventOutboxPending)
        assertEquals(shopId, retryEvent.storeId)
        assertEquals(shopId, retryEvent.shopId)
        assertFalse(retryEvent.storeId.orEmpty().startsWith("shop:"))
        assertTrue(db.syncEventOutboxDao().listPending(owner, 10).isEmpty())
    }

    @Test
    fun `070 rpc failure enqueues event and logs privacy safe lifecycle fields`() = runTest {
        ShadowLog.clear()
        val owner = "00000000-0000-4000-8000-000000000705"
        val sensitiveBarcode = "070-privacy-barcode"
        val sensitiveProductName = "070 Privacy Product"
        repository.addProduct(
            Product(
                barcode = sensitiveBarcode,
                productName = sensitiveProductName,
                purchasePrice = 4.0,
                retailPrice = 6.0
            )
        )
        val syncEvents = FakeSyncEventRemote().apply {
            failRecordForDomains += SyncEventDomains.CATALOG
        }

        val summary = repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        val logs = ShadowLog.getLogsForTag("CatalogCloudSync").map { it.msg }
        assertEquals(1, summary.syncEventOutboxPending)
        val queued = db.syncEventOutboxDao().listPending(owner, 10).single()
        val retryMetadata = requireNotNull(SyncEventRetryMetadata.decode(requireNotNull(queued.lastErrorType)))
        assertEquals(1, queued.attemptCount)
        assertEquals(1, retryMetadata.windowAttempts)
        assertEquals(SyncErrorCategory.NetworkOfflineOrTimeout, retryMetadata.category)
        assertEquals("waiting", retryMetadata.phase)
        assertTrue(
            logs.any {
                it.contains("sync_event_outbox_enqueue") &&
                    it.contains("outboxInserted=1") &&
                    it.contains("eventType=catalog_changed") &&
                    it.contains("attempted=1") &&
                    it.contains("clientEventIdHash=")
            }
        )
        assertTrue(
            logs.any {
                it.contains("sync_events_summary") &&
                    it.contains("catalogEventOutcome=enqueued") &&
                    it.contains("syncEventOutboxInserted=1")
            }
        )
        assertTrue(logs.none { it.contains(sensitiveBarcode) })
        assertTrue(logs.none { it.contains(sensitiveProductName) })
        assertTrue(logs.none { it.contains("clientEventId=android-") })
        assertTrue(logs.none { it.contains("entityIds=") })
    }

    @Test
    fun `070 summary distinguishes recorded and enqueued event outcomes`() = runTest {
        ShadowLog.clear()
        val owner = "00000000-0000-4000-8000-000000000706"
        repository.addProduct(
            Product(
                barcode = "070-partial-outcome",
                productName = "Partial Outcome",
                purchasePrice = 2.0,
                retailPrice = 3.0
            )
        )
        val syncEvents = FakeSyncEventRemote().apply {
            failRecordForDomains += SyncEventDomains.PRICES
        }

        val summary = repository.syncCatalogQuickWithEvents(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        val summaryLog = ShadowLog.getLogsForTag("CatalogCloudSync")
            .map { it.msg }
            .single { it.contains("sync_events_summary phase=quick") }
        assertEquals(1, summary.syncEventOutboxPending)
        assertEquals(listOf(SyncEventDomains.CATALOG), syncEvents.recordedParams.map { it.domain })
        assertTrue(summaryLog.contains("catalogEventOutcome=recorded"))
        assertTrue(summaryLog.contains("priceEventOutcome=enqueued"))
        assertTrue(summaryLog.contains("syncEventOutboxInserted=1"))
    }

    @Test
    fun `045 watermark advances only after event apply succeeds`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000458"
        val productRemoteId = "00000000-0000-4000-8000-000000000459"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "sync-event-045-watermark",
                        productName = "Watermark"
                    )
                )
            )
        ).apply {
            failNextFetch = IOException("targeted fetch failed")
        }
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 7,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(productIds = listOf(productRemoteId)),
                createdAt = "2026-04-24T10:00:00Z"
            )
        }

        val failed = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(failed.isFailure)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))

        val ok = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(7, ok.syncEventsWatermarkAfter)
        assertEquals(7, db.syncEventWatermarkDao().get(owner, "")!!.lastSyncEventId)
    }

    @Test
    fun `061 drain marks manual full sync for null entity ids gap`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000611"
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016(configured = false)
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 11,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = null,
                createdAt = "2026-04-26T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertFalse(summary.syncEventsTooLarge)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 11L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, applyStatus.reason)
        assertNotNull(applyStatus.nextRetryAtMs)
        val journal = db.syncRecoveryJournalDao().get()!!
        assertEquals(task126OwnerHash(owner), journal.ownerHash)
        assertEquals(Task126SyncPolicy.DEFAULT_STORE_ID, journal.storeScope)
        assertEquals(SyncRecoveryJournalPhases.REQUIRED, journal.phase)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, journal.reason)
        assertEquals(11L, journal.blockingEventId)
        assertTrue(journal.deviceId.isNotBlank())
        assertNotNull(journal.nextRetryAtMs)

        val relaunchedScope = repository.resolveBusinessDataScope(
            task126ActiveOwnerStoreScope(owner, selectedShop = null)
        )
        assertEquals(Task126BusinessDataScopeStatus.ERROR_RECOVERABLE, relaunchedScope.status)
        assertEquals("sync_recovery_required", relaunchedScope.errorCode)
    }

    @Test
    fun `139 repeated missing ids observation does not consume recovery retry budgets`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001399"
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1399,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = null,
                createdAt = "2026-07-21T10:00:00Z"
            )
        }

        repeat(8) {
            val summary = repository.drainSyncEventsFromRemote(
                remote = FakeCatalogRemote016(),
                priceRemote = RecordingPriceRemote016(configured = false),
                syncEventRemote = syncEvents,
                ownerUserId = owner,
                progressReporter = CatalogSyncProgressReporter { }
            ).getOrThrow()
            assertTrue(summary.manualFullSyncRequired)
            assertEquals(0, summary.syncEventsWatermarkAfter)
        }

        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1399L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, applyStatus.reason)
        assertEquals(1, applyStatus.attemptCount)
        assertNotNull(applyStatus.nextRetryAtMs)
        val journal = db.syncRecoveryJournalDao().get()!!
        assertEquals(0, journal.attemptCount)
        assertEquals(1399L, journal.blockingEventId)
        assertEquals(SyncRecoveryJournalPhases.REQUIRED, journal.phase)
    }

    @Test
    fun `061 drain marks manual full sync for empty entity ids with changed count`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000612"
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 12,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(),
                createdAt = "2026-04-26T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 12L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, applyStatus.reason)
    }

    @Test
    fun `114 drain stops immediately when unapplied event blocks checkpoint`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001147"
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = "self-device-114-gap", createdAtMs = 1L)
        )
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = null,
                createdAt = "2026-07-06T10:00:00Z"
            )
            for (index in 2..100) {
                externalEvents += SyncEventRemoteRow(
                    id = index.toLong(),
                    ownerUserId = owner,
                    domain = SyncEventDomains.CATALOG,
                    eventType = SyncEventTypes.CATALOG_CHANGED,
                    sourceDeviceId = "self-device-114-gap",
                    changedCount = 1,
                    entityIds = SyncEventEntityIds(
                        productIds = listOf(
                            "11400000-0000-4000-8000-${index.toString().padStart(12, '0')}"
                        )
                    ),
                    createdAt = "2026-07-06T10:00:00Z"
                )
            }
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(100, summary.syncEventsFetched)
        assertEquals(0, summary.syncEventsSkippedSelf)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        assertEquals(1, syncEvents.fetchCalls)
        assertEquals(
            SyncEventApplyStatusReasons.MISSING_ENTITY_IDS,
            db.syncEventApplyStatusDao().get(owner, "", 1L)!!.reason
        )
        assertNull(db.syncEventApplyStatusDao().get(owner, "", 2L))
    }

    @Test
    fun `139 self event with incomplete primary ids blocks before self skip`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001391"
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = "self-device-139", createdAtMs = 1L)
        )
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1391,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "self-device-139",
                changedCount = 2,
                entityIds = SyncEventEntityIds(
                    productIds = listOf("13900000-0000-4000-8000-000000000001")
                ),
                createdAt = "2026-07-21T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertEquals(0, summary.syncEventsSkippedSelf)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        val status = db.syncEventApplyStatusDao().get(owner, "", 1391L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, status.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_ENTITY_IDS, status.reason)
    }

    @Test
    fun `139 event type mismatched with domain blocks before apply and requires recovery`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001398"
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1398,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.PRICES_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 0,
                entityIds = SyncEventEntityIds(),
                createdAt = "2026-07-21T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsProcessed)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
        val status = db.syncEventApplyStatusDao().get(owner, "", 1398L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, status.status)
        assertEquals(SyncEventApplyStatusReasons.UNSUPPORTED_EVENT_TYPE, status.reason)
        val journal = db.syncRecoveryJournalDao().get()!!
        assertEquals(SyncRecoveryJournalPhases.REQUIRED, journal.phase)
        assertEquals(SyncEventApplyStatusReasons.UNSUPPORTED_EVENT_TYPE, journal.reason)
        assertEquals(1398L, journal.blockingEventId)
    }

    @Test
    fun `139 shop events validate shop scope without requiring actor owner equality`() = runTest {
        val authenticatedOwner = "00000000-0000-4000-8000-000000001392"
        val actorOwner = "00000000-0000-4000-8000-000000001393"
        val activeShopId = "00000000-0000-4000-8000-000000001394"
        val foreignShopId = "00000000-0000-4000-8000-000000001395"
        val syncEvents = FakeSyncEventRemote()
        shopSyncReader.eventRows += SyncEventRemoteRow(
            id = 1,
            ownerUserId = actorOwner,
            shopId = activeShopId,
            domain = SyncEventDomains.CATALOG,
            eventType = SyncEventTypes.CATALOG_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = 0,
            entityIds = SyncEventEntityIds(),
            createdAt = "2026-07-21T10:00:00Z"
        )
        shopSyncReader.eventRows += SyncEventRemoteRow(
            id = 2,
            ownerUserId = actorOwner,
            shopId = foreignShopId,
            domain = SyncEventDomains.CATALOG,
            eventType = SyncEventTypes.CATALOG_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = 0,
            entityIds = SyncEventEntityIds(),
            createdAt = "2026-07-21T10:00:01Z"
        )

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = authenticatedOwner,
            progressReporter = CatalogSyncProgressReporter { },
            selectedShop = selectedShop(activeShopId)
        ).getOrThrow()

        assertEquals(1, summary.syncEventsProcessed)
        assertEquals(1, summary.syncEventsWatermarkAfter)
        assertTrue(summary.manualFullSyncRequired)
        assertEquals(
            SyncEventApplyStatusReasons.APPLIED,
            db.syncEventApplyStatusDao()
                .get(authenticatedOwner, "shop:$activeShopId", 1L)!!.reason
        )
        assertEquals(
            SyncEventApplyStatusReasons.SCOPE_MISMATCH,
            db.syncEventApplyStatusDao()
                .get(authenticatedOwner, "shop:$activeShopId", 2L)!!.reason
        )
    }

    @Test
    fun `wechat 004 real local Supabase fixture converges through production incremental apply`() =
        runTest {
            val fixturePath = System.getenv("WECHAT_004_LOCAL_E2E_FIXTURE")
            assumeTrue("WECHAT_004_LOCAL_E2E_FIXTURE is required for the real local gate", !fixturePath.isNullOrBlank())
            val root = Json.parseToJsonElement(File(checkNotNull(fixturePath)).readText()).jsonObject
            assertEquals("supabase_local_real", root.getValue("provenance").jsonObject
                .getValue("kind").jsonPrimitive.content)
            val actor = root.getValue("actorUserId").jsonPrimitive.content
            val shopId = root.getValue("shopId").jsonPrimitive.content
            val supplier = Json.decodeFromJsonElement<InventorySupplierRow>(root.getValue("supplier"))
            val category = Json.decodeFromJsonElement<InventoryCategoryRow>(root.getValue("category"))
            val product = Json.decodeFromJsonElement<InventoryProductRow>(root.getValue("product"))
            val prices = root.getValue("prices").jsonArray.map {
                Json.decodeFromJsonElement<InventoryProductPriceRow>(it)
            }
            val events = root.getValue("events").jsonArray.map {
                Json.decodeFromJsonElement<SyncEventRemoteRow>(it)
            }

            events.forEach { event ->
                val ids = requireNotNull(event.entityIds)
                if (ids.supplierIds.isNotEmpty()) {
                    shopSyncReader.enqueueTargetedResponse(
                        ShopSyncRowDomain.SUPPLIERS,
                        ShopSyncRows.Suppliers(listOf(supplier))
                    )
                }
                if (ids.categoryIds.isNotEmpty()) {
                    shopSyncReader.enqueueTargetedResponse(
                        ShopSyncRowDomain.CATEGORIES,
                        ShopSyncRows.Categories(listOf(category))
                    )
                }
                if (ids.productIds.isNotEmpty() && event.domain == SyncEventDomains.CATALOG) {
                    shopSyncReader.enqueueTargetedResponse(
                        ShopSyncRowDomain.PRODUCTS,
                        ShopSyncRows.Products(listOf(product))
                    )
                }
                if (ids.priceIds.isNotEmpty()) {
                    shopSyncReader.enqueueTargetedResponse(
                        ShopSyncRowDomain.PRICES,
                        ShopSyncRows.Prices(prices.filter { it.id in ids.priceIds })
                    )
                }
            }
            shopSyncReader.eventRows += events

            val summary = repository.drainSyncEventsFromRemote(
                remote = FakeCatalogRemote016(),
                priceRemote = RecordingPriceRemote016(configured = false),
                syncEventRemote = FakeSyncEventRemote(),
                ownerUserId = actor,
                progressReporter = CatalogSyncProgressReporter { },
                selectedShop = selectedShop(shopId)
            ).getOrThrow()

            val stored = checkNotNull(repository.findProductByBarcode(product.barcode))
            assertEquals(product.id, db.productRemoteRefDao().getByProductId(stored.id)?.remoteId)
            assertEquals(product.productName, stored.productName)
            assertEquals(category.name, stored.categoryId?.let { db.categoryDao().getById(it)?.name })
            assertEquals(supplier.name, stored.supplierId?.let { db.supplierDao().getById(it)?.name })
            assertEquals(prices.size, db.productPriceDao().countAll())
            assertEquals(events.size, summary.syncEventsProcessed)
            assertFalse(summary.fullCatalogFetch)
            assertFalse(summary.fullPriceFetch)
        }

    @Test
    fun `wechat 003 admin events converge catalog lifecycle and reject a foreign shop row`() =
        runTest {
            val authenticatedOwner = "00000000-0000-4000-8000-000000003001"
            val mutationActor = "00000000-0000-4000-8000-000000003002"
            val activeShopId = "00000000-0000-4000-8000-000000003003"
            val foreignShopId = "00000000-0000-4000-8000-000000003004"
            val sourceSupplierId = "00000000-0000-4000-8000-000000003011"
            val replacementSupplierId = "00000000-0000-4000-8000-000000003012"
            val sourceCategoryId = "00000000-0000-4000-8000-000000003021"
            val replacementCategoryId = "00000000-0000-4000-8000-000000003022"
            val productId = "00000000-0000-4000-8000-000000003031"
            val initialPriceId = "00000000-0000-4000-8000-000000003041"
            val changedPriceId = "00000000-0000-4000-8000-000000003042"
            val firstImageVersionId = "00000000-0000-4000-8000-000000003051"
            val replacementImageVersionId = "00000000-0000-4000-8000-000000003052"
            val foreignProductId = "00000000-0000-4000-8000-000000003061"
            val barcode = "WeChat-Case-003"

            val sourceSupplier = InventorySupplierRow(
                id = sourceSupplierId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                name = "Source supplier",
                updatedAt = "2026-08-13T10:00:00Z"
            )
            val replacementSupplier = InventorySupplierRow(
                id = replacementSupplierId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                name = "Replacement supplier",
                updatedAt = "2026-08-13T10:01:00Z"
            )
            val sourceCategory = InventoryCategoryRow(
                id = sourceCategoryId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                name = "Source category",
                updatedAt = "2026-08-13T10:00:00Z"
            )
            val replacementCategory = InventoryCategoryRow(
                id = replacementCategoryId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                name = "Replacement category",
                updatedAt = "2026-08-13T10:01:00Z"
            )
            val createdProduct = InventoryProductRow(
                id = productId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                barcode = barcode,
                productName = "Created by Mini Program",
                purchasePrice = 10.0,
                retailPrice = 20.0,
                supplierId = sourceSupplierId,
                categoryId = sourceCategoryId,
                stockQuantity = 1.0,
                primaryImageVersionId = firstImageVersionId,
                primaryImageUpdatedAt = "2026-08-13T10:00:00Z",
                updatedAt = "2026-08-13T10:00:00Z"
            )
            val updatedProduct = createdProduct.copy(
                productName = "Updated by Mini Program",
                purchasePrice = 12.0,
                retailPrice = 23.456,
                supplierId = replacementSupplierId,
                categoryId = replacementCategoryId,
                stockQuantity = 2.0,
                primaryImageVersionId = replacementImageVersionId,
                primaryImageUpdatedAt = "2026-08-13T10:01:00Z",
                updatedAt = "2026-08-13T10:01:00Z"
            )
            val archivedProduct = updatedProduct.copy(
                updatedAt = "2026-08-13T10:02:00Z",
                deletedAt = "2026-08-13T10:02:00Z"
            )
            val restoredProduct = updatedProduct.copy(
                updatedAt = "2026-08-13T10:03:00Z",
                deletedAt = null
            )
            val initialPrice = InventoryProductPriceRow(
                id = initialPriceId,
                ownerUserId = mutationActor,
                shopId = activeShopId,
                productId = productId,
                type = "RETAIL",
                price = 20.0,
                priceCanonical = "20.000",
                effectiveAt = "2026-08-13 10:00:00",
                source = "WECHAT_MINI_PROGRAM",
                createdAt = "2026-08-13 10:00:00",
                updatedAt = "2026-08-13T10:00:00Z"
            )
            val changedPrice = initialPrice.copy(
                id = changedPriceId,
                price = 23.456,
                priceCanonical = "23.456",
                effectiveAt = "2026-08-13 10:01:00",
                createdAt = "2026-08-13 10:01:00",
                updatedAt = "2026-08-13T10:01:00Z"
            )

            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.SUPPLIERS,
                ShopSyncRows.Suppliers(listOf(sourceSupplier))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.CATEGORIES,
                ShopSyncRows.Categories(listOf(sourceCategory))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRODUCTS,
                ShopSyncRows.Products(listOf(createdProduct))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.SUPPLIERS,
                ShopSyncRows.Suppliers(
                    listOf(
                        sourceSupplier.copy(
                            updatedAt = "2026-08-13T10:01:00Z",
                            deletedAt = "2026-08-13T10:01:00Z"
                        ),
                        replacementSupplier
                    )
                )
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.CATEGORIES,
                ShopSyncRows.Categories(
                    listOf(
                        sourceCategory.copy(
                            updatedAt = "2026-08-13T10:01:00Z",
                            deletedAt = "2026-08-13T10:01:00Z"
                        ),
                        replacementCategory
                    )
                )
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRODUCTS,
                ShopSyncRows.Products(listOf(updatedProduct))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRODUCTS,
                ShopSyncRows.Products(listOf(archivedProduct))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRODUCTS,
                ShopSyncRows.Products(listOf(restoredProduct))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRICES,
                ShopSyncRows.Prices(listOf(initialPrice))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRICES,
                ShopSyncRows.Prices(listOf(changedPrice))
            )
            shopSyncReader.enqueueTargetedResponse(
                ShopSyncRowDomain.PRICES,
                ShopSyncRows.Prices(listOf(changedPrice))
            )

            fun adminEvent(
                id: Long,
                domain: String,
                eventType: String,
                ids: SyncEventEntityIds,
                shopId: String = activeShopId
            ) = SyncEventRemoteRow(
                id = id,
                ownerUserId = mutationActor,
                shopId = shopId,
                domain = domain,
                eventType = eventType,
                source = "admin_web",
                sourceDeviceId = "wechat-mini-program",
                changedCount = SyncEventContract.primaryChangedCount(domain, ids),
                entityIds = ids,
                createdAt = "2026-08-13T10:0${id - 1}:00Z"
            )

            val createIds = SyncEventEntityIds(
                supplierIds = listOf(sourceSupplierId),
                categoryIds = listOf(sourceCategoryId),
                productIds = listOf(productId)
            )
            val relationReplacementIds = SyncEventEntityIds(
                supplierIds = listOf(sourceSupplierId, replacementSupplierId),
                categoryIds = listOf(sourceCategoryId, replacementCategoryId),
                productIds = listOf(productId)
            )
            val productOnlyIds = SyncEventEntityIds(productIds = listOf(productId))
            val validEvents = listOf(
                adminEvent(1, SyncEventDomains.CATALOG, SyncEventTypes.CATALOG_CHANGED, createIds),
                adminEvent(
                    2,
                    SyncEventDomains.CATALOG,
                    SyncEventTypes.CATALOG_CHANGED,
                    relationReplacementIds
                ),
                adminEvent(
                    3,
                    SyncEventDomains.CATALOG,
                    SyncEventTypes.CATALOG_TOMBSTONE,
                    productOnlyIds
                ),
                adminEvent(
                    4,
                    SyncEventDomains.CATALOG,
                    SyncEventTypes.CATALOG_CHANGED,
                    productOnlyIds
                ),
                adminEvent(
                    5,
                    SyncEventDomains.PRICES,
                    SyncEventTypes.PRICES_CHANGED,
                    SyncEventEntityIds(priceIds = listOf(initialPriceId))
                ),
                adminEvent(
                    6,
                    SyncEventDomains.PRICES,
                    SyncEventTypes.PRICES_CHANGED,
                    SyncEventEntityIds(priceIds = listOf(changedPriceId))
                ),
                adminEvent(
                    7,
                    SyncEventDomains.PRICES,
                    SyncEventTypes.PRICES_CHANGED,
                    SyncEventEntityIds(priceIds = listOf(changedPriceId))
                )
            )
            shopSyncReader.eventRows += validEvents
            shopSyncReader.eventRows += adminEvent(
                id = 8,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                ids = SyncEventEntityIds(productIds = listOf(foreignProductId)),
                shopId = foreignShopId
            )

            data class AppliedCatalogState(
                val productName: String?,
                val supplierName: String?,
                val categoryName: String?,
                val retailPrice: Double?,
                val imageVersionId: String?
            )

            suspend fun appliedCatalogState(): AppliedCatalogState? {
                val ref = db.productRemoteRefDao().getByRemoteId(productId) ?: return null
                val product = db.productDao().getById(ref.productId) ?: return null
                return AppliedCatalogState(
                    productName = product.productName,
                    supplierName = product.supplierId?.let { db.supplierDao().getById(it)?.name },
                    categoryName = product.categoryId?.let { db.categoryDao().getById(it)?.name },
                    retailPrice = product.retailPrice,
                    imageVersionId = product.primaryImageVersionId
                )
            }

            val statesBeforeProductApply = mutableListOf<AppliedCatalogState?>()
            val statesBeforePriceApply = mutableListOf<AppliedCatalogState?>()
            shopSyncReader.beforeTargetedRequest = { domain, ids ->
                if (domain == ShopSyncRowDomain.PRODUCTS && ids == listOf(productId)) {
                    statesBeforeProductApply += appliedCatalogState()
                }
                if (domain == ShopSyncRowDomain.PRICES && statesBeforePriceApply.isEmpty()) {
                    statesBeforePriceApply += appliedCatalogState()
                }
            }

            assertTrue(
                validEvents.all { event ->
                    SyncEventContract.hasCompletePrimaryIds(
                        event.domain,
                        event.changedCount,
                        requireNotNull(event.entityIds)
                    )
                }
            )
            assertEquals(5, SyncEventContract.primaryChangedCount(
                SyncEventDomains.CATALOG,
                relationReplacementIds
            ))

            val summary = repository.drainSyncEventsFromRemote(
                remote = FakeCatalogRemote016(),
                priceRemote = RecordingPriceRemote016(configured = false),
                syncEventRemote = FakeSyncEventRemote(),
                ownerUserId = authenticatedOwner,
                progressReporter = CatalogSyncProgressReporter { },
                selectedShop = selectedShop(activeShopId)
            ).getOrThrow()

            assertEquals(
                listOf(
                    null,
                    AppliedCatalogState(
                        "Created by Mini Program",
                        "Source supplier",
                        "Source category",
                        20.0,
                        firstImageVersionId
                    ),
                    AppliedCatalogState(
                        "Updated by Mini Program",
                        "Replacement supplier",
                        "Replacement category",
                        23.456,
                        replacementImageVersionId
                    ),
                    null
                ),
                statesBeforeProductApply
            )
            assertEquals(
                listOf(
                    AppliedCatalogState(
                        "Updated by Mini Program",
                        "Replacement supplier",
                        "Replacement category",
                        23.456,
                        replacementImageVersionId
                    )
                ),
                statesBeforePriceApply
            )
            val restored = checkNotNull(repository.findProductByBarcode(barcode))
            assertEquals(barcode, restored.barcode)
            assertEquals("Updated by Mini Program", restored.productName)
            assertEquals(23.456, restored.retailPrice ?: Double.NaN, 0.0001)
            assertEquals(replacementImageVersionId, restored.primaryImageVersionId)
            assertEquals(
                "Replacement supplier",
                restored.supplierId?.let { db.supplierDao().getById(it)?.name }
            )
            assertEquals(
                "Replacement category",
                restored.categoryId?.let { db.categoryDao().getById(it)?.name }
            )
            assertNull(db.supplierRemoteRefDao().getByRemoteId(sourceSupplierId))
            assertNull(db.categoryRemoteRefDao().getByRemoteId(sourceCategoryId))
            assertNotNull(db.supplierRemoteRefDao().getByRemoteId(replacementSupplierId))
            assertNotNull(db.categoryRemoteRefDao().getByRemoteId(replacementCategoryId))

            val retailHistory = repository.getPriceSeries(restored.id, "RETAIL").first()
            assertEquals(listOf(23.456, 20.0), retailHistory.map { it.price })
            assertEquals(2, retailHistory.size)
            assertEquals(2, db.productPriceDao().countAll())
            assertNotNull(db.productPriceRemoteRefDao().getByRemoteId(initialPriceId))
            assertNotNull(db.productPriceRemoteRefDao().getByRemoteId(changedPriceId))

            assertEquals(8, summary.syncEventsFetched)
            assertEquals(7, summary.syncEventsProcessed)
            assertEquals(7L, summary.syncEventsWatermarkAfter)
            assertFalse(summary.fullCatalogFetch)
            assertFalse(summary.fullPriceFetch)
            assertTrue(summary.syncEventsGapDetected)
            assertTrue(summary.manualFullSyncRequired)
            (1L..7L).forEach { eventId ->
                assertEquals(
                    SyncEventApplyStatusReasons.APPLIED,
                    db.syncEventApplyStatusDao()
                        .get(authenticatedOwner, "shop:$activeShopId", eventId)!!.reason
                )
            }
            assertEquals(
                SyncEventApplyStatusReasons.SCOPE_MISMATCH,
                db.syncEventApplyStatusDao()
                    .get(authenticatedOwner, "shop:$activeShopId", 8L)!!.reason
            )
            assertEquals(
                SyncEventApplyStatusReasons.SCOPE_MISMATCH,
                db.syncRecoveryJournalDao().get()!!.reason
            )
            assertTrue(
                shopSyncReader.targetedRequests.none { (_, ids) -> foreignProductId in ids }
            )
            assertTrue(
                shopSyncReader.targetedRequests.contains(
                    ShopSyncRowDomain.SUPPLIERS to
                        listOf(sourceSupplierId, replacementSupplierId)
                )
            )
            assertTrue(
                shopSyncReader.targetedRequests.contains(
                    ShopSyncRowDomain.CATEGORIES to
                        listOf(sourceCategoryId, replacementCategoryId)
                )
            )
        }

    @Test
    fun `139 history event chunks V6 maximum twenty five ids into three row shop rpc reads`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001396"
        val activeShopId = "00000000-0000-4000-8000-000000001397"
        val sessionIds = (1..25).map { index ->
            "13920000-0000-4000-8000-${index.toString().padStart(12, '0')}"
        }
        shopSyncReader.targetedHistoryRows += sessionIds.mapIndexed { index, remoteId ->
            SharedSheetSessionRecord(
                remoteId = remoteId,
                payloadVersion = 1,
                displayName = "History $index",
                timestamp = "2026-07-21 10:00:00",
                supplier = "Supplier $index",
                category = "Category $index",
                isManualEntry = false,
                data = listOf(listOf("barcode", "quantity")),
                ownerUserId = owner,
                shopId = activeShopId,
                updatedAt = "2026-07-21T10:00:00Z"
            )
        }
        shopSyncReader.eventRows += SyncEventRemoteRow(
            id = 1396,
            ownerUserId = owner,
            shopId = activeShopId,
            domain = SyncEventDomains.HISTORY,
            eventType = SyncEventTypes.HISTORY_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = sessionIds.size,
            entityIds = SyncEventEntityIds(sessionIds = sessionIds),
            createdAt = "2026-07-21T10:00:01Z"
        )

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = FakeSyncEventRemote(),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            selectedShop = selectedShop(activeShopId)
        ).getOrThrow()

        assertEquals(25, summary.targetedHistoryFetched)
        assertEquals(25, summary.remoteHistoryUpdatesApplied)
        assertEquals(1396, summary.syncEventsWatermarkAfter)
        assertEquals(9, shopSyncReader.targetedRequests.size)
        assertTrue(shopSyncReader.targetedRequests.all { it.first == ShopSyncRowDomain.HISTORY })
        assertTrue(shopSyncReader.targetedRequests.dropLast(1).all { it.second.size == 3 })
        assertEquals(1, shopSyncReader.targetedRequests.last().second.size)
        assertEquals(sessionIds, shopSyncReader.targetedRequests.flatMap { it.second })
    }

    @Test
    fun `139 self verifying recovery baseline reaches marker noWork without relatching`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001400"
        val shopId = "00000000-0000-4000-8000-000000001401"
        val deviceId = "self-device-139-v6-baseline"
        val scope = ShopSyncScope(
            kind = ShopSyncScopeKinds.SHOP_SCOPED,
            key = "a".repeat(64),
            historyKind = ShopSyncScopeKinds.SHOP_SCOPED,
            accountKey = task126OwnerHash(owner),
            deviceKey = task126OwnerHash(deviceId)
        )
        val emptyDigest = shopSyncCheckpointChainDigest(emptyList())
        val catalogDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((emptyDigest + "\n" + emptyDigest + "\n" + emptyDigest).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val domain = ShopSyncDomainCheckpoint(
            activeCount = 0,
            tombstoneCount = 0,
            idSetDigest = emptyDigest,
            versionDigest = emptyDigest
        )
        val baselineCheckpoint = ShopSyncRecoveryCheckpoint(
            schemaVersion = "shop-sync-recovery-checkpoint-v1",
            status = "ready",
            shopId = shopId,
            scope = scope,
            syncEvents = ShopSyncEventCheckpoint(
                maxId = "7",
                verifiedBaselineId = "7",
                requiresFullRecovery = false,
                domainMaxIds = mapOf(
                    SyncEventDomains.CATALOG to "7",
                    SyncEventDomains.PRICES to "7",
                    SyncEventDomains.HISTORY to "7"
                )
            ),
            catalog = ShopSyncCatalogCheckpoint(
                suppliers = domain,
                categories = domain,
                products = domain.copy(identityDigest = emptyDigest),
                digest = catalogDigest
            ),
            prices = domain,
            history = domain,
            images = domain,
            integrity = ShopSyncIntegrityCheckpoint(0, 0, 0, 0, 0, 0),
            checkpointDigest = "f".repeat(64)
        )
        shopSyncReader.checkpointFixture = baselineCheckpoint
        db.businessDataScopeBindingDao().upsert(BusinessDataScopeBinding.from(
            task126ActiveOwnerStoreScope(owner, selectedShop(shopId)), 1L))
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = deviceId, createdAtMs = 1L)
        )
        db.syncEventWatermarkDao().upsert(
            SyncEventWatermark(owner, "shop:$shopId", 7L)
        )
        db.syncRecoveryBaselineDao().upsert(
            SyncRecoveryBaseline(
                generationId = "13900000-0000-4000-8000-000000001400",
                ownerHash = task126OwnerHash(owner),
                storeScope = "shop:$shopId",
                shopId = shopId,
                deviceId = deviceId,
                scopeKind = scope.kind,
                scopeKey = scope.key,
                checkpointJson = Json.encodeToString(baselineCheckpoint),
                activatedAtMs = 1L
            )
        )

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = FakeSyncEventRemote(),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            selectedShop = selectedShop(shopId)
        ).getOrThrow()

        assertEquals(0, summary.syncEventsFetched)
        assertEquals(0, summary.syncEventsProcessed)
        assertEquals(7L, summary.syncEventsWatermarkAfter)
        assertFalse(summary.manualFullSyncRequired)
        assertFalse(summary.syncEventsGapDetected)
        assertEquals("7", shopSyncReader.eventContexts.single().expectedEventMaxId)
        assertEquals(scope, shopSyncReader.eventContexts.single().expectedScope)
        assertNull(db.syncRecoveryJournalDao().get())
    }

    @Test
    fun `139 post recovery nonzero watermark carries checkpoint fence and retains recovery latch after a changed fence`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001398"
        val shopId = "00000000-0000-4000-8000-000000001399"
        val deviceId = "self-device-139-v6-fence"
        val scope = ShopSyncScope(
            kind = ShopSyncScopeKinds.SHOP_SCOPED,
            key = "a".repeat(64),
            historyKind = ShopSyncScopeKinds.SHOP_SCOPED,
            accountKey = task126OwnerHash(owner),
            deviceKey = task126OwnerHash(deviceId)
        )
        val emptyDigest = shopSyncCheckpointChainDigest(emptyList())
        val catalogDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((emptyDigest + "\n" + emptyDigest + "\n" + emptyDigest).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val domain = ShopSyncDomainCheckpoint(
            activeCount = 0,
            tombstoneCount = 0,
            idSetDigest = emptyDigest,
            versionDigest = emptyDigest
        )
        val baselineCheckpoint = ShopSyncRecoveryCheckpoint(
            schemaVersion = "shop-sync-recovery-checkpoint-v1",
            status = "ready",
            shopId = shopId,
            scope = scope,
            syncEvents = ShopSyncEventCheckpoint(
                maxId = "7",
                verifiedBaselineId = "7",
                requiresFullRecovery = false,
                domainMaxIds = mapOf(
                    SyncEventDomains.CATALOG to "7",
                    SyncEventDomains.PRICES to "7",
                    SyncEventDomains.HISTORY to "7"
                )
            ),
            catalog = ShopSyncCatalogCheckpoint(
                suppliers = domain,
                categories = domain,
                products = domain.copy(identityDigest = emptyDigest),
                digest = catalogDigest
            ),
            prices = domain,
            history = domain,
            images = domain,
            integrity = ShopSyncIntegrityCheckpoint(0, 0, 0, 0, 0, 0),
            checkpointDigest = "f".repeat(64)
        )
        db.businessDataScopeBindingDao().upsert(BusinessDataScopeBinding.from(
            task126ActiveOwnerStoreScope(owner, selectedShop(shopId)), 1L))
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = deviceId, createdAtMs = 1L)
        )
        db.syncEventWatermarkDao().upsert(
            SyncEventWatermark(owner, "shop:$shopId", 7L)
        )
        db.syncRecoveryBaselineDao().upsert(
            SyncRecoveryBaseline(
                generationId = "13900000-0000-4000-8000-000000001398",
                ownerHash = task126OwnerHash(owner),
                storeScope = "shop:$shopId",
                shopId = shopId,
                deviceId = deviceId,
                scopeKind = scope.kind,
                scopeKey = scope.key,
                checkpointJson = Json.encodeToString(baselineCheckpoint),
                activatedAtMs = 1L
            )
        )
        shopSyncReader.eventRows += SyncEventRemoteRow(
            id = 8L,
            ownerUserId = owner,
            shopId = shopId,
            domain = SyncEventDomains.CATALOG,
            eventType = SyncEventTypes.CATALOG_CHANGED,
            sourceDeviceId = "other-device",
            changedCount = 0,
            entityIds = SyncEventEntityIds(),
            createdAt = "2026-07-23T07:00:00Z"
        )

        val baselineBefore = db.syncRecoveryBaselineDao().get()
        val productsBefore = db.productDao().count()
        val pricesBefore = db.productPriceDao().countAll()
        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = FakeSyncEventRemote(),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            selectedShop = selectedShop(shopId)
        ).getOrThrow()

        assertEquals(7L, summary.syncEventsWatermarkAfter)
        assertEquals(baselineBefore, db.syncRecoveryBaselineDao().get())
        assertEquals(productsBefore, db.productDao().count())
        assertEquals(pricesBefore, db.productPriceDao().countAll())
        assertEquals(listOf("7", "8"), shopSyncReader.eventContexts.map { it.expectedEventMaxId })
        assertEquals(listOf(scope, scope), shopSyncReader.eventContexts.map { it.expectedScope })
        // A is a valid canonical receipt at 7. The negative remote fixture
        // captures max 8 with domain fences 7, then returns asOf domain fences 8.
        // That inconsistent captured window cannot publish C or idle/no-work;
        // a coherent ordinary delta is covered by the positive recovery tests.
        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(
            SyncEventApplyStatusReasons.CONVERGENCE_PROOF_REQUIRED,
            db.syncRecoveryJournalDao().get()!!.reason
        )
    }

    @Test
    fun `139 legacy event scope rejects foreign owner and store before apply`() = runTest {
        val authenticatedOwner = "00000000-0000-4000-8000-000000001397"
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1,
                ownerUserId = "00000000-0000-4000-8000-000000001398",
                storeId = "foreign-store",
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 0,
                entityIds = SyncEventEntityIds(),
                createdAt = "2026-07-21T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = authenticatedOwner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertEquals(0, summary.syncEventsProcessed)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertEquals(
            SyncEventApplyStatusReasons.SCOPE_MISMATCH,
            db.syncEventApplyStatusDao().get(authenticatedOwner, "", 1L)!!.reason
        )
    }

    @Test
    fun `061 drain does not mark manual full sync for empty entity ids with zero changed count`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000613"
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 13,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 0,
                entityIds = SyncEventEntityIds(),
                createdAt = "2026-04-26T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertFalse(summary.manualFullSyncRequired)
        assertFalse(summary.syncEventsGapDetected)
        assertFalse(summary.syncEventsTooLarge)
        assertEquals(13, summary.syncEventsWatermarkAfter)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 13L)!!
        assertEquals(SyncEventApplyStatusValues.APPLIED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.APPLIED, applyStatus.reason)
    }

    @Test
    fun `139 null entity ids with zero changed count is an applied no-op`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001398"
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1398,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 0,
                entityIds = null,
                createdAt = "2026-07-21T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertFalse(summary.manualFullSyncRequired)
        assertFalse(summary.syncEventsGapDetected)
        assertEquals(1398, summary.syncEventsWatermarkAfter)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
        assertNull(db.syncRecoveryJournalDao().get())
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1398L)!!
        assertEquals(SyncEventApplyStatusValues.APPLIED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.APPLIED, applyStatus.reason)
    }

    @Test
    fun `061 drain marks manual full sync for entity ids over budget`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000614"
        val productIds = (1..251).map { "00000000-0000-4000-8000-${it.toString().padStart(12, '0')}" }
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 14,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = productIds.size,
                entityIds = SyncEventEntityIds(productIds = productIds),
                createdAt = "2026-04-26T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsTooLarge)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 14L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.ENTITY_IDS_TOO_LARGE, applyStatus.reason)
    }

    @Test
    fun `114 drain flags missing targeted catalog row without advancing watermark`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001141"
        val missingProductId = "00000000-0000-4000-8000-000000001142"
        val remote = FakeCatalogRemote016()
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1141,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(productIds = listOf(missingProductId)),
                createdAt = "2026-07-06T10:00:00Z"
            )
            externalEvents += SyncEventRemoteRow(
                id = 1142,
                ownerUserId = owner,
                domain = SyncEventDomains.CATALOG,
                eventType = SyncEventTypes.CATALOG_CHANGED,
                sourceDeviceId = "self-device-061",
                changedCount = 1,
                entityIds = SyncEventEntityIds(
                    productIds = listOf("00000000-0000-4000-8000-000000001149")
                ),
                createdAt = "2026-07-06T10:00:01Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        assertEquals(1, remote.targetedFetchCount)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1141L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_REMOTE, applyStatus.reason)
        assertNotNull(applyStatus.nextRetryAtMs)
        assertNull(db.syncEventApplyStatusDao().get(owner, "", 1142L))
    }

    @Test
    fun `114 drain flags missing targeted price row without advancing watermark`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001143"
        val missingPriceId = "00000000-0000-4000-8000-000000001144"
        val priceRemote = RecordingPriceRemote016(configured = true)
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1142,
                ownerUserId = owner,
                domain = SyncEventDomains.PRICES,
                eventType = SyncEventTypes.PRICES_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(priceIds = listOf(missingPriceId)),
                createdAt = "2026-07-06T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertEquals(1, priceRemote.targetedFetchCount)
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1142L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_REMOTE, applyStatus.reason)
    }

    @Test
    fun `114 drain flags missing targeted history row without advancing watermark`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001145"
        val missingSessionId = "00000000-0000-4000-8000-000000001146"
        val syncEvents = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(
                id = 1143,
                ownerUserId = owner,
                domain = SyncEventDomains.HISTORY,
                eventType = SyncEventTypes.HISTORY_CHANGED,
                sourceDeviceId = "other-device",
                changedCount = 1,
                entityIds = SyncEventEntityIds(sessionIds = listOf(missingSessionId)),
                createdAt = "2026-07-06T10:00:00Z"
            )
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { },
            sessionRemote = FakeSessionBackupRemote023()
        ).getOrThrow()

        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(0, summary.syncEventsWatermarkAfter)
        assertNull(db.syncEventWatermarkDao().get(owner, ""))
        val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1143L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
        assertEquals(SyncEventApplyStatusReasons.MISSING_REMOTE, applyStatus.reason)
    }

    @Test
    fun recoveryRequiredLegacyHistoryWithoutJournalStillBlocksCloudAdmission() = runTest {
        val owner = "00000000-0000-4000-8000-000000001147"
        val sessionId = "00000000-0000-4000-8000-000000001148"
        val scope = task126ActiveOwnerStoreScope(owner, null)
        db.businessDataScopeBindingDao().upsert(BusinessDataScopeBinding.from(scope, 1L))
        repository.addProduct(Product(barcode = "legacy-local", productName = "Existing local product"))
        val tracker = CatalogSyncStateTracker(repository.resolveBusinessDataScope(scope))
        tracker.updateNetworkAvailability(true)
        assertEquals(Task126BusinessDataScopeStatus.READY, tracker.businessDataScopeState.value.status)
        repository = DefaultInventoryRepository(db, tracker)
        val events = FakeSyncEventRemote().apply {
            externalEvents += SyncEventRemoteRow(id = 1144L, ownerUserId = owner,
                domain = SyncEventDomains.HISTORY, eventType = SyncEventTypes.HISTORY_CHANGED,
                sourceDeviceId = "other-device", changedCount = 1,
                entityIds = SyncEventEntityIds(sessionIds = listOf(sessionId)), createdAt = "2026-07-06T10:00:00Z")
        }
        val sessions = FakeSessionBackupRemote023(records = listOf(SharedSheetSessionRecord(
            remoteId = sessionId, payloadVersion = 99, displayName = "Unsupported", timestamp = "2026-07-06 10:00:00",
            supplier = "Supplier", category = "Category", isManualEntry = false,
            data = listOf(listOf("barcode", "quantity")), ownerUserId = owner, updatedAt = "2026-07-06T10:00:00Z")))
        val triggers = mutableListOf<String>()
        val auto = CatalogAutoSyncCoordinator(repository, FakeCatalogRemote016(), RecordingPriceRemote016(configured = false),
            syncEventRemote = events, sessionRemote = sessions,
            authFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthState>(AuthState.SignedIn(owner, null)),
            syncStateTracker = tracker, scope = backgroundScope, debounceMs = Long.MAX_VALUE,
            onRecoveryRequired = { triggers += it })
        try {
            auto.runPushCycle("local_commit")
            assertEquals(listOf("catalog_push"), triggers)
            assertEquals(SyncEventApplyStatusReasons.UNSUPPORTED_PAYLOAD_VERSION,
                db.syncEventApplyStatusDao().get(owner, "", 1144L)?.reason)
            assertNull(db.syncRecoveryJournalDao().get())
            assertTrue(requireNotNull(tracker.lastOutcome.value).summary.manualFullSyncRequired)
            assertEquals(Task126BusinessDataScopeStatus.ERROR_RECOVERABLE, tracker.businessDataScopeState.value.status)
            assertEquals("sync_recovery_required", tracker.businessDataScopeState.value.errorCode)
            assertFalse(tracker.allowsBusinessDataScope(owner, null))
        } finally { auto.shutdown() }
    }

    @Test
    fun `139 drain blocks unsupported targeted history payload without advancing watermark`() =
        runTest {
            val owner = "00000000-0000-4000-8000-000000001147"
            val sessionId = "00000000-0000-4000-8000-000000001148"
            val syncEvents = FakeSyncEventRemote().apply {
                externalEvents += SyncEventRemoteRow(
                    id = 1144,
                    ownerUserId = owner,
                    domain = SyncEventDomains.HISTORY,
                    eventType = SyncEventTypes.HISTORY_CHANGED,
                    sourceDeviceId = "other-device",
                    changedCount = 1,
                    entityIds = SyncEventEntityIds(sessionIds = listOf(sessionId)),
                    createdAt = "2026-07-06T10:00:00Z"
                )
            }
            val sessionRemote = FakeSessionBackupRemote023(
                records = listOf(
                    SharedSheetSessionRecord(
                        remoteId = sessionId,
                        payloadVersion = 99,
                        displayName = "Unsupported",
                        timestamp = "2026-07-06 10:00:00",
                        supplier = "Supplier",
                        category = "Category",
                        isManualEntry = false,
                        data = listOf(listOf("barcode", "quantity")),
                        ownerUserId = owner,
                        updatedAt = "2026-07-06T10:00:00Z"
                    )
                )
            )

            val summary = repository.drainSyncEventsFromRemote(
                remote = FakeCatalogRemote016(),
                priceRemote = RecordingPriceRemote016(configured = false),
                syncEventRemote = syncEvents,
                ownerUserId = owner,
                progressReporter = CatalogSyncProgressReporter { },
                sessionRemote = sessionRemote
            ).getOrThrow()

            assertTrue(summary.manualFullSyncRequired)
            assertTrue(summary.syncEventsGapDetected)
            assertEquals(0, summary.syncEventsWatermarkAfter)
            val applyStatus = db.syncEventApplyStatusDao().get(owner, "", 1144L)!!
            assertEquals(SyncEventApplyStatusValues.BLOCKED, applyStatus.status)
            assertEquals(
                SyncEventApplyStatusReasons.UNSUPPORTED_PAYLOAD_VERSION,
                applyStatus.reason
            )
        }

    @Test
    fun `139 drain probes past iteration cap and journals the first unprocessed event`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000615"
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = "self-device-061", createdAtMs = 1L)
        )
        val syncEvents = FakeSyncEventRemote().apply {
            repeat(2_001) { index ->
                externalEvents += SyncEventRemoteRow(
                    id = (index + 1).toLong(),
                    ownerUserId = owner,
                    domain = SyncEventDomains.CATALOG,
                    eventType = SyncEventTypes.CATALOG_CHANGED,
                    sourceDeviceId = "self-device-061",
                    changedCount = 1,
                    entityIds = SyncEventEntityIds(
                        productIds = listOf(
                            "00000000-0000-4000-8000-${(index + 1).toString().padStart(12, '0')}"
                        )
                    ),
                    createdAt = "2026-04-26T10:00:00Z"
                )
            }
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(2_001, summary.syncEventsFetched)
        assertEquals(2_000, summary.syncEventsSkippedSelf)
        assertEquals(0, summary.syncEventsProcessed)
        assertTrue(summary.manualFullSyncRequired)
        assertTrue(summary.syncEventsGapDetected)
        assertEquals(2_000, summary.syncEventsWatermarkAfter)
        val blocked = db.syncEventApplyStatusDao().get(owner, "", 2_001L)!!
        assertEquals(SyncEventApplyStatusValues.BLOCKED, blocked.status)
        assertEquals(SyncEventApplyStatusReasons.DRAIN_LIMIT_REACHED, blocked.reason)
        val journal = db.syncRecoveryJournalDao().get()!!
        assertEquals(2_001L, journal.blockingEventId)
        assertEquals(SyncEventApplyStatusReasons.DRAIN_LIMIT_REACHED, journal.reason)
    }

    @Test
    fun `139 exact full pages do not invent recovery when overflow probe is empty`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000617"
        db.syncEventDeviceStateDao().insert(
            SyncEventDeviceState(deviceId = "self-device-061-exact", createdAtMs = 1L)
        )
        val syncEvents = FakeSyncEventRemote().apply {
            repeat(2_000) { index ->
                externalEvents += SyncEventRemoteRow(
                    id = (index + 1).toLong(),
                    ownerUserId = owner,
                    domain = SyncEventDomains.CATALOG,
                    eventType = SyncEventTypes.CATALOG_CHANGED,
                    sourceDeviceId = "self-device-061-exact",
                    changedCount = 1,
                    entityIds = SyncEventEntityIds(
                        productIds = listOf(
                            "10000000-0000-4000-8000-${(index + 1).toString().padStart(12, '0')}"
                        )
                    ),
                    createdAt = "2026-04-26T10:00:00Z"
                )
            }
        }

        val summary = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(2_000, summary.syncEventsFetched)
        assertEquals(2_000, summary.syncEventsSkippedSelf)
        assertFalse(summary.manualFullSyncRequired)
        assertFalse(summary.syncEventsGapDetected)
        assertEquals(2_000, summary.syncEventsWatermarkAfter)
        assertNull(db.syncRecoveryJournalDao().get())
    }

    @Test
    fun `061 drain capability false returns disabled fallback without hidden pull`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000616"
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016().apply {
            failIfCalled = true
        }
        val syncEvents = FakeSyncEventRemote(
            capabilities = SyncEventRemoteCapabilities.disabled("test_schema_missing")
        )

        val summary = repository.drainSyncEventsFromRemote(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.syncEventsDisabled)
        assertTrue(summary.syncEventsFallback044)
        assertFalse(summary.manualFullSyncRequired)
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, remote.targetedFetchCount)
    }

    @Test
    fun `139 transient drain capability failure cannot become no work`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001399"
        val syncEvents = FakeSyncEventRemote().apply {
            capabilityFailure = IOException("offline capability probe")
        }

        val result = repository.drainSyncEventsFromRemote(
            remote = FakeCatalogRemote016(),
            priceRemote = RecordingPriceRemote016(configured = false),
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        )

        assertTrue(result.isFailure)
        assertEquals(0, syncEvents.fetchCalls)
    }

    @Test
    fun `061 quick sync record rpc unavailable falls back push only`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000617"
        repository.addProduct(
            Product(
                barcode = "sync-event-061-rpc-unavailable",
                productName = "RPC unavailable",
                purchasePrice = 5.0,
                retailPrice = 8.0
            )
        )
        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016()
        val syncEvents = FakeSyncEventRemote(
            capabilities = SyncEventRemoteCapabilities(
                syncEventsAvailable = true,
                recordSyncEventAvailable = false,
                realtimeSyncEventsAvailable = true
            )
        )

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.syncEventsDisabled)
        assertTrue(summary.syncEventsFallback044)
        assertTrue(summary.syncEventsAvailable)
        assertFalse(summary.recordSyncEventAvailable)
        assertTrue(syncEvents.recordedParams.isEmpty())
        assertFalse(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, priceRemote.fetchCount)
    }

    @Test
    fun `135 quick sync fallback drains pending product tombstone without product row`() = runTest {
        val owner = "00000000-0000-4000-8000-000000001350"
        val remoteId = "00000000-0000-4000-8000-000000001351"
        repository.addProduct(
            Product(
                barcode = "task135-fallback-delete",
                productName = "Task 135 fallback delete",
                purchasePrice = 5.0,
                retailPrice = 8.0
            )
        )
        val product = repository.findProductByBarcode("task135-fallback-delete")!!
        db.openHelper.writableDatabase.execSQL("DELETE FROM product_remote_refs WHERE productId = ${product.id}")
        db.productRemoteRefDao().insert(ProductRemoteRef(productId = product.id, remoteId = remoteId,
            remoteUpdatedAt = "2026-10-23T12:00:00.123456Z"))
        val productCatalogChanged = mutableListOf<Long>()
        var genericCatalogChanged = 0
        repository.onProductCatalogChanged = { productCatalogChanged += it }
        repository.onCatalogChanged = { genericCatalogChanged++ }
        repository.deleteProduct(product)
        assertNull(repository.findProductByBarcode("task135-fallback-delete"))
        assertEquals(1, db.pendingCatalogTombstoneDao().count())
        assertEquals(listOf(product.id), productCatalogChanged)
        assertEquals(1, genericCatalogChanged)

        val remote = FakeCatalogRemote016()
        val priceRemote = RecordingPriceRemote016(configured = false)
        val syncEvents = FakeSyncEventRemote(
            capabilities = SyncEventRemoteCapabilities(
                syncEventsAvailable = true,
                recordSyncEventAvailable = false,
                realtimeSyncEventsAvailable = true
            )
        )

        val summary = repository.syncCatalogQuickWithEvents(
            remote = remote,
            priceRemote = priceRemote,
            syncEventRemote = syncEvents,
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertTrue(summary.syncEventsDisabled)
        assertTrue(summary.syncEventsFallback044)
        assertEquals(0, db.pendingCatalogTombstoneDao().count())
        assertEquals(1, remote.productTombstones.size)
        assertEquals(remoteId, remote.productTombstones.single().id)
        assertEquals(owner, remote.productTombstones.single().ownerUserId)
        assertEquals("2026-10-23T12:00:00.123456Z", remote.productTombstones.single().expectedUpdatedAt)
        assertEquals(1, summary.pushedProducts)
        assertEquals(0, remote.fetchCount)
        assertEquals(0, priceRemote.fetchCount)
        assertTrue(syncEvents.recordedParams.isEmpty())
    }

    @Test
    fun `044A manual sync summary marks full catalog and price fetch`() = runTest {
        val owner = "00000000-0000-4000-8000-00000000044a"
        val productRemoteId = "00000000-0000-4000-8000-00000000044b"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "044a-full",
                        productName = "Full sync 044A",
                        retailPrice = 1.0
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = "00000000-0000-4000-8000-00000000044c",
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "RETAIL",
                    price = 2.0,
                    effectiveAt = "2026-04-23 12:00:00",
                    source = "REMOTE",
                    createdAt = "2026-04-23 12:00:00"
                )
            )
        }
        val summary = repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()
        assertTrue(summary.fullCatalogFetch)
        assertTrue(summary.fullPriceFetch)
        assertEquals(1, summary.remoteProductIdsRequested)
        assertEquals(1, summary.remoteProductsFetched)
        assertEquals(1, summary.remotePriceIdsRequested)
        assertEquals(1, summary.remotePricesFetched)
        assertEquals(1, summary.pulledProductPrices)
        assertTrue(summary.incrementalRemoteSubsetVerifiable)
        assertNull(summary.incrementalRemoteNotVerifiableReason)
        assertEquals(1, remote.fetchCount)
        assertEquals(1, priceRemote.fetchCount)
    }

    @Test
    fun `044A full fetch metrics remain remote-row counts when inbound apply is no-op`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000451"
        val productRemoteId = "00000000-0000-4000-8000-000000000452"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "044a-metrics",
                        productName = "Metrics product",
                        retailPrice = 1.0
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = "00000000-0000-4000-8000-000000000453",
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "RETAIL",
                    price = 2.0,
                    effectiveAt = "2026-04-23 12:00:00",
                    source = "REMOTE",
                    createdAt = "2026-04-23 12:00:00"
                )
            )
        }

        repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()
        val second = repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()

        assertEquals(0, second.pulledProducts)
        assertEquals(1, second.remoteProductIdsRequested)
        assertEquals(1, second.remoteProductsFetched)
        assertEquals(0, second.pulledProductPrices)
        assertEquals(1, second.remotePriceIdsRequested)
        assertEquals(1, second.remotePricesFetched)
        assertEquals(2, remote.fetchCount)
        assertEquals(2, priceRemote.fetchCount)
    }

    @Test
    fun `product price full pull streams remote prices by page`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000460"
        val productRemoteId = "00000000-0000-4000-8000-000000000461"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "price-page-stream",
                        productName = "Price page stream",
                        retailPrice = 1.0
                    )
                )
            )
        )
        val priceRows = (0 until INVENTORY_REMOTE_PAGE_SIZE.toInt() + 5).map { index ->
            InventoryProductPriceRow(
                id = "00000000-0000-4000-8000-${"%012d".format(460_000 + index)}",
                ownerUserId = owner,
                productId = productRemoteId,
                type = "RETAIL",
                price = 2.0 + (index % 100) / 100.0,
                effectiveAt = "2026-04-23 12:${"%02d".format(index / 60)}:${"%02d".format(index % 60)}",
                source = "REMOTE",
                createdAt = "2026-04-23 12:${"%02d".format(index / 60)}:${"%02d".format(index % 60)}"
            )
        }
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = priceRows
        }

        val summary = repository.syncCatalogWithRemote(remote, priceRemote, owner).getOrThrow()

        assertEquals(priceRows.size, summary.remotePricesFetched)
        assertEquals(priceRows.size, summary.pulledProductPrices)
        assertEquals(2, priceRemote.pageFetchCount)
        assertEquals(listOf(null, priceRows[INVENTORY_REMOTE_PAGE_SIZE.toInt() - 1].id), priceRemote.pageAfterIds)
        assertEquals(1, priceRemote.fetchCount)
    }

    @Test
    fun `044A manual sync with prices disabled marks full catalog only`() = runTest {
        val owner = "00000000-0000-4000-8000-00000000044d"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = "00000000-0000-4000-8000-00000000044e",
                        ownerUserId = owner,
                        barcode = "044a-noprice",
                        productName = "No price remote",
                        retailPrice = 1.0
                    )
                )
            )
        )
        val summary = repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            owner
        ).getOrThrow()
        assertTrue(summary.fullCatalogFetch)
        assertFalse(summary.fullPriceFetch)
        assertEquals(0, summary.remotePriceIdsRequested)
    }

    @Test
    fun `044A bootstrap pull skips dirty catalog inbound overwrite`() = runTest {
        val owner = "00000000-0000-4000-8000-00000000044f"
        val supplierRemoteId = "00000000-0000-4000-8000-000000000454"
        val categoryRemoteId = "00000000-0000-4000-8000-000000000455"
        val productRemoteId = "00000000-0000-4000-8000-000000000450"
        val imageVersionV1 = "00000000-0000-4000-8000-00000000045a"
        val imageVersionV2 = "00000000-0000-4000-8000-00000000045b"
        val bundleV1 = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(
                    id = supplierRemoteId,
                    ownerUserId = owner,
                    name = "Remote Supplier V1"
                )
            ),
            categories = listOf(
                InventoryCategoryRow(
                    id = categoryRemoteId,
                    ownerUserId = owner,
                    name = "Remote Category V1"
                )
            ),
            products = listOf(
                InventoryProductRow(
                    id = productRemoteId,
                    ownerUserId = owner,
                    barcode = "044a-dirty",
                    productName = "Remote V1",
                    retailPrice = 10.0,
                    supplierId = supplierRemoteId,
                    categoryId = categoryRemoteId,
                    primaryImageVersionId = imageVersionV1,
                    primaryImageUpdatedAt = "2026-04-23T10:00:00Z"
                )
            )
        )
        val remote = FakeCatalogRemote016(bundleV1)
        repository.syncCatalogWithRemote(
            remote,
            RecordingPriceRemote016(configured = false),
            owner
        ).getOrThrow()
        val supplier = repository.findSupplierByName("Remote Supplier V1")!!
        val category = repository.findCategoryByName("Remote Category V1")!!
        val local = repository.findProductByBarcode("044a-dirty")!!
        repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, "Local supplier dirty")
        repository.renameCatalogEntry(CatalogEntityKind.CATEGORY, category.id, "Local category dirty")
        repository.updateProduct(local.copy(productName = "Local dirty edit"))
        val supplierRefAfterEdit = db.supplierRemoteRefDao().getBySupplierId(supplier.id)!!
        val categoryRefAfterEdit = db.categoryRemoteRefDao().getByCategoryId(category.id)!!
        val refAfterEdit = db.productRemoteRefDao().getByProductId(local.id)!!
        assertTrue(supplierRefAfterEdit.localChangeRevision > supplierRefAfterEdit.lastSyncedLocalRevision)
        assertTrue(categoryRefAfterEdit.localChangeRevision > categoryRefAfterEdit.lastSyncedLocalRevision)
        assertTrue(refAfterEdit.localChangeRevision > refAfterEdit.lastSyncedLocalRevision)

        val bundleV2 = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(
                    id = supplierRemoteId,
                    ownerUserId = owner,
                    name = "Remote Supplier V2 overwrite attempt"
                )
            ),
            categories = listOf(
                InventoryCategoryRow(
                    id = categoryRemoteId,
                    ownerUserId = owner,
                    name = "Remote Category V2 overwrite attempt"
                )
            ),
            products = listOf(
                InventoryProductRow(
                    id = productRemoteId,
                    ownerUserId = owner,
                    barcode = "044a-dirty",
                    // Targeted image updates can decode as a partial product row.
                    productName = null,
                    retailPrice = 99.0,
                    supplierId = supplierRemoteId,
                    categoryId = categoryRemoteId,
                    primaryImageVersionId = imageVersionV2,
                    primaryImageUpdatedAt = "2026-04-23T11:00:00Z"
                )
            )
        )
        val remote2 = FakeCatalogRemote016(bundleV2)
        repository.pullCatalogBootstrapFromRemote(
            remote2,
            RecordingPriceRemote016(configured = false),
            CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals("Local supplier dirty", repository.getSupplierById(supplier.id)!!.name)
        assertEquals("Local category dirty", repository.getCategoryById(category.id)!!.name)
        val after = repository.findProductByBarcode("044a-dirty")!!
        assertEquals("Local dirty edit", after.productName)
        assertEquals(10.0, after.retailPrice!!, 0.0001)
        assertEquals(imageVersionV2, after.primaryImageVersionId)
        assertEquals("2026-04-23T11:00:00Z", after.primaryImageUpdatedAt)
    }

    @Test
    fun `044A bootstrap pull skips dirty catalog tombstone inbound`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000456"
        val supplierRemoteId = "00000000-0000-4000-8000-000000000457"
        val categoryRemoteId = "00000000-0000-4000-8000-000000000458"
        val productRemoteId = "00000000-0000-4000-8000-000000000459"
        val activeBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(
                    id = supplierRemoteId,
                    ownerUserId = owner,
                    name = "Remote Supplier Tombstone V1"
                )
            ),
            categories = listOf(
                InventoryCategoryRow(
                    id = categoryRemoteId,
                    ownerUserId = owner,
                    name = "Remote Category Tombstone V1"
                )
            ),
            products = listOf(
                InventoryProductRow(
                    id = productRemoteId,
                    ownerUserId = owner,
                    barcode = "044a-dirty-tombstone",
                    productName = "Remote Tombstone V1",
                    retailPrice = 10.0,
                    supplierId = supplierRemoteId,
                    categoryId = categoryRemoteId
                )
            )
        )
        repository.syncCatalogWithRemote(
            FakeCatalogRemote016(activeBundle),
            RecordingPriceRemote016(configured = false),
            owner
        ).getOrThrow()
        val supplier = repository.findSupplierByName("Remote Supplier Tombstone V1")!!
        val category = repository.findCategoryByName("Remote Category Tombstone V1")!!
        val product = repository.findProductByBarcode("044a-dirty-tombstone")!!
        repository.renameCatalogEntry(CatalogEntityKind.SUPPLIER, supplier.id, "Local supplier survives tombstone")
        repository.renameCatalogEntry(CatalogEntityKind.CATEGORY, category.id, "Local category survives tombstone")
        repository.updateProduct(product.copy(productName = "Local product survives tombstone"))

        val deletedAt = "2026-04-23T12:00:00Z"
        val tombstoneBundle = InventoryCatalogFetchBundle(
            suppliers = listOf(
                InventorySupplierRow(
                    id = supplierRemoteId,
                    ownerUserId = owner,
                    name = "Remote Supplier Tombstone V1",
                    deletedAt = deletedAt
                )
            ),
            categories = listOf(
                InventoryCategoryRow(
                    id = categoryRemoteId,
                    ownerUserId = owner,
                    name = "Remote Category Tombstone V1",
                    deletedAt = deletedAt
                )
            ),
            products = listOf(
                InventoryProductRow(
                    id = productRemoteId,
                    ownerUserId = owner,
                    barcode = "044a-dirty-tombstone",
                    productName = "Remote Tombstone V1",
                    deletedAt = deletedAt
                )
            )
        )

        repository.pullCatalogBootstrapFromRemote(
            FakeCatalogRemote016(tombstoneBundle),
            RecordingPriceRemote016(configured = false),
            CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals("Local supplier survives tombstone", repository.getSupplierById(supplier.id)!!.name)
        assertEquals("Local category survives tombstone", repository.getCategoryById(category.id)!!.name)
        assertEquals(
            "Local product survives tombstone",
            repository.findProductByBarcode("044a-dirty-tombstone")!!.productName
        )
    }

    @Test
    fun `043 product delta push serializes current summary prices instead of stale product cache`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000435"
        repository.addProduct(
            Product(
                barcode = "delta-summary-043",
                productName = "Delta Summary 043",
                purchasePrice = 12.0,
                retailPrice = 18.0
            )
        )
        val product = repository.findProductByBarcode("delta-summary-043")!!
        db.productPriceDao().insert(
            ProductPrice(
                productId = product.id,
                type = "RETAIL",
                price = 19.0,
                effectiveAt = "2099-04-23 10:00:00",
                source = "REMOTE",
                createdAt = "2099-04-23 10:00:00"
            )
        )
        val rawProductCache = db.productDao().getById(product.id)!!
        assertEquals(18.0, rawProductCache.retailPrice!!, 0.0001)

        val remote = FakeCatalogRemote016()
        val summary = repository.pushDirtyCatalogDeltaToRemote(
            remote = remote,
            priceRemote = RecordingPriceRemote016(configured = false),
            ownerUserId = owner,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        assertEquals(1, summary.pushedProducts)
        val pushedRow = remote.upsertedProducts.single().single()
        assertEquals(12.0, pushedRow.purchasePrice!!, 0.0001)
        assertEquals(19.0, pushedRow.retailPrice!!, 0.0001)
    }

    @Test
    fun `043 bootstrap pull applies remote catalog and prices without outbound upserts`() = runTest {
        val owner = "00000000-0000-4000-8000-000000000432"
        val productRemoteId = "00000000-0000-4000-8000-000000000433"
        val priceRemoteId = "00000000-0000-4000-8000-000000000434"
        val remote = FakeCatalogRemote016(
            InventoryCatalogFetchBundle(
                suppliers = emptyList(),
                categories = emptyList(),
                products = listOf(
                    InventoryProductRow(
                        id = productRemoteId,
                        ownerUserId = owner,
                        barcode = "bootstrap-043",
                        productName = "Bootstrap 043",
                        retailPrice = 100.0
                    )
                )
            )
        )
        val priceRemote = RecordingPriceRemote016().apply {
            fetchRows = listOf(
                InventoryProductPriceRow(
                    id = priceRemoteId,
                    ownerUserId = owner,
                    productId = productRemoteId,
                    type = "RETAIL",
                    price = 101.0,
                    effectiveAt = "2026-04-23 10:00:00",
                    source = "REMOTE",
                    createdAt = "2026-04-23 10:00:00"
                )
            )
        }
        val remoteAppliedIds = async { repository.remoteAppliedProductIds.first() }
        runCurrent()

        val summary = repository.pullCatalogBootstrapFromRemote(
            remote = remote,
            priceRemote = priceRemote,
            progressReporter = CatalogSyncProgressReporter { }
        ).getOrThrow()

        val product = repository.findProductByBarcode("bootstrap-043")!!
        val priceSeries = repository.getPriceSeries(product.id, "RETAIL").first()
        assertEquals(1, remote.fetchCount)
        assertEquals(0, remote.productUpsertCallCount)
        assertTrue(priceRemote.upsertBatches.isEmpty())
        assertEquals(1, priceRemote.fetchCount)
        assertEquals(1, summary.pulledProducts)
        assertEquals(1, summary.pulledProductPrices)
        assertEquals(100.0, product.retailPrice!!, 0.0001)
        assertEquals(101.0, priceSeries.single().price, 0.0001)
        assertEquals(setOf(product.id), remoteAppliedIds.await())
    }

    // --- Backup sessioni cloud (task 023) ---

    @Test
    fun `023 pushHistorySessionsToRemote uploads dirty user-visible entry`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        repository.getOrCreateRemoteId(uid)
        val entry = repository.getHistoryEntryByUid(uid)!!
        repository.updateHistoryEntry(entry.copy(supplier = "PushMe"))
        val fake = FakeSessionBackupRemote023()
        val owner = "00000000-0000-4000-8000-0000000000aa"
        val result = repository.pushHistorySessionsToRemote(fake, owner)
        assertTrue(result.isSuccess)
        val summary = result.getOrThrow()
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.skippedAlreadySynced)
        assertEquals(1, fake.upsertedChunks.flatten().size)
        val row = fake.upsertedChunks.single().single()
        assertEquals("PushMe", row.supplier)
        assertEquals(SESSION_PAYLOAD_VERSION, row.payloadVersion)
        assertEquals("test_entry.xlsx", row.displayName)
        assertEquals(listOf(listOf("", "")), row.sessionOverlay.editable)
        assertEquals(listOf(false), row.sessionOverlay.complete)
        assertEquals(owner, row.ownerUserId)
        assertEquals(SyncStatus.SYNCED_SUCCESSFULLY, repository.getHistoryEntryByUid(uid)!!.syncStatus)
    }

    @Test
    fun `023 push skips technical import rows`() = runTest {
        val technical = buildMinimalHistoryEntry("APPLY_IMPORT_audit.xlsx")
        val uid = repository.insertHistoryEntry(technical)
        repository.getOrCreateRemoteId(uid)
        val fake = FakeSessionBackupRemote023()
        val result = repository.pushHistorySessionsToRemote(fake, "00000000-0000-4000-8000-0000000000bb")
        assertTrue(result.isSuccess)
        assertEquals(0, result.getOrThrow().uploaded)
        assertTrue(fake.upsertedChunks.isEmpty())
    }

    @Test
    fun `114 technical import history without remote ref is not user-visible pending work`() = runTest {
        repository.insertHistoryEntry(
            buildMinimalHistoryEntry("APPLY_IMPORT_1774572.xlsx")
        )

        assertTrue(repository.getPendingHistorySessionPushUids().isEmpty())
        assertEquals(0, db.historyEntryDao().countUserVisible())

        val status = repository.getLocalDatabaseStatusSnapshot(ownerUserId = null)

        assertEquals(0, status.historySessions)
        assertEquals(0, status.pendingLocalChanges)
    }

    @Test
    fun `135 task-prefixed history fixture is not user-visible pending work`() = runTest {
        repository.insertHistoryEntry(
            buildMinimalHistoryEntry("TASK135_MATRIX_fixture.xlsx").copy(
                displayName = "TASK135_MATRIX_fixture"
            )
        )

        assertTrue(repository.getPendingHistorySessionPushUids().isEmpty())
        assertEquals(0, db.historyEntryDao().countUserVisible())

        val status = repository.getLocalDatabaseStatusSnapshot(ownerUserId = null)

        assertEquals(0, status.historySessions)
        assertEquals(0, status.pendingLocalChanges)
    }

    @Test
    fun `135 final live history fixture stays user-visible pending work`() = runTest {
        val uid = repository.insertHistoryEntry(
            buildMinimalHistoryEntry("TASK135_HISTORY_FINAL_ANDROID_visible.xlsx").copy(
                displayName = "TASK135_HISTORY_FINAL_ANDROID_visible"
            )
        )

        assertEquals(listOf(uid), repository.getPendingHistorySessionPushUids())
        assertEquals(1, db.historyEntryDao().countUserVisible())

        val status = repository.getLocalDatabaseStatusSnapshot(ownerUserId = null)

        assertEquals(1, status.historySessions)
        assertEquals(1, status.pendingLocalChanges)
    }

    @Test
    fun `023 precise push skips already synced sessions`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        repository.getOrCreateRemoteId(uid)
        val entry = repository.getHistoryEntryByUid(uid)!!
        repository.updateHistoryEntry(entry.copy(supplier = "Once"))
        val fake = FakeSessionBackupRemote023()
        val owner = "00000000-0000-4000-8000-0000000000cc"
        assertEquals(1, repository.pushHistorySessionsToRemote(fake, owner).getOrThrow().uploaded)
        val second = repository.pushHistorySessionsToRemote(fake, owner, setOf(uid)).getOrThrow()
        assertEquals(0, second.uploaded)
        assertEquals(1, second.skippedAlreadySynced)
    }

    @Test
    fun `110 full reconciliation reuploads clean session with stable remote id`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("stale_clean.xlsx"))
        val remoteId = repository.getOrCreateRemoteId(uid)
        val entry = repository.getHistoryEntryByUid(uid)!!
        repository.updateHistoryEntry(entry.copy(supplier = "CleanButRemoteMissing"))
        val owner = "00000000-0000-4000-8000-000000000110"

        val firstFake = FakeSessionBackupRemote023()
        assertEquals(1, repository.pushHistorySessionsToRemote(firstFake, owner).getOrThrow().uploaded)
        assertFalse(repository.getPendingHistorySessionPushUids().contains(uid))

        val repairFake = FakeSessionBackupRemote023()
        val repair = repository.pushHistorySessionsToRemote(repairFake, owner).getOrThrow()

        assertEquals(1, repair.uploaded)
        assertEquals(remoteId, repairFake.upsertedChunks.single().single().remoteId)
        assertEquals("CleanButRemoteMissing", repairFake.upsertedChunks.single().single().supplier)
    }

    @Test
    fun `110 push uploads deleted history session tombstone`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("delete_me.xlsx"))
        val remoteId = repository.getOrCreateRemoteId(uid)
        val entry = repository.getHistoryEntryByUid(uid)!!
        repository.pushHistorySessionsToRemote(FakeSessionBackupRemote023(), "00000000-0000-4000-8000-000000000110")

        repository.deleteHistoryEntry(entry)
        val fake = FakeSessionBackupRemote023()
        val summary = repository.pushHistorySessionsToRemote(
            fake,
            "00000000-0000-4000-8000-000000000110",
            setOf(uid)
        ).getOrThrow()

        assertEquals(1, summary.uploaded)
        val row = fake.upsertedChunks.single().single()
        assertEquals(remoteId, row.remoteId)
        assertNotNull(row.deletedAt)
        assertFalse(repository.getPendingHistorySessionPushUids().contains(uid))
        assertEquals(0, db.historyEntryDao().countUserVisible())
    }

    @Test
    fun `040 push blocks overlay above soft cap and keeps session pending`() = runTest {
        val tooLargeCell = "x".repeat(SESSION_OVERLAY_MAX_BYTES + 1)
        val uid = repository.insertHistoryEntry(
            buildMinimalHistoryEntry("large_overlay.xlsx").copy(
                editable = listOf(listOf(tooLargeCell, "")),
                complete = listOf(false)
            )
        )
        val fake = FakeSessionBackupRemote023()

        val result = repository
            .pushHistorySessionsToRemote(fake, "00000000-0000-4000-8000-000000000040")
            .getOrThrow()

        assertEquals(0, result.uploaded)
        assertTrue(fake.upsertedChunks.isEmpty())
        val ref = db.historyEntryRemoteRefDao().getByHistoryEntryUid(uid)
        assertNotNull(ref)
        assertNull(ref!!.lastRemoteAppliedAt)
    }

    @Test
    fun `040 push blocks invalid overlay shape and keeps session pending`() = runTest {
        val uid = repository.insertHistoryEntry(
            buildMinimalHistoryEntry("invalid_overlay.xlsx").copy(
                data = listOf(
                    listOf("barcode", "purchasePrice", "quantity"),
                    listOf("AAA", "10", "3")
                ),
                editable = listOf(listOf("", "")),
                complete = listOf(false)
            )
        )
        val fake = FakeSessionBackupRemote023()

        val result = repository
            .pushHistorySessionsToRemote(fake, "00000000-0000-4000-8000-000000000041")
            .getOrThrow()

        assertEquals(0, result.uploaded)
        assertTrue(fake.upsertedChunks.isEmpty())
        assertTrue(repository.getPendingHistorySessionPushUids().contains(uid))
        val ref = db.historyEntryRemoteRefDao().getByHistoryEntryUid(uid)
        assertNotNull(ref)
        assertNull(ref!!.lastRemoteAppliedAt)
    }

    @Test
    fun `040 push skips invalid overlay while uploading valid session in same batch`() = runTest {
        val invalidUid = repository.insertHistoryEntry(
            buildMinimalHistoryEntry("invalid_overlay_batch.xlsx").copy(
                data = listOf(
                    listOf("barcode", "purchasePrice", "quantity"),
                    listOf("AAA", "10", "3")
                ),
                editable = listOf(listOf("", "")),
                complete = listOf(false)
            )
        )
        val validUid = repository.insertHistoryEntry(
            buildMinimalHistoryEntry("valid_overlay_batch.xlsx").copy(
                supplier = "Pushable"
            )
        )
        val fake = FakeSessionBackupRemote023()

        val result = repository
            .pushHistorySessionsToRemote(
                fake,
                "00000000-0000-4000-8000-000000000042",
                setOf(invalidUid, validUid)
            )
            .getOrThrow()

        assertEquals(1, result.uploaded)
        val pushed = fake.upsertedChunks.single().single()
        assertEquals("valid_overlay_batch.xlsx", pushed.displayName)
        assertTrue(repository.getPendingHistorySessionPushUids().contains(invalidUid))
        assertFalse(repository.getPendingHistorySessionPushUids().contains(validUid))
        val invalidRef = db.historyEntryRemoteRefDao().getByHistoryEntryUid(invalidUid)
        val validRef = db.historyEntryRemoteRefDao().getByHistoryEntryUid(validUid)
        assertNotNull(invalidRef)
        assertNotNull(validRef)
        assertNull(invalidRef!!.lastRemoteAppliedAt)
        assertNotNull(validRef!!.lastRemoteAppliedAt)
    }

    @Test
    fun `040 failed session push keeps entry pending for retry`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("pinmark.xlsx"))
        val fake = FakeSessionBackupRemote023().apply {
            failNextUpsert = IllegalStateException("permission denied for table shared_sheet_sessions")
        }

        val result = repository.pushHistorySessionsToRemote(
            fake,
            "00000000-0000-4000-8000-000000000040"
        )

        assertTrue(result.isFailure)
        assertTrue(repository.getPendingHistorySessionPushUids().contains(uid))
        val ref = db.historyEntryRemoteRefDao().getByHistoryEntryUid(uid)
        assertNotNull(ref)
        assertNull(ref!!.lastRemoteAppliedAt)
    }

    @Test
    fun `023 pushHistorySessionsToRemote chunks upserts`() = runTest {
        val fake = FakeSessionBackupRemote023()
        val owner = "00000000-0000-4000-8000-00000000dd01"
        repeat(81) { i ->
            val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry("chunk_$i.xlsx"))
            repository.getOrCreateRemoteId(uid)
            val e = repository.getHistoryEntryByUid(uid)!!
            repository.updateHistoryEntry(e.copy(supplier = "S$i"))
        }
        val result = repository.pushHistorySessionsToRemote(fake, owner).getOrThrow()
        assertEquals(81, result.uploaded)
        assertEquals(2, fake.upsertedChunks.size)
        assertEquals(80, fake.upsertedChunks[0].size)
        assertEquals(1, fake.upsertedChunks[1].size)
    }

    @Test
    fun `023 push keeps newer local edit dirty when it happens during upload`() = runTest {
        val uid = repository.insertHistoryEntry(buildMinimalHistoryEntry())
        repository.getOrCreateRemoteId(uid)
        repository.updateHistoryEntry(repository.getHistoryEntryByUid(uid)!!.copy(supplier = "First"))

        val fake = FakeSessionBackupRemote023(
            onUpsert = {
                val liveEntry = repository.getHistoryEntryByUid(uid)!!
                repository.updateHistoryEntry(liveEntry.copy(supplier = "Second"))
            }
        )
        val owner = "00000000-0000-4000-8000-0000000000ef"

        val first = repository.pushHistorySessionsToRemote(fake, owner).getOrThrow()

        assertEquals(1, first.uploaded)
        val dirtyRef = db.historyEntryRemoteRefDao().getByHistoryEntryUid(uid)!!
        assertTrue(dirtyRef.localChangeRevision > dirtyRef.lastSyncedLocalRevision)

        val secondFake = FakeSessionBackupRemote023()
        val second = repository.pushHistorySessionsToRemote(secondFake, owner).getOrThrow()

        assertEquals(1, second.uploaded)
        assertEquals("Second", secondFake.upsertedChunks.single().single().supplier)
        val syncedRef = db.historyEntryRemoteRefDao().getByHistoryEntryUid(uid)!!
        assertEquals(syncedRef.localChangeRevision, syncedRef.lastSyncedLocalRevision)
    }

    @Test
    fun `023 bootstrapHistorySessionsFromRemote applies remote records`() = runTest {
        val rid1 = java.util.UUID.randomUUID().toString()
        val rid2 = java.util.UUID.randomUUID().toString()
        val fake = FakeSessionBackupRemote023(
            records = listOf(
                SharedSheetSessionRecord(
                    remoteId = rid1,
                    payloadVersion = 1,
                    timestamp = "2026-04-01 10:00:00",
                    supplier = "S1",
                    category = "C1",
                    isManualEntry = true,
                    data = listOf(listOf("h"))
                ),
                SharedSheetSessionRecord(
                    remoteId = rid2,
                    payloadVersion = 1,
                    timestamp = "2026-04-02 10:00:00",
                    supplier = "S2",
                    category = "C2",
                    isManualEntry = false,
                    data = listOf(listOf("h"))
                )
            )
        )
        val batch = repository.bootstrapHistorySessionsFromRemote(fake).getOrThrow()
        assertEquals(2, batch.inserted)
        val ref1 = db.historyEntryRemoteRefDao().getByRemoteId(rid1)
        val ref2 = db.historyEntryRemoteRefDao().getByRemoteId(rid2)
        assertNotNull(ref1)
        assertNotNull(ref2)
        assertEquals(SyncStatus.SYNCED_SUCCESSFULLY, repository.getHistoryEntryByUid(ref1!!.historyEntryUid)!!.syncStatus)
        assertEquals(SyncStatus.SYNCED_SUCCESSFULLY, repository.getHistoryEntryByUid(ref2!!.historyEntryUid)!!.syncStatus)
    }

    @Test
    fun `023 bootstrap twice skips identical payloads`() = runTest {
        val rid = java.util.UUID.randomUUID().toString()
        val rec = SharedSheetSessionRecord(
            remoteId = rid,
            payloadVersion = 1,
            timestamp = "2026-04-01 10:00:00",
            supplier = "S",
            category = "C",
            isManualEntry = true,
            data = listOf(listOf("x"))
        )
        val fake = FakeSessionBackupRemote023(records = listOf(rec))
        repository.bootstrapHistorySessionsFromRemote(fake).getOrThrow()
        val second = repository.bootstrapHistorySessionsFromRemote(fake).getOrThrow()
        assertEquals(1, second.skipped)
    }
}

internal fun guardedV6Events(
    shop: String,
    tracker: Task126BusinessDataScopeRuntimeGuard = Task126UnmanagedBusinessDataScopeRuntimeGuard,
    active: Boolean = true,
    invoke: suspend (String, JsonObject) -> Result<SyncEventRemoteRow>
): DeviceGuardedSyncEventRemoteDataSource {
    val device = object : ShopDeviceRegistrationRemote {
        override val isConfigured = true
        override suspend fun registerCurrentOwnerDevice(reason: String): Result<ShopDeviceRegistrationResult> = error("registration is not part of this writer")
        override suspend fun currentOwnerDeviceStatus(reason: String): Result<ShopDeviceAuthorizationSnapshot> = error("shop status is required")
        override suspend fun shopDeviceStatusForShop(shopId: String, reason: String): Result<ShopDeviceAuthorizationSnapshot> {
            assertEquals(shop, shopId)
            return Result.success(ShopDeviceAuthorizationSnapshot(
                status = if (active) "active" else "revoked", code = if (active) "success" else "revoked",
                canWrite = active, serverTime = null, lastSeenAt = null,
                reasonCode = if (active) "active" else "revoked", recommendedAction = if (active) "allow" else "contact_shop_admin",
                checkedAtMs = System.currentTimeMillis()))
        }
    }
    return DeviceGuardedSyncEventRemoteDataSource(SupabaseSyncEventRemoteDataSource(invokeRpc = invoke),
        ShopDeviceAuthorizationRepository(device, businessDataScopeRuntimeGuard = tracker))
}

// Independent oracle from deployed helper body SHA7d274b09 (not the Android normalizer).
internal fun deployedV6MetadataIsRedacted(metadata: JsonObject): Boolean {
    if (metadata.toString().toByteArray().size > 4096) return false
    return metadata.all { (key, raw) ->
        val value = raw as? JsonPrimitive ?: return@all false
        fun oneOf(vararg allowed: String) = value.isString && value.content in allowed
        when (key) {
            "actor_kind" -> oneOf("personal_account", "platform_admin")
            "atomic_rpc", "atomic_trigger", "retention_floor" -> !value.isString && value.booleanOrNull != null
            "catalog_scope" -> oneOf("shop_scoped", "legacy_owner_bridge", "authorized_shop_plus_legacy")
            "chunk_count", "chunk_index", "chunked_from_count", "price_count", "product_count", "uploaded_count" ->
                !value.isString && Regex("^[0-9]{1,6}$").matches(value.content) && value.intOrNull?.let { it in 0..100000 } == true
            "entity_type" -> oneOf("supplier", "category", "product", "product_price", "history_session")
            "operation" -> oneOf("bulk_import", "insert", "update", "tombstone", "hard_delete", "image_finalize", "image_remove")
            "payload_version" -> !value.isString && value.content.toBigDecimalOrNull()?.compareTo(java.math.BigDecimal.ONE) == 0
            "retained_through_id" -> value.isString && Regex("^(0|[1-9][0-9]{0,18})$").matches(value.content) && value.longOrNull != null
            "producer_epoch" -> oneOf("database-atomic-complete-entity-ids-v1")
            "source" -> oneOf("admin_web", "android", "database_atomic", "ios", "pos_catalog_import_sync", "product_image_api", "supplier_excel")
            "status" -> oneOf("accepted", "duplicate", "noop", "success")
            else -> false
        }
    }
}

private fun v6BadRequest(): ClientRequestException {
    val response = mockk<HttpResponse>()
    val call = mockk<HttpClientCall>()
    val request = mockk<HttpRequest>()
    every { response.status } returns HttpStatusCode.BadRequest
    every { response.headers } returns io.ktor.http.Headers.Empty
    every { response.call } returns call
    every { call.request } returns request
    every { request.url } returns Url("https://example.test")
    every { request.method } returns HttpMethod.Post
    return ClientRequestException(response, "shop-scoped sync event cannot include a legacy store id")
}

private fun v6AcceptedWireRow(owner: String, payload: JsonObject): SyncEventRemoteRow {
    val params = Json.decodeFromJsonElement<SyncEventRecordRpcParams>(payload)
    return SyncEventRemoteRow(id = 801L, ownerUserId = owner, shopId = params.shopId, storeId = params.storeId,
        domain = params.domain, eventType = params.eventType, source = params.source,
        sourceDeviceId = params.sourceDeviceId, batchId = params.batchId, clientEventId = params.clientEventId,
        changedCount = params.changedCount, entityIds = params.entityIds, createdAt = "2026-10-08T00:00:00Z", metadata = params.metadata)
}

/** Exact PostgreSQL flat UUID-array JSONB text separators; called only after shape validation. */
private fun deployedV6EntityJsonbTextSize(ids: JsonObject): Int = ids.entries.joinToString(
    separator=", ", prefix="{", postfix="}"
) { (key,value) ->
    "${JsonPrimitive(key)}: ${(value as JsonArray).joinToString(separator=", ",prefix="[",postfix="]") { it.toString() }}"
}.toByteArray(Charsets.UTF_8).size

/** Source-bound deployed entity completeness contract; remote row scope/state is asserted separately. */
internal fun deployedV6EntityEnvelopeIsComplete(payload: JsonObject): Boolean {
    val params = Json.decodeFromJsonElement<SyncEventRecordRpcParams>(payload)
    val allowed = when (params.domain) {
        SyncEventDomains.CATALOG -> setOf("supplier_ids","category_ids","product_ids")
        SyncEventDomains.PRICES -> setOf("price_ids","product_ids")
        SyncEventDomains.HISTORY -> setOf("session_ids")
        else -> return false
    }
    val limit = if (params.domain==SyncEventDomains.HISTORY) 25 else 250
    if (params.changedCount !in 0..limit) return false
    val ids = payload["p_entity_ids"] as? JsonObject ?: return params.changedCount==0
    val uuid = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    if (ids.keys.any { it !in allowed }) return false
    val arrays = ids.mapValues { (_,value) -> value as? JsonArray ?: return false }
    if (arrays.values.any { values -> values.size>limit || values.any {
            it !is JsonPrimitive || !it.isString || !uuid.matches(it.content)
        } || values.map { it.jsonPrimitive.content.lowercase() }.distinct().size!=values.size }) return false
    if (deployedV6EntityJsonbTextSize(ids)>16_384) return false
    val primary = when(params.domain) {
        SyncEventDomains.PRICES -> arrays["price_ids"]?.size ?: 0
        SyncEventDomains.HISTORY -> arrays["session_ids"]?.size ?: 0
        else -> arrays.values.sumOf { it.size }
    }
    val parents = arrays["product_ids"]?.size ?: 0
    return primary==params.changedCount && (params.domain!=SyncEventDomains.PRICES ||
        if (primary==0) parents==0 else parents in 1..primary)
}

internal fun deployedV6ShopEventContract(owner: String, payload: JsonObject): Result<SyncEventRemoteRow> {
    val params = Json.decodeFromJsonElement<SyncEventRecordRpcParams>(payload)
    if ((params.shopId != null && params.storeId != null) || !deployedV6MetadataIsRedacted(params.metadata) ||
        !deployedV6EntityEnvelopeIsComplete(payload) ||
        (params.domain==SyncEventDomains.PRICES && params.eventType!=SyncEventTypes.PRICES_CHANGED)) {
        return Result.failure(v6BadRequest())
    }
    return Result.success(SyncEventRemoteRow(
        id = 801L, ownerUserId = owner, shopId = params.shopId, storeId = params.storeId,
        domain = params.domain, eventType = params.eventType, source = params.source,
        sourceDeviceId = params.sourceDeviceId, batchId = params.batchId,
        clientEventId = params.clientEventId, changedCount = params.changedCount,
        entityIds = params.entityIds, createdAt = "2026-10-08T00:00:00Z", metadata = params.metadata
    ))
}

private fun testSyncEventOutboxEntry(
    ownerUserId: String,
    clientEventId: String,
    createdAtMs: Long,
    attemptCount: Int,
    domain: String = SyncEventDomains.CATALOG,
    eventType: String = SyncEventTypes.CATALOG_CHANGED,
    ids: SyncEventEntityIds = SyncEventEntityIds(
        productIds = listOf("00000000-0000-4000-8000-000000000700")
    ),
    storeScope: String = "",
    lastErrorType: String? = null,
    changedCount: Int = ids.totalIds
): SyncEventOutboxEntry {
    val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    return SyncEventOutboxEntry(
        ownerUserId = ownerUserId,
        storeScope = storeScope,
        domain = domain,
        eventType = eventType,
        source = "android",
        sourceDeviceId = "test-device",
        batchId = "test-batch",
        clientEventId = clientEventId,
        changedCount = changedCount,
        entityIdsJson = json.encodeToString(SyncEventEntityIds.serializer(), ids),
        metadataJson = "{}",
        createdAtMs = createdAtMs,
        attemptCount = attemptCount,
        lastAttemptAtMs = if (attemptCount > 0) createdAtMs else null,
        lastErrorType = lastErrorType
    )
}

private class FakeSessionBackupRemote023(
    val records: List<SharedSheetSessionRecord> = emptyList(),
    private val onUpsert: (suspend (List<SharedSheetSessionUpsertRow>) -> Unit)? = null
) : SessionBackupRemoteDataSource {
    override val isConfigured = true
    val upsertedChunks = mutableListOf<List<SharedSheetSessionUpsertRow>>()
    var failNextUpsert: Throwable? = null
    override suspend fun fetchAllSessionsForOwner(): Result<List<SharedSheetSessionRecord>> =
        Result.success(records)
    override suspend fun fetchSessionsByRemoteIds(remoteIds: Set<String>): Result<List<SharedSheetSessionRecord>> =
        Result.success(records.filter { it.remoteId in remoteIds })
    override suspend fun upsertSessions(rows: List<SharedSheetSessionUpsertRow>): Result<Unit> {
        upsertedChunks.add(rows)
        onUpsert?.invoke(rows)
        failNextUpsert?.let { t ->
            failNextUpsert = null
            return Result.failure(t)
        }
        return Result.success(Unit)
    }
}

private class FakeCatalogRemote016(
    private val bundle: InventoryCatalogFetchBundle = InventoryCatalogFetchBundle(
        emptyList(),
        emptyList(),
        emptyList()
    )
) : CatalogRemoteDataSource {
    override val isConfigured get() = true
    val supplierTombstones = mutableListOf<CatalogTombstonePatch>()
    val categoryTombstones = mutableListOf<CatalogTombstonePatch>()
    val productTombstones = mutableListOf<CatalogTombstonePatch>()
    val upsertedSuppliers = mutableListOf<List<InventorySupplierRow>>()
    val upsertedCategories = mutableListOf<List<InventoryCategoryRow>>()
    val upsertedProducts = mutableListOf<List<InventoryProductRow>>()
    val patchedProducts = mutableListOf<FakeProductPatchCall>()
    val productUpsertAttemptSizes = mutableListOf<Int>()
    var fetchCount = 0
    var targetedFetchCount = 0
    val targetedSupplierIds = mutableListOf<Set<String>>()
    val targetedCategoryIds = mutableListOf<Set<String>>()
    val targetedProductIds = mutableListOf<Set<String>>()
    var supplierUpsertCallCount = 0
    var categoryUpsertCallCount = 0
    var productUpsertCallCount = 0
    var failNextFetch: Throwable? = null
    var failNextSupplierUpsert: Throwable? = null
    var failNextCategoryUpsert: Throwable? = null
    var failNextProductUpsert: Throwable? = null
    var productUpsertFailure: ((rows: List<InventoryProductRow>, call: Int) -> Throwable?)? = null
    var failNextSupplierTombstone: Throwable? = null
    private fun currentBundle(): InventoryCatalogFetchBundle {
        val suppliers = bundle.suppliers.associateBy { it.id }.toMutableMap()
        val categories = bundle.categories.associateBy { it.id }.toMutableMap()
        val products = bundle.products.associateBy { it.id }.toMutableMap()
        upsertedSuppliers.flatten().forEach { suppliers[it.id] = it }
        upsertedCategories.flatten().forEach { categories[it.id] = it }
        upsertedProducts.flatten().forEach { products[it.id] = it }
        patchedProducts.forEach { call ->
            products[call.id] = (products[call.id] ?: InventoryProductRow(
                id = call.id,
                ownerUserId = call.ownerUserId,
                barcode = call.patch.barcode ?: "<patched>"
            )).applyPatch(call)
        }
        supplierTombstones.forEach { patch ->
            suppliers[patch.id] = suppliers[patch.id]?.copy(
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            ) ?: InventorySupplierRow(
                id = patch.id,
                ownerUserId = patch.ownerUserId,
                name = "<deleted>",
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            )
        }
        categoryTombstones.forEach { patch ->
            categories[patch.id] = categories[patch.id]?.copy(
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            ) ?: InventoryCategoryRow(
                id = patch.id,
                ownerUserId = patch.ownerUserId,
                name = "<deleted>",
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            )
        }
        productTombstones.forEach { patch ->
            products[patch.id] = products[patch.id]?.copy(
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            ) ?: InventoryProductRow(
                id = patch.id,
                ownerUserId = patch.ownerUserId,
                barcode = "<deleted>",
                updatedAt = patch.updatedAt,
                deletedAt = patch.deletedAt
            )
        }
        return InventoryCatalogFetchBundle(
            suppliers = suppliers.values.toList(),
            categories = categories.values.toList(),
            products = products.values.toList(),
            isCompleteSnapshot = bundle.isCompleteSnapshot
        )
    }
    override suspend fun upsertSuppliers(rows: List<InventorySupplierRow>): Result<Unit> {
        supplierUpsertCallCount++
        failNextSupplierUpsert?.let { t ->
            failNextSupplierUpsert = null
            return Result.failure(t)
        }
        upsertedSuppliers.add(rows)
        return Result.success(Unit)
    }
    override suspend fun upsertCategories(rows: List<InventoryCategoryRow>): Result<Unit> {
        categoryUpsertCallCount++
        failNextCategoryUpsert?.let { t ->
            failNextCategoryUpsert = null
            return Result.failure(t)
        }
        upsertedCategories.add(rows)
        return Result.success(Unit)
    }
    override suspend fun upsertProducts(rows: List<InventoryProductRow>): Result<Unit> {
        productUpsertCallCount++
        productUpsertAttemptSizes += rows.size
        failNextProductUpsert?.let { t ->
            failNextProductUpsert = null
            return Result.failure(t)
        }
        productUpsertFailure?.invoke(rows, productUpsertCallCount)?.let { t ->
            return Result.failure(t)
        }
        upsertedProducts.add(rows)
        return Result.success(Unit)
    }
    override suspend fun patchProduct(id: String, ownerUserId: String, patch: InventoryProductPatch): Result<Unit> {
        patchedProducts.add(FakeProductPatchCall(id, ownerUserId, patch))
        return Result.success(Unit)
    }
    override suspend fun fetchCatalog(): Result<InventoryCatalogFetchBundle> {
        fetchCount++
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        return Result.success(currentBundle())
    }
    override suspend fun fetchCatalogByIds(
        supplierIds: Set<String>,
        categoryIds: Set<String>,
        productIds: Set<String>
    ): Result<InventoryCatalogFetchBundle> {
        targetedFetchCount++
        targetedSupplierIds.add(supplierIds)
        targetedCategoryIds.add(categoryIds)
        targetedProductIds.add(productIds)
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        val current = currentBundle()
        return Result.success(
            InventoryCatalogFetchBundle(
                suppliers = current.suppliers.filter { it.id in supplierIds },
                categories = current.categories.filter { it.id in categoryIds },
                products = current.products.filter { it.id in productIds },
                isCompleteSnapshot = false
            )
        )
    }
    override suspend fun markSupplierTombstoned(patch: CatalogTombstonePatch): Result<Unit> {
        failNextSupplierTombstone?.let { t ->
            failNextSupplierTombstone = null
            return Result.failure(t)
        }
        supplierTombstones.add(patch)
        return Result.success(Unit)
    }
    override suspend fun markCategoryTombstoned(patch: CatalogTombstonePatch): Result<Unit> {
        categoryTombstones.add(patch)
        return Result.success(Unit)
    }
    override suspend fun markProductTombstoned(patch: CatalogTombstonePatch): Result<Unit> {
        productTombstones.add(patch)
        return Result.success(Unit)
    }
}

private data class FakeProductPatchCall(
    val id: String,
    val ownerUserId: String,
    val patch: InventoryProductPatch
)

private fun InventoryProductRow.applyPatch(call: FakeProductPatchCall): InventoryProductRow {
    val patch = call.patch
    return copy(
        barcode = if (patch.includes("barcode")) patch.barcode ?: barcode else barcode,
        itemNumber = if (patch.includes("itemnumber")) patch.itemNumber else itemNumber,
        productName = if (patch.includes("productname")) patch.productName else productName,
        secondProductName = if (patch.includes("secondproductname")) patch.secondProductName else secondProductName,
        purchasePrice = if (patch.includes("purchaseprice")) patch.purchasePrice else purchasePrice,
        retailPrice = if (patch.includes("retailprice")) patch.retailPrice else retailPrice,
        supplierId = if (patch.includes("supplier")) patch.supplierId else supplierId,
        categoryId = if (patch.includes("category")) patch.categoryId else categoryId,
        stockQuantity = if (patch.includes("stockquantity")) patch.stockQuantity else stockQuantity,
        deletedAt = if (patch.includes("tombstone")) patch.deletedAt else deletedAt
    )
}

private class FakePostgrestUniqueViolation : RuntimeException(
    "httpStatus=409 postgrestCode=23505 duplicate key value violates unique constraint"
)

private class FakePostgrestForeignKeyViolation : RuntimeException(
    "httpStatus=409 postgrestCode=23503 insert or update violates foreign key constraint"
)

private class RecordingPriceRemote016(
    private val configured: Boolean = true
) : ProductPriceRemoteDataSource {
    val upsertBatches = mutableListOf<List<InventoryProductPriceRow>>()
    var fetchRows: List<InventoryProductPriceRow> = emptyList()
    var fetchCount = 0
    var pageFetchCount = 0
    val pageAfterIds = mutableListOf<String?>()
    var targetedFetchCount = 0
    val targetedPriceIds = mutableListOf<Set<String>>()
    var targetedFetchByProductCount = 0
    val targetedProductIds = mutableListOf<Set<String>>()
    var failIfCalled = false
    var failNextFetch: Throwable? = null
    var failNextUpsert: Throwable? = null
    var allowedProductIdsProvider: (() -> Set<String>)? = null
    override val isConfigured get() = configured
    override suspend fun upsertProductPrices(rows: List<InventoryProductPriceRow>): Result<Unit> {
        if (failIfCalled) error("ProductPriceRemoteDataSource should not be called")
        failNextUpsert?.let { t ->
            failNextUpsert = null
            return Result.failure(t)
        }
        allowedProductIdsProvider?.invoke()?.let { allowed ->
            if (rows.any { it.productId !in allowed }) {
                return Result.failure(FakePostgrestForeignKeyViolation())
            }
        }
        upsertBatches.add(rows)
        return Result.success(Unit)
    }
    override suspend fun fetchProductPrices(): Result<List<InventoryProductPriceRow>> {
        if (failIfCalled) error("ProductPriceRemoteDataSource should not be called")
        fetchCount++
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        return Result.success(fetchRows)
    }
    override suspend fun fetchProductPricesPage(afterId: String?, limit: Long): Result<List<InventoryProductPriceRow>> {
        if (failIfCalled) error("ProductPriceRemoteDataSource should not be called")
        pageFetchCount++
        pageAfterIds.add(afterId)
        if (afterId == null) fetchCount++
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        return Result.success(
            fetchRows.asSequence()
                .sortedBy { it.id }
                .filter { afterId == null || it.id > afterId }
                .take(limit.coerceAtLeast(1L).toInt())
                .toList()
        )
    }
    override suspend fun fetchProductPricesByIds(remoteIds: Set<String>): Result<List<InventoryProductPriceRow>> {
        if (failIfCalled) error("ProductPriceRemoteDataSource should not be called")
        targetedFetchCount++
        targetedPriceIds.add(remoteIds)
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        return Result.success(fetchRows.filter { it.id in remoteIds })
    }
    override suspend fun fetchProductPricesByProductIds(productRemoteIds: Set<String>): Result<List<InventoryProductPriceRow>> {
        if (failIfCalled) error("ProductPriceRemoteDataSource should not be called")
        targetedFetchByProductCount++
        targetedProductIds.add(productRemoteIds)
        failNextFetch?.let { t ->
            failNextFetch = null
            return Result.failure(t)
        }
        return Result.success(fetchRows.filter { it.productId in productRemoteIds })
    }
}

private class FakeSyncEventRemote(
    private val capabilities: SyncEventRemoteCapabilities = SyncEventRemoteCapabilities(
        syncEventsAvailable = true,
        recordSyncEventAvailable = true,
        realtimeSyncEventsAvailable = true
    )
) : SyncEventRemoteDataSource {
    override val isConfigured: Boolean get() = true
    val recordedParams = mutableListOf<SyncEventRecordRpcParams>()
    val allRecordAttempts = mutableListOf<SyncEventRecordRpcParams>()
    val commitThenLoseAckDomains = mutableSetOf<String>()
    val emittedRows = mutableListOf<SyncEventRemoteRow>()
    val externalEvents = mutableListOf<SyncEventRemoteRow>()
    val failRecordForDomains = mutableSetOf<String>()
    val alwaysFailRecordForDomains = mutableSetOf<String>()
    var fetchCalls = 0
        private set
    var capabilityFailure: Throwable? = null
    private var authenticatedOwnerUserId: String = "00000000-0000-4000-8000-000000000000"
    private var nextId = 1L

    override suspend fun checkCapabilities(ownerUserId: String): Result<SyncEventRemoteCapabilities> {
        authenticatedOwnerUserId = ownerUserId
        return capabilityFailure?.let { Result.failure(it) } ?: Result.success(capabilities)
    }

    override suspend fun recordSyncEvent(params: SyncEventRecordRpcParams): Result<SyncEventRemoteRow> {
        allRecordAttempts += params
        if (!capabilities.recordSyncEventAvailable) {
            return Result.failure(IOException("record_sync_event unavailable"))
        }
        if (params.domain in alwaysFailRecordForDomains) {
            return Result.failure(IOException("record_sync_event failed for ${params.domain}"))
        }
        if (failRecordForDomains.remove(params.domain)) {
            return Result.failure(IOException("record_sync_event failed for ${params.domain}"))
        }
        val existing = emittedRows.firstOrNull { it.clientEventId == params.clientEventId }
        if (existing != null) {
            val committed = recordedParams.first { it.clientEventId == params.clientEventId }
            if (committed != params) return Result.failure(IOException("sync_event_client_event_id_conflict"))
            return Result.success(existing)
        }
        recordedParams += params
        val row = SyncEventRemoteRow(
            id = nextId++,
            ownerUserId = authenticatedOwnerUserId,
            shopId = params.shopId,
            storeId = params.storeId,
            domain = params.domain,
            eventType = params.eventType,
            source = params.source,
            sourceDeviceId = params.sourceDeviceId,
            batchId = params.batchId,
            clientEventId = params.clientEventId,
            changedCount = params.changedCount,
            entityIds = params.entityIds,
            createdAt = "2026-04-24T10:00:00Z"
        )
        emittedRows += row
        if (commitThenLoseAckDomains.remove(params.domain)) return Result.failure(IOException("fixture lost ACK after COMMIT"))
        return Result.success(row)
    }

    override suspend fun fetchSyncEventsAfter(
        ownerUserId: String,
        storeId: String?,
        afterId: Long,
        limit: Long
    ): Result<List<SyncEventRemoteRow>> {
        fetchCalls++
        return Result.success(
            (externalEvents + emittedRows)
                .filter { it.id > afterId }
                .sortedBy { it.id }
                .take(limit.toInt())
        )
    }
}

private class FakeShopSyncReadRemote : ShopSyncReadRemoteDataSource {
    override val isConfigured: Boolean = true
    val eventRows = mutableListOf<SyncEventRemoteRow>()
    val targetedHistoryRows = mutableListOf<SharedSheetSessionRecord>()
    val targetedRequests = mutableListOf<Pair<ShopSyncRowDomain, List<String>>>()
    val eventContexts = mutableListOf<ShopSyncRpcContext>()
    private val targetedResponses = mutableMapOf<ShopSyncRowDomain, java.util.ArrayDeque<ShopSyncRows>>()
    var beforeTargetedRequest: (suspend (ShopSyncRowDomain, List<String>) -> Unit)? = null
    var checkpointFixture: ShopSyncRecoveryCheckpoint? = null
    var eventCalls = 0
        private set

    fun enqueueTargetedResponse(domain: ShopSyncRowDomain, rows: ShopSyncRows) {
        targetedResponses.getOrPut(domain) { java.util.ArrayDeque() }.addLast(rows)
    }

    override suspend fun checkpoint(
        context: ShopSyncRpcContext
    ): Result<ShopSyncRecoveryCheckpoint> = Result.success(checkpointFor(context))

    override suspend fun convergenceMarker(
        context: ShopSyncRpcContext
    ): Result<ShopSyncConvergenceMarker> {
        val checkpoint = checkpointFor(context).copy(
            syncEvents = checkpointFor(context).syncEvents.copy(
                maxId = context.verifiedBaselineId,
                verifiedBaselineId = context.verifiedBaselineId
            )
        )
        return Result.success(
            ShopSyncConvergenceMarker(
                schemaVersion = "shop-sync-convergence-marker-v1",
                status = "ready",
                shopId = context.shopId,
                scope = checkpoint.scope,
                syncEvents = checkpoint.syncEvents,
                catalog = checkpoint.catalog,
                prices = checkpoint.prices,
                history = checkpoint.history,
                images = checkpoint.images,
                integrity = ShopSyncMarkerIntegrity(0),
                // A no-work marker is valid only when it self-verifies the
                // exact digest of the activated baseline at this watermark.
                checkpointDigest = checkpoint.checkpointDigest,
                serverNoWorkEligible = true,
                markerDigest = "d".repeat(64)
            )
        )
    }

    override suspend fun recoveryPage(
        context: ShopSyncRpcContext,
        domain: ShopSyncRowDomain,
        afterId: String?,
        limit: Int
    ): Result<ShopSyncRecoveryPage> =
        Result.failure(AssertionError("recovery page not expected in incremental fixture"))

    override suspend fun eventPage(
        context: ShopSyncRpcContext,
        afterId: Long,
        limit: Int
    ): Result<ShopSyncEventPage> {
        eventCalls++
        eventContexts += context
        val scope = context.expectedScope ?: ShopSyncScope(
            kind = ShopSyncScopeKinds.SHOP_SCOPED,
            key = "a".repeat(64),
            historyKind = ShopSyncScopeKinds.SHOP_SCOPED,
            accountKey = "e".repeat(64),
            deviceKey = "b".repeat(64)
        )
        val candidates = eventRows.filter { it.id > afterId }.sortedBy { it.id }
        val rows = candidates.take(limit)
        val hasMore = candidates.size > limit
        return Result.success(
            ShopSyncEventPage(
                schemaVersion = "shop-sync-event-page-v1",
                shopId = context.shopId,
                scope = scope,
                scopeEventMaxId = eventRows.maxOfOrNull { it.id }?.toString() ?: afterId.toString(),
                asOfEventMaxId = context.expectedEventMaxId
                    ?: (eventRows.maxOfOrNull { it.id }?.toString() ?: afterId.toString()),
                asOfDomainEventMaxIds = mapOf(
                    SyncEventDomains.CATALOG to (context.expectedEventMaxId
                        ?: (eventRows.maxOfOrNull { it.id }?.toString() ?: afterId.toString())),
                    SyncEventDomains.PRICES to (context.expectedEventMaxId
                        ?: (eventRows.maxOfOrNull { it.id }?.toString() ?: afterId.toString())),
                    SyncEventDomains.HISTORY to (context.expectedEventMaxId
                        ?: (eventRows.maxOfOrNull { it.id }?.toString() ?: afterId.toString()))
                ),
                pageLimit = limit,
                rows = rows,
                nextAfterId = rows.lastOrNull()?.id?.takeIf { hasMore },
                hasMore = hasMore
            )
        )
    }

    override suspend fun rowsByIds(
        context: ShopSyncRpcContext,
        domain: ShopSyncRowDomain,
        ids: List<String>
    ): Result<ShopSyncTargetedRows> {
        beforeTargetedRequest?.invoke(domain, ids)
        targetedRequests += domain to ids.toList()
        val queuedRows = targetedResponses[domain]?.pollFirst()
        val requestedIds = ids.map { it.lowercase() }.toSet()
        val rows = queuedRows ?: if (domain == ShopSyncRowDomain.HISTORY) {
            ShopSyncRows.History(
                targetedHistoryRows.filter { it.remoteId.lowercase() in requestedIds }
            )
        } else {
            return Result.failure(AssertionError("targeted rows not configured for $domain"))
        }
        val returnedIds = rows.ids().map { it.lowercase() }.toSet()
        val scope = context.expectedScope ?: ShopSyncScope(
            kind = ShopSyncScopeKinds.SHOP_SCOPED,
            key = "a".repeat(64),
            historyKind = ShopSyncScopeKinds.SHOP_SCOPED,
            accountKey = "e".repeat(64),
            deviceKey = "b".repeat(64)
        )
        return Result.success(
            ShopSyncTargetedRows(
                schemaVersion = "shop-sync-rows-by-ids-v1",
                shopId = context.shopId,
                scope = scope,
                domain = domain,
                asOfEventMaxId = requireNotNull(context.expectedEventMaxId),
                currentScopeEventMaxId = requireNotNull(context.expectedEventMaxId),
                minimumDomainEventMaxId = requireNotNull(context.expectedDomainEventMaxId),
                materializedDomainEventMaxId = requireNotNull(context.expectedDomainEventMaxId),
                domainScope = ShopSyncScopeKinds.SHOP_SCOPED,
                requestedCount = ids.size,
                rows = rows,
                missingIds = ids.filter { it.lowercase() !in returnedIds }
            )
        )
    }

    private fun checkpointFor(context: ShopSyncRpcContext): ShopSyncRecoveryCheckpoint {
        checkpointFixture?.let { fixture ->
            return fixture.copy(syncEvents = fixture.syncEvents.copy(
                maxId = eventRows.maxOfOrNull { it.id }?.toString() ?: context.verifiedBaselineId,
                verifiedBaselineId = context.verifiedBaselineId))
        }
        val scope = context.expectedScope ?: ShopSyncScope(
            kind = ShopSyncScopeKinds.SHOP_SCOPED,
            key = "a".repeat(64),
            historyKind = ShopSyncScopeKinds.SHOP_SCOPED,
            accountKey = "e".repeat(64),
            deviceKey = "b".repeat(64)
        )
        val domain = ShopSyncDomainCheckpoint(0, 0, "a".repeat(64), "b".repeat(64))
        return ShopSyncRecoveryCheckpoint(
            schemaVersion = "shop-sync-recovery-checkpoint-v1",
            status = "ready",
            shopId = context.shopId,
            scope = scope,
            syncEvents = ShopSyncEventCheckpoint(
                maxId = eventRows.maxOfOrNull { it.id }?.toString() ?: context.verifiedBaselineId,
                verifiedBaselineId = context.verifiedBaselineId,
                requiresFullRecovery = false,
                domainMaxIds = mapOf(
                    SyncEventDomains.CATALOG to context.verifiedBaselineId,
                    SyncEventDomains.PRICES to context.verifiedBaselineId,
                    SyncEventDomains.HISTORY to context.verifiedBaselineId
                )
            ),
            catalog = ShopSyncCatalogCheckpoint(domain, domain, domain.copy(identityDigest = "c".repeat(64)), "d".repeat(64)),
            prices = domain,
            history = domain,
            images = domain,
            integrity = ShopSyncIntegrityCheckpoint(0, 0, 0, 0, 0, 0),
            checkpointDigest = "f".repeat(64)
        )
    }
}

private fun selectedShop(shopId: String): SelectedShop =
    SelectedShop(
        shopId = shopId,
        code = "SHOP",
        name = "Shop",
        role = "shop_owner",
        status = "active",
        canWrite = true
    )

private const val OWNER_021 = "00000000-0000-4000-8000-000000000210"
private const val BOOTSTRAP_SUPPLIER_REMOTE_021 = "00000000-0000-4000-8000-000000000211"
private const val BOOTSTRAP_CATEGORY_REMOTE_021 = "00000000-0000-4000-8000-000000000212"
private const val BOOTSTRAP_PRODUCT_REMOTE_021 = "00000000-0000-4000-8000-000000000213"
private const val BOOTSTRAP_PRICE_REMOTE_021 = "00000000-0000-4000-8000-000000000214"
private const val BOOTSTRAP_BARCODE_021 = "bootstrap-021"
private const val BOOTSTRAP_SUPPLIER_UPDATED_AT_021 = "2026-05-09T10:00:01Z"
private const val BOOTSTRAP_CATEGORY_UPDATED_AT_021 = "2026-05-09T10:00:02Z"
private const val BOOTSTRAP_PRODUCT_UPDATED_AT_021 = "2026-05-09T10:00:03Z"

private fun bootstrapBundle021(owner: String): InventoryCatalogFetchBundle =
    InventoryCatalogFetchBundle(
        suppliers = listOf(
            InventorySupplierRow(
                id = BOOTSTRAP_SUPPLIER_REMOTE_021,
                ownerUserId = owner,
                name = "Bootstrap Supplier 021",
                updatedAt = BOOTSTRAP_SUPPLIER_UPDATED_AT_021
            )
        ),
        categories = listOf(
            InventoryCategoryRow(
                id = BOOTSTRAP_CATEGORY_REMOTE_021,
                ownerUserId = owner,
                name = "Bootstrap Category 021",
                updatedAt = BOOTSTRAP_CATEGORY_UPDATED_AT_021
            )
        ),
        products = listOf(
            InventoryProductRow(
                id = BOOTSTRAP_PRODUCT_REMOTE_021,
                ownerUserId = owner,
                barcode = BOOTSTRAP_BARCODE_021,
                productName = "Bootstrap Product 021",
                purchasePrice = 12.34,
                retailPrice = 18.99,
                supplierId = BOOTSTRAP_SUPPLIER_REMOTE_021,
                categoryId = BOOTSTRAP_CATEGORY_REMOTE_021,
                stockQuantity = 7.0,
                updatedAt = BOOTSTRAP_PRODUCT_UPDATED_AT_021
            )
        )
    )

private fun bootstrapPurchasePrice021(owner: String): InventoryProductPriceRow =
    InventoryProductPriceRow(
        id = BOOTSTRAP_PRICE_REMOTE_021,
        ownerUserId = owner,
        productId = BOOTSTRAP_PRODUCT_REMOTE_021,
        type = "PURCHASE",
        price = 12.34,
        effectiveAt = "2026-04-18 10:00:00",
        source = "REMOTE_BOOTSTRAP",
        note = null,
        createdAt = "2026-04-18 10:00:00"
    )
