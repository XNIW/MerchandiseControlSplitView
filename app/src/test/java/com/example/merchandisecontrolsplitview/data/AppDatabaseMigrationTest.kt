package com.example.merchandisecontrolsplitview.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppDatabaseMigrationTest {

    private lateinit var app: Application
    private val openedDatabases = mutableListOf<AppDatabase>()
    private val openedSupportHelpers = mutableListOf<SupportSQLiteOpenHelper>()
    private val databaseNames = mutableSetOf<String>()

    companion object {
        private const val RELEASED_V6_IDENTITY_HASH = "c52a22bb706c042a91802612b02570a4"
    }

    @Before
    fun setup() {
        app = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        openedDatabases.asReversed().forEach(AppDatabase::close)
        openedDatabases.clear()
        openedSupportHelpers.asReversed().forEach(SupportSQLiteOpenHelper::close)
        openedSupportHelpers.clear()
        databaseNames.forEach(app::deleteDatabase)
        databaseNames.clear()
    }

    @Test
    fun `migration 5 chain preserves products and matches fresh install schema at v7`() = runTest {
        val migratedName = "task009-migrated-v5-to-v7.db"
        val freshName = "task009-fresh-v7-products.db"

        createLegacyDatabase(migratedName, version = 5) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_prices_unique ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_prices_lookup ON product_prices(productId,type,createdAt)")

            db.execSQL("INSERT INTO suppliers(id, name) VALUES (10, 'Supplier MVC')")
            db.execSQL("INSERT INTO categories(id, name) VALUES (20, 'Category MVC')")
            db.execSQL(
                """
                INSERT INTO products(
                    id,
                    barcode,
                    itemNumber,
                    productName,
                    secondProductName,
                    purchasePrice,
                    retailPrice,
                    oldPurchasePrice,
                    oldRetailPrice,
                    supplierId,
                    categoryId,
                    stockQuantity
                ) VALUES (
                    1,
                    '8050000000012',
                    'ITM-001',
                    'Whole Milk',
                    'Bottle',
                    1.50,
                    2.50,
                    1.20,
                    2.20,
                    10,
                    20,
                    7.0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO product_prices(id, productId, type, price, effectiveAt, source, note, createdAt)
                VALUES
                    (1, 1, 'PURCHASE', 1.20, '2026-03-01 10:00:00', 'IMPORT_PREV', NULL, '2026-03-01 10:00:00'),
                    (2, 1, 'PURCHASE', 1.50, '2026-03-02 10:00:00', 'IMPORT', NULL, '2026-03-02 10:00:00'),
                    (3, 1, 'RETAIL', 2.20, '2026-03-01 10:00:00', 'IMPORT_PREV', NULL, '2026-03-01 10:00:00'),
                    (4, 1, 'RETAIL', 2.50, '2026-03-02 10:00:00', 'IMPORT', NULL, '2026-03-02 10:00:00')
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        assertEquals("23", querySingleValue(migrated, "PRAGMA user_version"))

        val product = migrated.productDao().findByBarcode("8050000000012")
        assertNotNull(product)
        assertEquals("ITM-001", product!!.itemNumber)
        assertEquals("Whole Milk", product.productName)
        assertEquals("Bottle", product.secondProductName)
        assertEquals(1.50, product.purchasePrice!!, 0.0001)
        assertEquals(2.50, product.retailPrice!!, 0.0001)
        assertEquals(1.20, product.oldPurchasePrice!!, 0.0001)
        assertEquals(2.20, product.oldRetailPrice!!, 0.0001)
        assertEquals(10L, product.supplierId)
        assertEquals(20L, product.categoryId)
        assertEquals(7.0, product.stockQuantity!!, 0.0001)

        assertEquals(
            columnShape(fresh, "products"),
            columnShape(migrated, "products")
        )
        assertEquals(
            indexInfo(fresh, "products"),
            indexInfo(migrated, "products")
        )
        assertEquals(
            indexInfo(fresh, "product_prices"),
            indexInfo(migrated, "product_prices")
        )
        assertEquals(
            viewSql(fresh, "product_price_summary"),
            viewSql(migrated, "product_price_summary")
        )

        val viewRow = querySingleRow(
            migrated,
            """
            SELECT lastPurchase, prevPurchase, lastRetail, prevRetail
            FROM product_price_summary
            WHERE productId = 1
            """.trimIndent()
        )
        assertEquals(1.5, viewRow["lastPurchase"]!!.toDouble(), 0.0001)
        assertEquals(1.2, viewRow["prevPurchase"]!!.toDouble(), 0.0001)
        assertEquals(2.5, viewRow["lastRetail"]!!.toDouble(), 0.0001)
        assertEquals(2.2, viewRow["prevRetail"]!!.toDouble(), 0.0001)

        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
        assertTrue(viewExists(migrated, "product_price_summary"))
    }

    @Test
    fun `migration 3 chain preserves history rows and aligns table name with fresh install at v7`() = runTest {
        val migratedName = "task009-migrated-v3-history.db"
        val freshName = "task009-fresh-v7-history.db"

        createLegacyDatabase(migratedName, version = 3) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    stockQuantity REAL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS HistoryEntry(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )

            db.execSQL("INSERT INTO suppliers(id, name) VALUES (11, 'History Supplier')")
            db.execSQL(
                """
                INSERT INTO products(
                    id,
                    barcode,
                    itemNumber,
                    productName,
                    secondProductName,
                    purchasePrice,
                    retailPrice,
                    oldPurchasePrice,
                    oldRetailPrice,
                    supplierId,
                    stockQuantity
                ) VALUES (
                    1,
                    '8050000000099',
                    'ITM-HIST',
                    'History Product',
                    'Legacy',
                    3.0,
                    4.5,
                    2.8,
                    4.2,
                    11,
                    2.0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO HistoryEntry(
                    uid,
                    id,
                    timestamp,
                    data,
                    editable,
                    complete,
                    supplier,
                    wasExported,
                    syncStatus,
                    orderTotal,
                    paymentTotal,
                    missingItems,
                    totalItems,
                    isManualEntry
                ) VALUES (
                    1,
                    'history-1',
                    '2026-03-01 09:30:00',
                    '[["barcode","qty"],["8050000000099","2"]]',
                    '[["",""],["",""]]',
                    '[false,true]',
                    'History Supplier',
                    0,
                    'NOT_ATTEMPTED',
                    12.0,
                    9.5,
                    1,
                    2,
                    0
                )
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        assertFalse(tableExists(migrated, "HistoryEntry"))
        assertTrue(tableExists(migrated, "history_entries"))
        assertEquals(
            columnShape(fresh, "history_entries"),
            columnShape(migrated, "history_entries")
        )

        val historyRow = querySingleRow(
            migrated,
            """
            SELECT uid, id, timestamp, supplier, category, orderTotal, paymentTotal, missingItems, totalItems, isManualEntry
            FROM history_entries
            WHERE uid = 1
            """.trimIndent()
        )
        assertEquals("1", historyRow["uid"])
        assertEquals("history-1", historyRow["id"])
        assertEquals("2026-03-01 09:30:00", historyRow["timestamp"])
        assertEquals("History Supplier", historyRow["supplier"])
        assertEquals("", historyRow["category"])
        assertEquals(12.0, historyRow["orderTotal"]!!.toDouble(), 0.0001)
        assertEquals(9.5, historyRow["paymentTotal"]!!.toDouble(), 0.0001)
        assertEquals("1", historyRow["missingItems"])
        assertEquals("2", historyRow["totalItems"])
        assertEquals("0", historyRow["isManualEntry"])

        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
    }

    @Test
    fun `migration 6 to 7 upgrades released v6 schema without identity hash crash`() = runTest {
        val migratedName = "task009-migrated-v6-to-v7.db"
        val freshName = "task009-fresh-v7-from-v6.db"

        createLegacyDatabase(migratedName, version = 6) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            db.execSQL(
                """
                INSERT OR REPLACE INTO room_master_table(id, identity_hash)
                VALUES (42, '$RELEASED_V6_IDENTITY_HASH')
                """.trimIndent()
            )

            db.execSQL("INSERT INTO suppliers(id, name) VALUES (12, 'Released Supplier')")
            db.execSQL("INSERT INTO categories(id, name) VALUES (21, 'Released Category')")
            db.execSQL(
                """
                INSERT INTO products(
                    id,
                    barcode,
                    itemNumber,
                    productName,
                    secondProductName,
                    purchasePrice,
                    retailPrice,
                    oldPurchasePrice,
                    oldRetailPrice,
                    supplierId,
                    categoryId,
                    stockQuantity
                ) VALUES (
                    1,
                    '8050000000077',
                    'ITM-V6',
                    'Released Product',
                    'Legacy V6',
                    4.20,
                    6.80,
                    4.0,
                    6.4,
                    12,
                    21,
                    3.0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO product_prices(id, productId, type, price, effectiveAt, source, note, createdAt)
                VALUES
                    (1, 1, 'PURCHASE', 4.0, '2026-03-01 08:00:00', 'IMPORT_PREV', NULL, '2026-03-01 08:00:00'),
                    (2, 1, 'PURCHASE', 4.2, '2026-03-02 08:00:00', 'IMPORT', NULL, '2026-03-02 08:00:00'),
                    (3, 1, 'RETAIL', 6.4, '2026-03-01 08:00:00', 'IMPORT_PREV', NULL, '2026-03-01 08:00:00'),
                    (4, 1, 'RETAIL', 6.8, '2026-03-02 08:00:00', 'IMPORT', NULL, '2026-03-02 08:00:00')
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        assertEquals("23", querySingleValue(migrated, "PRAGMA user_version"))

        val product = migrated.productDao().findByBarcode("8050000000077")
        assertNotNull(product)
        assertEquals("ITM-V6", product!!.itemNumber)
        assertEquals("Released Product", product.productName)
        assertEquals("Legacy V6", product.secondProductName)
        assertEquals(4.20, product.purchasePrice!!, 0.0001)
        assertEquals(6.80, product.retailPrice!!, 0.0001)
        assertEquals(4.0, product.oldPurchasePrice!!, 0.0001)
        assertEquals(6.4, product.oldRetailPrice!!, 0.0001)
        assertEquals(12L, product.supplierId)
        assertEquals(21L, product.categoryId)
        assertEquals(3.0, product.stockQuantity!!, 0.0001)

        assertEquals(columnShape(fresh, "products"), columnShape(migrated, "products"))
        assertEquals(indexInfo(fresh, "product_prices"), indexInfo(migrated, "product_prices"))
        assertEquals(viewSql(fresh, "product_price_summary"), viewSql(migrated, "product_price_summary"))

        val viewRow = querySingleRow(
            migrated,
            """
            SELECT lastPurchase, prevPurchase, lastRetail, prevRetail
            FROM product_price_summary
            WHERE productId = 1
            """.trimIndent()
        )
        assertEquals(4.2, viewRow["lastPurchase"]!!.toDouble(), 0.0001)
        assertEquals(4.0, viewRow["prevPurchase"]!!.toDouble(), 0.0001)
        assertEquals(6.8, viewRow["lastRetail"]!!.toDouble(), 0.0001)
        assertEquals(6.4, viewRow["prevRetail"]!!.toDouble(), 0.0001)

        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
        assertTrue(viewExists(migrated, "product_price_summary"))
    }

    @Test
    fun `migration 7 chain to current schema preserves history_entry_remote_refs and existing data`() = runTest {
        val migratedName = "task007-migrated-v7-to-v8.db"
        val freshName = "task007-fresh-v8.db"

        createLegacyDatabase(migratedName, version = 7) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL,
                    FOREIGN KEY(supplierId) REFERENCES suppliers(id) ON DELETE SET NULL,
                    FOREIGN KEY(categoryId) REFERENCES categories(id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")

            // Riga di history da preservare dopo la migrazione
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, timestamp, data, editable, complete,
                    supplier, category, wasExported, syncStatus,
                    orderTotal, paymentTotal, missingItems, totalItems, isManualEntry
                ) VALUES (
                    42,
                    'session-007-pre',
                    '2026-04-15 09:00:00',
                    '[["barcode"],["8050000000042"]]',
                    '[["",""]]',
                    '[false]',
                    'Fornitore Test',
                    'Categoria Test',
                    0,
                    'NOT_ATTEMPTED',
                    10.0,
                    8.5,
                    0,
                    1,
                    0
                )
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        // Versione aggiornata allo schema corrente
        assertEquals("23", querySingleValue(migrated, "PRAGMA user_version"))

        // La nuova tabella bridge è stata creata
        assertTrue(tableExists(migrated, "history_entry_remote_refs"))

        // Schema bridge uguale a fresh install
        assertEquals(
            columnShape(fresh, "history_entry_remote_refs"),
            columnShape(migrated, "history_entry_remote_refs")
        )
        assertEquals(
            indexInfo(fresh, "history_entry_remote_refs"),
            indexInfo(migrated, "history_entry_remote_refs")
        )

        // I dati preesistenti in history_entries sono intatti
        val historyRow = querySingleRow(
            migrated,
            "SELECT uid, id, supplier FROM history_entries WHERE uid = 42"
        )
        assertEquals("42", historyRow["uid"])
        assertEquals("session-007-pre", historyRow["id"])
        assertEquals("Fornitore Test", historyRow["supplier"])

        // La tabella bridge è inizialmente vuota (nessun remote_id auto-generato)
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM history_entry_remote_refs"))

        // Integrità DB e FK
        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
    }

    @Test
    fun `migration 7 to 8 directly creates bridge table with unique historyEntryUid and cascade FK`() = runTest {
        val migratedName = "task007-direct-v7-to-v8.db"

        createLegacyDatabase(migratedName, version = 7) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, timestamp, data, editable, complete,
                    supplier, category, wasExported, syncStatus,
                    orderTotal, paymentTotal, missingItems, totalItems, isManualEntry
                ) VALUES (
                    42,
                    'session-007-direct',
                    '2026-04-15 09:00:00',
                    '[["barcode"],["8050000000042"]]',
                    '[["",""]]',
                    '[false]',
                    'Fornitore Test',
                    'Categoria Test',
                    0,
                    'NOT_ATTEMPTED',
                    10.0,
                    8.5,
                    0,
                    1,
                    0
                )
                """.trimIndent()
            )
        }

        val migrated = openSupportMigratedDatabase(
            name = migratedName,
            targetVersion = 8
        ) { db, oldVersion, newVersion ->
            assertEquals(7, oldVersion)
            assertEquals(8, newVersion)
            AppDatabase.MIGRATION_7_8.migrate(db)
        }

        assertEquals(8, migrated.version)
        assertTrue(tableExists(migrated, "history_entry_remote_refs"))

        val bridgeIndexes = indexInfo(migrated, "history_entry_remote_refs")
        assertTrue(
            bridgeIndexes.any { it.columns == listOf("historyEntryUid") && it.unique }
        )
        assertFalse(
            bridgeIndexes.any { it.columns == listOf("remoteId") }
        )

        migrated.execSQL(
            """
            INSERT INTO history_entry_remote_refs(id, historyEntryUid, remoteId)
            VALUES (1, 42, 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')
            """.trimIndent()
        )
        assertEquals(1, queryCount(migrated, "SELECT COUNT(*) FROM history_entry_remote_refs"))

        migrated.execSQL("DELETE FROM history_entries WHERE uid = 42")
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM history_entry_remote_refs"))
        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
    }

    @Test
    fun `migration 8 to 9 adds unique remoteId index and preserves existing bridge rows`() = runTest {
        val migratedName = "task008-migrated-v8-to-v9.db"
        val freshName = "task008-fresh-v9.db"

        createLegacyDatabase(migratedName, version = 8) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL,
                    FOREIGN KEY(supplierId) REFERENCES suppliers(id) ON DELETE SET NULL,
                    FOREIGN KEY(categoryId) REFERENCES categories(id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
            // Tabella bridge già presente (v8)
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `history_entry_remote_refs` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `historyEntryUid` INTEGER NOT NULL,
                    `remoteId` TEXT NOT NULL,
                    FOREIGN KEY(`historyEntryUid`) REFERENCES `history_entries`(`uid`) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_historyEntryUid` ON `history_entry_remote_refs` (`historyEntryUid`)")
            // Riga di history e bridge preesistente da preservare
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, timestamp, data, editable, complete,
                    supplier, category, wasExported, syncStatus,
                    orderTotal, paymentTotal, missingItems, totalItems, isManualEntry
                ) VALUES (
                    10,
                    'session-008-pre',
                    '2026-04-15 09:00:00',
                    '[["barcode"],["999"]]',
                    '[["",""]]',
                    '[false]',
                    'Fornitore 008',
                    'Cat 008',
                    0,
                    'NOT_ATTEMPTED',
                    5.0, 4.0, 0, 1, 0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `history_entry_remote_refs`(id, historyEntryUid, remoteId)
                VALUES (1, 10, 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        // Versione aggiornata allo schema Room corrente
        assertEquals("23", querySingleValue(migrated, "PRAGMA user_version"))

        // L'indice unico su remoteId ora esiste
        val bridgeIndexes = indexInfo(migrated, "history_entry_remote_refs")
        val remoteIdIndex = bridgeIndexes.find { it.columns == listOf("remoteId") }
        assertNotNull(remoteIdIndex)
        assertTrue(remoteIdIndex!!.unique)

        // Schema bridge allineato con fresh install (schema Room corrente)
        assertEquals(
            indexInfo(fresh, "history_entry_remote_refs"),
            indexInfo(migrated, "history_entry_remote_refs")
        )

        // La riga bridge preesistente è intatta
        val bridgeRow = querySingleRow(
            migrated,
            "SELECT historyEntryUid, remoteId FROM history_entry_remote_refs WHERE id = 1"
        )
        assertEquals("10", bridgeRow["historyEntryUid"])
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", bridgeRow["remoteId"])

        // I dati history preesistenti sono intatti
        val historyRow = querySingleRow(
            migrated,
            "SELECT uid, id, supplier FROM history_entries WHERE uid = 10"
        )
        assertEquals("10", historyRow["uid"])
        assertEquals("session-008-pre", historyRow["id"])
        assertEquals("Fornitore 008", historyRow["supplier"])

        // Integrità DB
        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
    }

    private fun createLegacyDatabase(
        name: String,
        version: Int,
        seed: (SQLiteDatabase) -> Unit
    ) {
        resetDatabase(name)
        val dbFile = app.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            seed(db)
            db.version = version
        }
    }

    @Test
    fun `migration 9 to 10 adds sync state columns to bridge and preserves existing rows`() = runTest {
        val migratedName = "task009-migrated-v9-to-v10.db"
        val freshName = "task009-fresh-v10.db"

        createLegacyDatabase(migratedName, version = 9) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL,
                    FOREIGN KEY(supplierId) REFERENCES suppliers(id) ON DELETE SET NULL,
                    FOREIGN KEY(categoryId) REFERENCES categories(id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
            // Bridge v9: solo id, historyEntryUid, remoteId
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `history_entry_remote_refs` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `historyEntryUid` INTEGER NOT NULL,
                    `remoteId` TEXT NOT NULL,
                    FOREIGN KEY(`historyEntryUid`) REFERENCES `history_entries`(`uid`) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_historyEntryUid` ON `history_entry_remote_refs` (`historyEntryUid`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_remoteId` ON `history_entry_remote_refs` (`remoteId`)")

            // Riga history + bridge preesistente da preservare
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, timestamp, data, editable, complete,
                    supplier, category, wasExported, syncStatus,
                    orderTotal, paymentTotal, missingItems, totalItems, isManualEntry
                ) VALUES (
                    5,
                    'session-009-pre',
                    '2026-04-15 09:00:00',
                    '[["barcode"],["8050000000005"]]',
                    '[["",""]]',
                    '[false]',
                    'Fornitore 009',
                    'Cat 009',
                    0,
                    'NOT_ATTEMPTED',
                    7.0, 5.5, 0, 1, 0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO history_entry_remote_refs(id, historyEntryUid, remoteId)
                VALUES (1, 5, 'bbbbbbbb-cccc-dddd-eeee-ffffffffffff')
                """.trimIndent()
            )
        }

        val migrated = openMigratedDatabase(migratedName)
        val fresh = openFreshDatabase(freshName)

        // Versione aggiornata allo schema Room corrente
        assertEquals("23", querySingleValue(migrated, "PRAGMA user_version"))

        // Schema bridge allineato con fresh install (schema Room corrente)
        assertEquals(
            columnShape(fresh, "history_entry_remote_refs"),
            columnShape(migrated, "history_entry_remote_refs")
        )

        // Riga bridge preesistente: nuove colonne con valori default
        val bridgeRow = querySingleRow(
            migrated,
            "SELECT historyEntryUid, remoteId, localChangeRevision, lastSyncedLocalRevision, lastRemoteAppliedAt, lastRemotePayloadFingerprint FROM history_entry_remote_refs WHERE id = 1"
        )
        assertEquals("5", bridgeRow["historyEntryUid"])
        assertEquals("bbbbbbbb-cccc-dddd-eeee-ffffffffffff", bridgeRow["remoteId"])
        // Colonne aggiunte dalla migrazione: default 0 per le Integer, null (→ "") per le nullable
        assertEquals("0", bridgeRow["localChangeRevision"])
        assertEquals("0", bridgeRow["lastSyncedLocalRevision"])
        assertEquals("", bridgeRow["lastRemoteAppliedAt"])          // null → ""
        assertEquals("", bridgeRow["lastRemotePayloadFingerprint"]) // null → ""

        // Dati history preesistenti intatti
        val historyRow = querySingleRow(
            migrated,
            "SELECT uid, id, supplier FROM history_entries WHERE uid = 5"
        )
        assertEquals("5", historyRow["uid"])
        assertEquals("session-009-pre", historyRow["id"])
        assertEquals("Fornitore 009", historyRow["supplier"])

        // Integrità DB
        assertTrue(queryCount(migrated, "PRAGMA foreign_key_check") == 0)
        assertEquals("ok", querySingleValue(migrated, "PRAGMA integrity_check"))
    }

    @Test
    fun `migration 10 to 11 adds catalog bridge tables`() = runTest {
        val dbName = "task013-migrate-10-to-11.db"
        createLegacyDatabase(dbName, version = 10) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL,
                    FOREIGN KEY(supplierId) REFERENCES suppliers(id) ON DELETE SET NULL,
                    FOREIGN KEY(categoryId) REFERENCES categories(id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `history_entry_remote_refs` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `historyEntryUid` INTEGER NOT NULL,
                    `remoteId` TEXT NOT NULL,
                    `localChangeRevision` INTEGER NOT NULL DEFAULT 0,
                    `lastSyncedLocalRevision` INTEGER NOT NULL DEFAULT 0,
                    `lastRemoteAppliedAt` INTEGER,
                    `lastRemotePayloadFingerprint` TEXT,
                    FOREIGN KEY(`historyEntryUid`) REFERENCES `history_entries`(`uid`) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_historyEntryUid` ON `history_entry_remote_refs` (`historyEntryUid`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_remoteId` ON `history_entry_remote_refs` (`remoteId`)")
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 11) { database, oldVersion, newVersion ->
            assertEquals(10, oldVersion)
            assertEquals(11, newVersion)
            AppDatabase.MIGRATION_10_11.migrate(database)
        }
        assertEquals("11", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "supplier_remote_refs"))
        assertTrue(tableExists(migrated, "category_remote_refs"))
        assertTrue(tableExists(migrated, "product_remote_refs"))
        assertEquals(0, queryCount(migrated, "PRAGMA foreign_key_check"))
        migrated.close()
    }

    @Test
    fun `migration 11 to 12 adds product_price_remote_refs bridge`() = runTest {
        val dbName = "task016-migrate-11-to-12.db"
        createLegacyDatabase(dbName, version = 10) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_suppliers_name ON suppliers(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_categories_name ON categories(name)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL,
                    FOREIGN KEY(supplierId) REFERENCES suppliers(id) ON DELETE SET NULL,
                    FOREIGN KEY(categoryId) REFERENCES categories(id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_prices(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    price REAL NOT NULL,
                    effectiveAt TEXT NOT NULL,
                    source TEXT,
                    note TEXT,
                    createdAt TEXT NOT NULL,
                    FOREIGN KEY(productId) REFERENCES products(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
            db.execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `history_entry_remote_refs` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `historyEntryUid` INTEGER NOT NULL,
                    `remoteId` TEXT NOT NULL,
                    `localChangeRevision` INTEGER NOT NULL DEFAULT 0,
                    `lastSyncedLocalRevision` INTEGER NOT NULL DEFAULT 0,
                    `lastRemoteAppliedAt` INTEGER,
                    `lastRemotePayloadFingerprint` TEXT,
                    FOREIGN KEY(`historyEntryUid`) REFERENCES `history_entries`(`uid`) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_historyEntryUid` ON `history_entry_remote_refs` (`historyEntryUid`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_remoteId` ON `history_entry_remote_refs` (`remoteId`)")
            db.execSQL("INSERT INTO products(id, barcode, stockQuantity) VALUES (1, 'b016', 0.0)")
            db.execSQL(
                """INSERT INTO product_prices(id, productId, type, price, effectiveAt, source, createdAt)
 VALUES (7, 1, 'PURCHASE', 9.99, '2026-04-17 10:00:00', 'MANUAL', '2026-04-17 10:00:00')"""
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 12) { database, oldVersion, newVersion ->
            assertEquals(10, oldVersion)
            assertEquals(12, newVersion)
            AppDatabase.MIGRATION_10_11.migrate(database)
            AppDatabase.MIGRATION_11_12.migrate(database)
        }
        assertEquals("12", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "product_price_remote_refs"))
        val priceCount = queryCount(migrated, "SELECT COUNT(*) FROM product_prices WHERE id = 7")
        assertEquals(1, priceCount)
        assertEquals(0, queryCount(migrated, "PRAGMA foreign_key_check"))
        migrated.close()
    }

    @Test
    fun `migration 12 to 13 adds pending_catalog_tombstones`() = runTest {
        val dbName = "task019-migrate-12-to-13.db"
        createLegacyDatabase(dbName, version = 12) { }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 13) { database, oldVersion, newVersion ->
            assertEquals(12, oldVersion)
            assertEquals(13, newVersion)
            AppDatabase.MIGRATION_12_13.migrate(database)
        }
        assertEquals("13", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "pending_catalog_tombstones"))
        assertEquals(0, queryCount(migrated, "PRAGMA foreign_key_check"))
        migrated.close()
    }

    @Test
    fun `migration 13 to 14 adds displayName to history entries`() = runTest {
        val dbName = "task040-migrate-13-to-14.db"
        createLegacyDatabase(dbName, version = 13) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, timestamp, data, editable, complete, supplier, category,
                    wasExported, syncStatus, orderTotal, paymentTotal, missingItems,
                    totalItems, isManualEntry
                ) VALUES (
                    1, 'legacy.xlsx', '2026-04-22 10:00:00', '[["barcode"]]',
                    '[["",""]]', '[false]', '', '', 0, 'NOT_ATTEMPTED', 0, 0, 0, 0, 0
                )
                """.trimIndent()
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 14) { database, oldVersion, newVersion ->
            assertEquals(13, oldVersion)
            assertEquals(14, newVersion)
            AppDatabase.MIGRATION_13_14.migrate(database)
        }

        assertEquals("14", querySingleValue(migrated, "PRAGMA user_version"))
        val hasDisplayName = migrated.query("PRAGMA table_info(`history_entries`)").use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                found = found || cursor.getString(cursor.getColumnIndexOrThrow("name")) == "displayName"
            }
            found
        }
        assertTrue(hasDisplayName)
        assertEquals("", querySingleValue(migrated, "SELECT displayName FROM history_entries WHERE uid = 1"))
        migrated.close()
    }

    @Test
    fun `migration 14 to 15 adds sync event local state tables`() = runTest {
        val dbName = "task045-migration-14-15.db"
        createLegacyDatabase(dbName, version = 14) { }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 15) { database, oldVersion, newVersion ->
            assertEquals(14, oldVersion)
            assertEquals(15, newVersion)
            AppDatabase.MIGRATION_14_15.migrate(database)
        }

        assertEquals("15", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "sync_event_watermarks"))
        assertTrue(tableExists(migrated, "sync_event_device_state"))
        assertTrue(tableExists(migrated, "sync_event_outbox"))
        assertTrue(indexExists(migrated, "index_sync_event_outbox_ownerUserId_clientEventId"))
        assertTrue(indexExists(migrated, "index_sync_event_outbox_ownerUserId_createdAtMs"))
        migrated.close()
    }

    @Test
    fun `migration 15 to 16 adds catalog remote updated at columns`() = runTest {
        val dbName = "task085-migration-15-16.db"
        createLegacyDatabase(dbName, version = 15) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS suppliers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    itemNumber TEXT,
                    productName TEXT,
                    secondProductName TEXT,
                    purchasePrice REAL,
                    retailPrice REAL,
                    oldPurchasePrice REAL,
                    oldRetailPrice REAL,
                    supplierId INTEGER,
                    categoryId INTEGER,
                    stockQuantity REAL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS supplier_remote_refs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    supplierId INTEGER NOT NULL,
                    remoteId TEXT NOT NULL,
                    localChangeRevision INTEGER NOT NULL DEFAULT 0,
                    lastSyncedLocalRevision INTEGER NOT NULL DEFAULT 0,
                    lastRemoteAppliedAt INTEGER,
                    lastRemotePayloadFingerprint TEXT
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS category_remote_refs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    categoryId INTEGER NOT NULL,
                    remoteId TEXT NOT NULL,
                    localChangeRevision INTEGER NOT NULL DEFAULT 0,
                    lastSyncedLocalRevision INTEGER NOT NULL DEFAULT 0,
                    lastRemoteAppliedAt INTEGER,
                    lastRemotePayloadFingerprint TEXT
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_remote_refs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    remoteId TEXT NOT NULL,
                    localChangeRevision INTEGER NOT NULL DEFAULT 0,
                    lastSyncedLocalRevision INTEGER NOT NULL DEFAULT 0,
                    lastRemoteAppliedAt INTEGER,
                    lastRemotePayloadFingerprint TEXT
                )
                """.trimIndent()
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 16) { database, oldVersion, newVersion ->
            assertEquals(15, oldVersion)
            assertEquals(16, newVersion)
            AppDatabase.MIGRATION_15_16.migrate(database)
        }

        assertEquals("16", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(columnExists(migrated, "supplier_remote_refs", "remoteUpdatedAt"))
        assertTrue(columnExists(migrated, "category_remote_refs", "remoteUpdatedAt"))
        assertTrue(columnExists(migrated, "product_remote_refs", "remoteUpdatedAt"))
        migrated.close()
    }

    @Test
    fun `migration 16 to 17 adds history deletedAt tombstone column`() = runTest {
        val dbName = "task110-migration-16-17.db"
        createLegacyDatabase(dbName, version = 16) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS history_entries(
                    uid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    id TEXT NOT NULL,
                    displayName TEXT,
                    timestamp TEXT NOT NULL,
                    data TEXT NOT NULL,
                    editable TEXT NOT NULL,
                    complete TEXT NOT NULL,
                    supplier TEXT NOT NULL,
                    category TEXT NOT NULL,
                    wasExported INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    orderTotal REAL NOT NULL,
                    paymentTotal REAL NOT NULL,
                    missingItems INTEGER NOT NULL,
                    totalItems INTEGER NOT NULL,
                    isManualEntry INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO history_entries(
                    uid, id, displayName, timestamp, data, editable, complete,
                    supplier, category, wasExported, syncStatus, orderTotal,
                    paymentTotal, missingItems, totalItems, isManualEntry
                ) VALUES (
                    1, 'task110.xlsx', 'Task 110', '2026-05-15 14:00:00',
                    '[["barcode"]]', '[[""]]', '[false]', '', '', 0,
                    'NOT_ATTEMPTED', 0, 0, 0, 0, 0
                )
                """.trimIndent()
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 17) { database, oldVersion, newVersion ->
            assertEquals(16, oldVersion)
            assertEquals(17, newVersion)
            AppDatabase.MIGRATION_16_17.migrate(database)
        }

        assertEquals("17", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(columnExists(migrated, "history_entries", "deletedAt"))
        assertEquals(1, queryCount(migrated, "SELECT COUNT(*) FROM history_entries WHERE uid = 1 AND deletedAt IS NULL"))
        migrated.close()
    }

    @Test
    fun `migration 17 to 18 backfills dirty product refs as full changed fields`() = runTest {
        val dbName = "task134-migration-17-18-dirty-fields.db"
        createLegacyDatabase(dbName, version = 17) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS product_remote_refs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL,
                    remoteId TEXT NOT NULL,
                    localChangeRevision INTEGER NOT NULL DEFAULT 0,
                    lastSyncedLocalRevision INTEGER NOT NULL DEFAULT 0,
                    lastRemoteAppliedAt INTEGER,
                    lastRemotePayloadFingerprint TEXT,
                    remoteUpdatedAt TEXT
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO product_remote_refs(
                    id, productId, remoteId, localChangeRevision, lastSyncedLocalRevision,
                    lastRemoteAppliedAt, lastRemotePayloadFingerprint, remoteUpdatedAt
                ) VALUES
                    (1, 101, 'dirty-legacy', 3, 1, 1700000000, 'old-fingerprint', '2026-06-19T00:00:00Z'),
                    (2, 102, 'clean-legacy', 2, 2, 1700000001, 'clean-fingerprint', '2026-06-19T00:01:00Z')
                """
                    .trimIndent()
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 18) { database, oldVersion, newVersion ->
            assertEquals(17, oldVersion)
            assertEquals(18, newVersion)
            AppDatabase.MIGRATION_17_18.migrate(database)
        }

        assertEquals("18", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(columnExists(migrated, "product_remote_refs", "localChangedFields"))
        assertEquals(
            "__all__",
            querySingleValue(
                migrated,
                "SELECT localChangedFields FROM product_remote_refs WHERE productId = 101"
            )
        )
        assertEquals(
            null,
            queryNullableSingleValue(
                migrated,
                "SELECT localChangedFields FROM product_remote_refs WHERE productId = 102"
            )
        )
        migrated.close()
    }

    @Test
    fun `migration 18 to 19 adds sync event apply status table`() = runTest {
        val dbName = "task114-migration-18-19-sync-event-apply-status.db"
        createLegacyDatabase(dbName, version = 18) { }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 19) { database, oldVersion, newVersion ->
            assertEquals(18, oldVersion)
            assertEquals(19, newVersion)
            AppDatabase.MIGRATION_18_19.migrate(database)
        }

        assertEquals("19", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "sync_event_apply_status"))
        assertTrue(indexExists(migrated, "index_sync_event_apply_status_owner_user_id_store_scope_status"))
        assertTrue(indexExists(migrated, "index_sync_event_apply_status_owner_user_id_store_scope_next_retry_at_ms"))
        assertTrue(columnExists(migrated, "sync_event_apply_status", "attempt_count"))
        assertTrue(columnExists(migrated, "sync_event_apply_status", "next_retry_at_ms"))
        migrated.close()
    }

    @Test
    fun `migration 19 to 20 adds nullable product image reference without changing product data`() = runTest {
        val dbName = "task137-migration-19-20-product-image.db"
        createLegacyDatabase(dbName, version = 19) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    productName TEXT
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO products(id, barcode, productName) VALUES (1, 'task137', 'Baseline')")
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 20) { database, oldVersion, newVersion ->
            assertEquals(19, oldVersion)
            assertEquals(20, newVersion)
            AppDatabase.MIGRATION_19_20.migrate(database)
        }

        assertEquals("20", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(columnExists(migrated, "products", "primaryImageVersionId"))
        assertTrue(columnExists(migrated, "products", "primaryImageUpdatedAt"))
        assertEquals("Baseline", querySingleValue(migrated, "SELECT productName FROM products WHERE id = 1"))
        assertEquals(
            null,
            queryNullableSingleValue(
                migrated,
                "SELECT primaryImageVersionId FROM products WHERE id = 1"
            )
        )
        migrated.close()
    }

    @Test
    fun `migration 20 to 21 adds empty business scope binding without changing product data`() = runTest {
        val dbName = "task139-migration-20-21-business-scope-binding.db"
        createLegacyDatabase(dbName, version = 20) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS products(
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    barcode TEXT NOT NULL,
                    productName TEXT
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO products(id, barcode, productName) VALUES (1, 'task139', 'Preserved')")
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 21) { database, oldVersion, newVersion ->
            assertEquals(20, oldVersion)
            assertEquals(21, newVersion)
            AppDatabase.MIGRATION_20_21.migrate(database)
        }

        assertEquals("21", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "business_data_scope_binding"))
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM business_data_scope_binding"))
        assertEquals("Preserved", querySingleValue(migrated, "SELECT productName FROM products WHERE id = 1"))
        migrated.close()
    }

    @Test
    fun `migration 21 to 22 adds empty recovery journal baseline and manifest preserving device`() = runTest {
        val dbName = "task139-migration-21-22-recovery-journal.db"
        createLegacyDatabase(dbName, version = 21) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sync_event_device_state(
                    id INTEGER NOT NULL PRIMARY KEY,
                    deviceId TEXT NOT NULL,
                    createdAtMs INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO sync_event_device_state(id, deviceId, createdAtMs) " +
                    "VALUES (1, 'device-task139-preserved', 139)"
            )
        }

        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 22) {
                database, oldVersion, newVersion ->
            assertEquals(21, oldVersion)
            assertEquals(22, newVersion)
            AppDatabase.MIGRATION_21_22.migrate(database)
        }

        assertEquals("22", querySingleValue(migrated, "PRAGMA user_version"))
        assertTrue(tableExists(migrated, "sync_recovery_journal"))
        assertTrue(tableExists(migrated, "sync_recovery_baseline"))
        assertTrue(tableExists(migrated, "sync_recovery_manifest"))
        assertTrue(columnExists(migrated, "sync_recovery_journal", "authorizationMode"))
        assertTrue(columnExists(migrated, "sync_recovery_journal", "runId"))
        assertTrue(columnExists(migrated, "sync_recovery_manifest", "payloadDigest"))
        assertTrue(
            indexExists(
                migrated,
                "index_sync_recovery_manifest_generationId_domain_idLine"
            )
        )
        listOf(
            "NULL IS NULL OR idLine > NULL",
            "'id-before' IS NULL OR idLine > 'id-before'"
        ).forEach { cursorPredicate ->
            val plan = buildList {
                migrated.query(
                    """
                    EXPLAIN QUERY PLAN
                    SELECT * FROM sync_recovery_manifest
                    WHERE generationId = 'run-139' AND domain = 'images'
                      AND ($cursorPredicate)
                    ORDER BY idLine
                    LIMIT 250
                    """.trimIndent()
                ).use { cursor ->
                    val detail = cursor.getColumnIndexOrThrow("detail")
                    while (cursor.moveToNext()) add(cursor.getString(detail))
                }
            }
            assertTrue(
                plan.toString(),
                plan.any {
                    it.contains(
                        "index_sync_recovery_manifest_generationId_domain_idLine"
                    )
                }
            )
            assertFalse(
                plan.toString(),
                plan.any { it.contains("TEMP B-TREE", ignoreCase = true) }
            )
        }
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM sync_recovery_journal"))
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM sync_recovery_baseline"))
        assertEquals(0, queryCount(migrated, "SELECT COUNT(*) FROM sync_recovery_manifest"))
        assertEquals(
            "device-task139-preserved",
            querySingleValue(migrated, "SELECT deviceId FROM sync_event_device_state WHERE id = 1")
        )
        migrated.execSQL(
            """
            INSERT INTO sync_recovery_journal(
                id, ownerHash, storeScope, shopId, deviceId, authorizationMode, runId,
                phase, reason, blockingEventId, attemptCount, createdAtMs, updatedAtMs,
                nextRetryAtMs, checkpointADigest, checkpointBDigest, stagingDatabaseName
            ) VALUES (
                1, 'owner-hash', 'shop:fixture', 'fixture', 'device-task139-preserved',
                'mismatch_replace_confirmed', 'run-139', 'staging', 'fixture', 139,
                0, 1, 2, 3, 'a', 'b', 'stage.db'
            )
            """.trimIndent()
        )
        migrated.execSQL(
            """
            INSERT INTO sync_recovery_manifest(
                generationId, domain, remoteId, active, idLine, versionLine,
                identityLine, payloadDigest
            ) VALUES ('run-139', 'products', 'remote-139', 1, 'id', 'version', 'identity', 'payload')
            """.trimIndent()
        )
        assertEquals(
            "mismatch_replace_confirmed",
            querySingleValue(migrated, "SELECT authorizationMode FROM sync_recovery_journal WHERE id = 1")
        )
        assertEquals(
            "run-139",
            querySingleValue(migrated, "SELECT runId FROM sync_recovery_journal WHERE id = 1")
        )
        assertEquals(
            "payload",
            querySingleValue(
                migrated,
                "SELECT payloadDigest FROM sync_recovery_manifest WHERE generationId = 'run-139'"
            )
        )
        migrated.close()
    }

    @Test
    fun `146 exported v22 and candidate v23 preserve price bridges and ambiguous work on disk`() = runTest {
        for (version in listOf(22, 23)) {
            val name = "task146-$version-reopen.db"
            val file = File("schemas/${AppDatabase::class.java.name}/$version.json")
            val schema = org.json.JSONObject(file.readText()).getJSONObject("database")
            assertEquals(version, schema.getInt("version"))
            val body = """{"version":1,"kind":"PATCH_CONDITIONAL","retailPrice":1850}"""
            createLegacyDatabase(name, version) { sql ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val table = entities.getJSONObject(i)
                    fun execute(template: String) {
                        sql.execSQL(template.replace("\${TABLE_NAME}", table.getString("tableName")))
                    }
                    execute(table.getString("createSql"))
                    val indices = table.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) execute(indices.getJSONObject(j).getString("createSql"))
                }
                val views = schema.getJSONArray("views")
                for (i in 0 until views.length()) {
                    val view = views.getJSONObject(i)
                    sql.execSQL(view.getString("createSql").replace("\${VIEW_NAME}", view.getString("viewName")))
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
                sql.execSQL("INSERT INTO products(id, barcode, retailPrice, stockQuantity) VALUES(7,'000010',1850,4.125)")
                sql.execSQL("INSERT INTO product_remote_refs(productId,remoteId,localChangeRevision,lastSyncedLocalRevision,localChangedFields) VALUES(7,'product',5,4,'retailprice')")
                sql.execSQL("INSERT INTO product_prices(id,productId,type,price,effectiveAt,createdAt) VALUES(9,7,'RETAIL',1650,'2026-01-10 00:00:00','2026-01-10 00:00:00')")
                sql.execSQL("INSERT INTO product_price_remote_refs(productPriceId,remoteId) VALUES(9,'price')")
                sql.execSQL("INSERT INTO pending_catalog_tombstones(entityType,remoteId,enqueuedAtMs,attemptCount) VALUES('PRODUCT','old',12,3)")
                sql.execSQL("INSERT INTO sync_event_outbox(ownerUserId,storeScope,domain,eventType,clientEventId,changedCount,entityIdsJson,metadataJson,createdAtMs,attemptCount,lastErrorType) " +
                    "VALUES('owner','shop','PATCH_CONDITIONAL','LOCAL_BUSINESS_WRITE_V1','key',1,'[]',?,50,2,'business_write_conditional_replay_unconfirmed')",
                    arrayOf(body))
            }
            repeat(2) {
                val db = openMigratedDatabase(name)
                assertEquals("23", querySingleValue(db, "PRAGMA user_version"))
                assertEquals("1", querySingleValue(db, """SELECT count(*) FROM products p
                    JOIN product_remote_refs r ON r.productId=p.id JOIN product_prices h ON h.productId=p.id
                    JOIN product_price_remote_refs pr ON pr.productPriceId=h.id
                    WHERE p.barcode='000010' AND p.retailPrice=1850 AND p.stockQuantity=4.125 AND h.price=1650
                    AND h.effectiveAt='2026-01-10 00:00:00' AND pr.remoteId='price' AND r.remoteId='product'
                    AND r.localChangeRevision=5 AND r.lastSyncedLocalRevision=4 AND r.remoteUpdatedAt IS NULL"""))
                assertEquals(body, querySingleValue(db, """SELECT metadataJson FROM sync_event_outbox
                    WHERE clientEventId='key' AND attemptCount=2 AND lastErrorType='business_write_conditional_replay_unconfirmed'"""))
                assertEquals("1", querySingleValue(db, """SELECT count(*) FROM pending_catalog_tombstones
                    WHERE remoteId='old' AND attemptCount=3 AND expectedUpdatedAt IS NULL AND archiveBlock IS NULL"""))
                db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                db.close()
            }
        }
    }

    @Test
    fun `migration 22 to 23 retains legacy tombstones without inventing a version`() = runTest {
        val dbName = "archive-version-22-23.db"
        createLegacyDatabase(dbName, version = 22) { db ->
            db.execSQL("CREATE TABLE pending_catalog_tombstones (id INTEGER PRIMARY KEY, entityType TEXT, remoteId TEXT, enqueuedAtMs INTEGER, attemptCount INTEGER)")
            db.execSQL("INSERT INTO pending_catalog_tombstones VALUES (1,'PRODUCT','old',12,3)")
        }
        val migrated = openSupportMigratedDatabase(dbName, targetVersion = 23) { db, from, to ->
            assertEquals(22, from)
            assertEquals(23, to)
            AppDatabase.MIGRATION_22_23.migrate(db)
        }
        assertEquals("3", querySingleValue(migrated,
            "SELECT attemptCount FROM pending_catalog_tombstones WHERE id=1 AND remoteId='old' AND expectedUpdatedAt IS NULL AND archiveBlock IS NULL"))
        migrated.close()
    }

    @Test
    fun `production migration registry is contiguous forward-only through 22 to 23`() {
        val registeredPaths = AppDatabase.PRODUCTION_MIGRATIONS.map { migration ->
            migration.startVersion to migration.endVersion
        }

        assertEquals(
            (1 until 23).map { version -> version to version + 1 },
            registeredPaths
        )
        assertTrue(registeredPaths.contains(20 to 21))
        assertTrue(registeredPaths.contains(21 to 22))
        assertFalse(registeredPaths.any { (start, end) -> start >= end })
        assertFalse(registeredPaths.contains(22 to 21))
    }

    @Test
    fun `fresh current schema opens and Options status DAO queries execute`() = runTest {
        val db = openFreshDatabase("p05-current-schema-options-status.db")

        assertEquals("23", querySingleValue(db, "PRAGMA user_version"))
        assertEquals(0, db.productDao().count())
        assertEquals(0, db.supplierDao().count())
        assertEquals(0, db.categoryDao().count())
        assertEquals(0, db.productPriceDao().countAll())
        assertEquals(0, db.historyEntryDao().countUserVisible())

        assertEquals(0, db.pendingCatalogTombstoneDao().count())
        assertEquals(0, db.productPriceDao().countPriceRowsPendingPriceBridge())
        assertEquals(0, db.productPriceDao().countPriceRowsWithoutProductRemote())
        assertEquals(0, db.supplierRemoteRefDao().countLocalRowsMissingRemoteRef())
        assertEquals(0, db.categoryRemoteRefDao().countLocalRowsMissingRemoteRef())
        assertEquals(0, db.productRemoteRefDao().countLocalRowsMissingRemoteRef())
        assertTrue(db.historyEntryDao().getUserVisibleSessionPushCandidateUids().isEmpty())
        assertEquals(0, db.syncEventOutboxDao().countPendingForScope("p05-owner", "shop:p05"))
        assertEquals(0, db.syncEventOutboxDao().countAll())
        assertEquals(null, db.businessDataScopeBindingDao().get())
        assertEquals(null, db.syncRecoveryJournalDao().get())
        assertEquals(null, db.syncRecoveryBaselineDao().get())
        assertEquals(0, db.syncRecoveryManifestDao().count("unused", "products"))
    }

    @Test
    fun `production builder rejects a future schema without destructive downgrade`() {
        val dbName = "p05-future-schema-no-destructive-downgrade.db"
        val current = openFreshDatabase(dbName)
        current.openHelper.writableDatabase.execSQL(
            "INSERT INTO products(barcode, productName) VALUES ('p05-sentinel', 'Preserve me')"
        )
        current.close()
        openedDatabases.remove(current)

        SQLiteDatabase.openDatabase(
            app.getDatabasePath(dbName).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use { database ->
            database.version = 24
        }

        val failure = runCatching {
            openDatabase(dbName) {
                addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray())
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(
            generateSequence(failure) { throwable -> throwable.cause }
                .any { throwable ->
                    throwable is IllegalStateException &&
                        throwable.message.orEmpty().contains("migration", ignoreCase = true)
                }
        )

        SQLiteDatabase.openDatabase(
            app.getDatabasePath(dbName).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use { database ->
            assertEquals(24, database.version)
            database.rawQuery(
                "SELECT productName FROM products WHERE barcode = 'p05-sentinel'",
                null
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Preserve me", cursor.getString(0))
            }
        }
    }

    private fun openMigratedDatabase(name: String): AppDatabase =
        openDatabase(name) {
            addMigrations(*AppDatabase.PRODUCTION_MIGRATIONS.toTypedArray())
        }

    private fun openSupportMigratedDatabase(
        name: String,
        targetVersion: Int,
        onUpgrade: (SupportSQLiteDatabase, Int, Int) -> Unit
    ): SupportSQLiteDatabase {
        trackDatabase(name)
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(app)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(targetVersion) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit

                    override fun onConfigure(db: SupportSQLiteDatabase) {
                        db.execSQL("PRAGMA foreign_keys = ON")
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int
                    ) {
                        onUpgrade(db, oldVersion, newVersion)
                    }
                }
            )
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        openedSupportHelpers += helper
        return helper.writableDatabase
    }

    private fun openFreshDatabase(name: String): AppDatabase =
        openDatabase(name, resetBeforeOpen = true) {}

    private fun openDatabase(
        name: String,
        resetBeforeOpen: Boolean = false,
        configure: androidx.room.RoomDatabase.Builder<AppDatabase>.() -> Unit
    ): AppDatabase {
        if (resetBeforeOpen) {
            resetDatabase(name)
        } else {
            trackDatabase(name)
        }
        val db = Room.databaseBuilder(app, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .apply(configure)
            .build()
        openedDatabases += db
        db.openHelper.writableDatabase
        return db
    }

    private fun resetDatabase(name: String) {
        trackDatabase(name)
        app.deleteDatabase(name)
        deleteSidecar("${name}-wal")
        deleteSidecar("${name}-shm")
    }

    private fun trackDatabase(name: String) {
        databaseNames += name
    }

    private fun deleteSidecar(fileName: String) {
        val file = File(app.getDatabasePath(fileName).path)
        if (file.exists()) {
            file.delete()
        }
    }

    private fun tableExists(db: AppDatabase, table: String): Boolean =
        queryCount(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$table'"
        ) == 1

    private fun tableExists(db: SupportSQLiteDatabase, table: String): Boolean =
        queryCount(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$table'"
        ) == 1

    private fun indexExists(db: SupportSQLiteDatabase, index: String): Boolean =
        queryCount(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = '$index'"
        ) == 1

    private fun columnExists(db: SupportSQLiteDatabase, table: String, column: String): Boolean =
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == column) {
                    return@use true
                }
            }
            false
        }

    private fun viewExists(db: AppDatabase, view: String): Boolean =
        queryCount(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'view' AND name = '$view'"
        ) == 1

    private fun viewSql(db: AppDatabase, view: String): String =
        querySingleValue(
            db,
            "SELECT sql FROM sqlite_master WHERE type = 'view' AND name = '$view'"
        )

    private fun queryCount(db: AppDatabase, sql: String): Int =
        db.openHelper.writableDatabase.query(sql).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    private fun queryCount(db: SupportSQLiteDatabase, sql: String): Int =
        db.query(sql).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    private fun querySingleValue(db: AppDatabase, sql: String): String =
        db.openHelper.writableDatabase.query(sql).use { cursor ->
            cursor.moveToFirst()
            cursor.getString(0)
        }

    private fun querySingleValue(db: SupportSQLiteDatabase, sql: String): String =
        db.query(sql).use { cursor ->
            cursor.moveToFirst()
            cursor.getString(0)
        }

    private fun queryNullableSingleValue(db: SupportSQLiteDatabase, sql: String): String? =
        db.query(sql).use { cursor ->
            cursor.moveToFirst()
            cursor.getString(0)
        }

    private fun querySingleRow(db: AppDatabase, sql: String): Map<String, String> =
        db.openHelper.writableDatabase.query(sql).use { cursor ->
            cursor.moveToFirst()
            buildMap {
                repeat(cursor.columnCount) { index ->
                    put(cursor.getColumnName(index), cursor.getString(index) ?: "")
                }
            }
        }

    private fun tableInfo(db: AppDatabase, table: String): List<ColumnSnapshot> =
        db.openHelper.writableDatabase.query("PRAGMA table_info(`$table`)").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ColumnSnapshot(
                            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
                            type = cursor.getString(cursor.getColumnIndexOrThrow("type")),
                            notNull = cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) == 1,
                            defaultValue = cursor.getString(cursor.getColumnIndexOrThrow("dflt_value")),
                            pk = cursor.getInt(cursor.getColumnIndexOrThrow("pk"))
                        )
                    )
                }
            }
        }

    private fun columnShape(db: AppDatabase, table: String): List<ColumnShape> =
        tableInfo(db, table)
            .map { ColumnShape(name = it.name, type = it.type, notNull = it.notNull, pk = it.pk) }
            .sortedBy { it.name }

    private fun indexInfo(db: AppDatabase, table: String): List<IndexSnapshot> =
        db.openHelper.writableDatabase.query("PRAGMA index_list(`$table`)").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val indexName = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    add(
                        IndexSnapshot(
                            name = indexName,
                            unique = cursor.getInt(cursor.getColumnIndexOrThrow("unique")) == 1,
                            columns = db.openHelper.writableDatabase
                                .query("PRAGMA index_info(`$indexName`)")
                                .use { indexCursor ->
                                    buildList {
                                        while (indexCursor.moveToNext()) {
                                            add(indexCursor.getString(indexCursor.getColumnIndexOrThrow("name")))
                                        }
                                    }
                                }
                        )
                    )
                }
            }.sortedBy { it.name }
        }

    private fun indexInfo(db: SupportSQLiteDatabase, table: String): List<IndexSnapshot> =
        db.query("PRAGMA index_list(`$table`)").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val indexName = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    add(
                        IndexSnapshot(
                            name = indexName,
                            unique = cursor.getInt(cursor.getColumnIndexOrThrow("unique")) == 1,
                            columns = db.query("PRAGMA index_info(`$indexName`)").use { indexCursor ->
                                buildList {
                                    while (indexCursor.moveToNext()) {
                                        add(indexCursor.getString(indexCursor.getColumnIndexOrThrow("name")))
                                    }
                                }
                            }
                        )
                    )
                }
            }.sortedBy { it.name }
        }

    private data class ColumnSnapshot(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val defaultValue: String?,
        val pk: Int
    )

    private data class ColumnShape(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val pk: Int
    )

    private data class IndexSnapshot(
        val name: String,
        val unique: Boolean,
        val columns: List<String>
    )
}
