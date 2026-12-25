package com.example.merchandisecontrolsplitview.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

// 1. Aggiungi Category::class alla lista delle entità.
// 2. Incrementa la versione a 4.
@Database(
    entities = [
        Product::class,
        Supplier::class,
        Category::class,
        HistoryEntry::class,
        ProductPrice::class,
        HistoryEntryRemoteRef::class,
        SupplierRemoteRef::class,
        CategoryRemoteRef::class,
        ProductRemoteRef::class,
        ProductPriceRemoteRef::class,
        PendingCatalogTombstone::class,
        SyncEventWatermark::class,
        SyncEventDeviceState::class,
        SyncEventOutboxEntry::class,
        SyncEventApplyStatus::class,
        BusinessDataScopeBinding::class,
        SyncRecoveryJournal::class,
        SyncRecoveryBaseline::class,
        SyncRecoveryManifestRow::class
    ],
    views = [ProductPriceSummary::class],
    version = 23,
    exportSchema = true
)
@TypeConverters(HistoryEntryConverters::class)
abstract class AppDatabase : RoomDatabase() {
    // Process-local priority only; never grants scope access or caches a receipt.
    internal val ordinaryNoWorkReceiptPriority = OrdinaryNoWorkReceiptPriority()

    // Staging and in-memory databases never share the ordinary store witness.
    internal var ordinaryLocalQualification: OrdinaryLocalStoreQualification? = null

    abstract fun productDao(): ProductDao
    abstract fun supplierDao(): SupplierDao
    abstract fun historyEntryDao(): HistoryEntryDao
    abstract fun categoryDao(): CategoryDao
    abstract fun productPriceDao(): ProductPriceDao
    abstract fun historyEntryRemoteRefDao(): HistoryEntryRemoteRefDao
    abstract fun supplierRemoteRefDao(): SupplierRemoteRefDao
    abstract fun categoryRemoteRefDao(): CategoryRemoteRefDao
    abstract fun productRemoteRefDao(): ProductRemoteRefDao
    abstract fun productPriceRemoteRefDao(): ProductPriceRemoteRefDao
    abstract fun pendingCatalogTombstoneDao(): PendingCatalogTombstoneDao
    abstract fun syncEventWatermarkDao(): SyncEventWatermarkDao
    abstract fun syncEventDeviceStateDao(): SyncEventDeviceStateDao
    abstract fun syncEventOutboxDao(): SyncEventOutboxDao
    abstract fun syncEventApplyStatusDao(): SyncEventApplyStatusDao
    abstract fun businessDataScopeBindingDao(): BusinessDataScopeBindingDao
    abstract fun syncRecoveryJournalDao(): SyncRecoveryJournalDao
    abstract fun syncRecoveryBaselineDao(): SyncRecoveryBaselineDao
    abstract fun syncRecoveryManifestDao(): SyncRecoveryManifestDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) { override fun migrate(db: SupportSQLiteDatabase) {} }
        val MIGRATION_2_3 = object : Migration(2, 3) { override fun migrate(db: SupportSQLiteDatabase) {} }
        val MIGRATION_3_4 = object : Migration(3, 4) { override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL COLLATE NOCASE)""")
            db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_categories_name` ON `categories` (`name`)""")
            db.execSQL("ALTER TABLE products ADD COLUMN categoryId INTEGER")
            db.execSQL("ALTER TABLE HistoryEntry ADD COLUMN category TEXT NOT NULL DEFAULT ''")
        } }
        val MIGRATION_4_5 = object : Migration(4, 5) { override fun migrate(db: SupportSQLiteDatabase) {
            db.normalizeHistoryEntriesTableName()
            db.execSQL("""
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
            """.trimIndent())
            db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)""")
            db.execSQL("""CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)""")
        } }

        // 5 → 6: ricrea products con FK/indici coerenti e mantiene i campi old* attesi da schema/entity
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.rebuildProductsToCurrentSchema()
                db.normalizeProductPricesIndices()
                db.recreateProductPriceSummaryView()
            }
        }

        // 6 → 7: formalizza lo schema Room aggiornato e riallinea i DB v6 esistenti senza fallback distruttivi
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.normalizeHistoryEntriesTableName()
                db.rebuildProductsToCurrentSchema()
                db.normalizeProductPricesIndices()
                db.recreateProductPriceSummaryView()
            }
        }

        // 7 → 8: aggiunge la tabella bridge locale per identità remota stabile (DEC-017 / task 007).
        // Non tocca history_entries né la navigation esistente.
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `history_entry_remote_refs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `historyEntryUid` INTEGER NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        FOREIGN KEY(`historyEntryUid`) REFERENCES `history_entries`(`uid`) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_historyEntryUid`
                    ON `history_entry_remote_refs` (`historyEntryUid`)
                """.trimIndent())
            }
        }

        // 8 → 9: aggiunge indice unico su remoteId nel bridge per garantire dedup affidabile
        // a livello DB (task 008 / pull remoto controllato). Non tocca history_entries né navigation.
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_history_entry_remote_refs_remoteId`
                    ON `history_entry_remote_refs` (`remoteId`)
                """.trimIndent())
            }
        }

        // 9 → 10: aggiunge colonne sync state al bridge (task 009 / baseline conflitti).
        // Traccia revisione locale e stato ultimo apply remoto per state machine per-record.
        // Non tocca history_entries né la navigation esistente.
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history_entry_remote_refs ADD COLUMN localChangeRevision INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE history_entry_remote_refs ADD COLUMN lastSyncedLocalRevision INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE history_entry_remote_refs ADD COLUMN lastRemoteAppliedAt INTEGER")
                db.execSQL("ALTER TABLE history_entry_remote_refs ADD COLUMN lastRemotePayloadFingerprint TEXT")
            }
        }

        // 10 → 11: bridge catalogo (task 013 / DEC-020). Nessun cambio a entities core catalogo.
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `supplier_remote_refs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `supplierId` INTEGER NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        `localChangeRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastSyncedLocalRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastRemoteAppliedAt` INTEGER,
                        `lastRemotePayloadFingerprint` TEXT,
                        FOREIGN KEY(`supplierId`) REFERENCES `suppliers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_supplier_remote_refs_supplierId`
                    ON `supplier_remote_refs` (`supplierId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_supplier_remote_refs_remoteId`
                    ON `supplier_remote_refs` (`remoteId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `category_remote_refs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `categoryId` INTEGER NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        `localChangeRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastSyncedLocalRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastRemoteAppliedAt` INTEGER,
                        `lastRemotePayloadFingerprint` TEXT,
                        FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_category_remote_refs_categoryId`
                    ON `category_remote_refs` (`categoryId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_category_remote_refs_remoteId`
                    ON `category_remote_refs` (`remoteId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `product_remote_refs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `productId` INTEGER NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        `localChangeRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastSyncedLocalRevision` INTEGER NOT NULL DEFAULT 0,
                        `lastRemoteAppliedAt` INTEGER,
                        `lastRemotePayloadFingerprint` TEXT,
                        FOREIGN KEY(`productId`) REFERENCES `products`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_product_remote_refs_productId`
                    ON `product_remote_refs` (`productId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_product_remote_refs_remoteId`
                    ON `product_remote_refs` (`remoteId`)
                    """.trimIndent()
                )
            }
        }

        // 11 → 12: bridge storico prezzi cloud (task 016 / DEC-021). Tabella vuota; nessun backfill dati.
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `product_price_remote_refs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `productPriceId` INTEGER NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        FOREIGN KEY(`productPriceId`) REFERENCES `product_prices`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_product_price_remote_refs_productPriceId`
                    ON `product_price_remote_refs` (`productPriceId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_product_price_remote_refs_remoteId`
                    ON `product_price_remote_refs` (`remoteId`)
                    """.trimIndent()
                )
            }
        }

        // 12 → 13: coda tombstone catalogo offline-first (task 019)
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_catalog_tombstones` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        `enqueuedAtMs` INTEGER NOT NULL,
                        `attemptCount` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_pending_catalog_tombstones_entity_remote`
                    ON `pending_catalog_tombstones` (`entityType`, `remoteId`)
                    """.trimIndent()
                )
            }
        }

        // 13 → 14: nome sessione user-facing persistito (task 040).
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history_entries ADD COLUMN displayName TEXT NOT NULL DEFAULT ''")
            }
        }

        // 14 -> 15: stato locale per sync_events 045 (watermark owner-scoped, device id, outbox emit).
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_event_watermarks` (
                        `ownerUserId` TEXT NOT NULL,
                        `storeScope` TEXT NOT NULL,
                        `lastSyncEventId` INTEGER NOT NULL,
                        PRIMARY KEY(`ownerUserId`, `storeScope`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_event_device_state` (
                        `id` INTEGER NOT NULL,
                        `deviceId` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_event_outbox` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `ownerUserId` TEXT NOT NULL,
                        `storeScope` TEXT NOT NULL,
                        `domain` TEXT NOT NULL,
                        `eventType` TEXT NOT NULL,
                        `source` TEXT,
                        `sourceDeviceId` TEXT,
                        `batchId` TEXT,
                        `clientEventId` TEXT NOT NULL,
                        `changedCount` INTEGER NOT NULL,
                        `entityIdsJson` TEXT NOT NULL,
                        `metadataJson` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `attemptCount` INTEGER NOT NULL DEFAULT 0,
                        `lastAttemptAtMs` INTEGER,
                        `lastErrorType` TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_event_outbox_ownerUserId_clientEventId`
                    ON `sync_event_outbox` (`ownerUserId`, `clientEventId`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_sync_event_outbox_ownerUserId_createdAtMs`
                    ON `sync_event_outbox` (`ownerUserId`, `createdAtMs`)
                    """.trimIndent()
                )
            }
        }

        // 15 -> 16: conserva `updated_at` remoto catalogo nei bridge locali.
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE supplier_remote_refs ADD COLUMN remoteUpdatedAt TEXT")
                db.execSQL("ALTER TABLE category_remote_refs ADD COLUMN remoteUpdatedAt TEXT")
                db.execSQL("ALTER TABLE product_remote_refs ADD COLUMN remoteUpdatedAt TEXT")
            }
        }

        // 16 -> 17: tombstone locale History per propagare delete cloud.
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history_entries ADD COLUMN deletedAt TEXT")
            }
        }

        // 17 -> 18: field mask locale per patch-only product push (TASK-134).
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE product_remote_refs ADD COLUMN localChangedFields TEXT")
                db.execSQL(
                    """
                    UPDATE product_remote_refs
                    SET localChangedFields = '__all__'
                    WHERE localChangeRevision > lastSyncedLocalRevision
                      AND localChangedFields IS NULL
                    """.trimIndent()
                )
            }
        }

        // 18 -> 19: stato persistente apply/dead-letter per sync_events inbound.
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_event_apply_status` (
                        `owner_user_id` TEXT NOT NULL,
                        `store_scope` TEXT NOT NULL,
                        `event_id` INTEGER NOT NULL,
                        `shop_id` TEXT,
                        `domain` TEXT NOT NULL,
                        `entity_type` TEXT,
                        `entity_ids_json` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `reason` TEXT,
                        `attempt_count` INTEGER NOT NULL,
                        `last_attempt_at_ms` INTEGER NOT NULL,
                        `next_retry_at_ms` INTEGER,
                        `correlation_id` TEXT,
                        `client_event_id` TEXT,
                        `remote_created_at` TEXT,
                        PRIMARY KEY(`owner_user_id`, `store_scope`, `event_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_sync_event_apply_status_owner_user_id_store_scope_status`
                    ON `sync_event_apply_status` (`owner_user_id`, `store_scope`, `status`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_sync_event_apply_status_owner_user_id_store_scope_next_retry_at_ms`
                    ON `sync_event_apply_status` (`owner_user_id`, `store_scope`, `next_retry_at_ms`)
                    """.trimIndent()
                )
            }
        }

        // 19 -> 20: solo UUID/timestamp dell'immagine primaria; nessun byte, path o URL.
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE products ADD COLUMN primaryImageVersionId TEXT")
                db.execSQL("ALTER TABLE products ADD COLUMN primaryImageUpdatedAt TEXT")
            }
        }

        // 20 -> 21: binding account/shop single-row, atomico con il cache business Room.
        // La migration non adotta dati esistenti: il primo avvio decide fail-closed
        // usando il binding legacy autorevole oppure i conteggi globali del DB.
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `business_data_scope_binding` (
                        `id` INTEGER NOT NULL,
                        `ownerHash` TEXT NOT NULL,
                        `storeId` TEXT NOT NULL,
                        `localStoreId` TEXT NOT NULL,
                        `syncProtocolVersion` INTEGER NOT NULL,
                        `schemaVersion` INTEGER NOT NULL,
                        `storeEpoch` INTEGER NOT NULL,
                        `boundAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        // 21 -> 22: journal durevole del recovery verificato. Nessun dato business,
        // binding o device identity viene modificato dalla migration.
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_recovery_journal` (
                        `id` INTEGER NOT NULL,
                        `ownerHash` TEXT NOT NULL,
                        `storeScope` TEXT NOT NULL,
                        `shopId` TEXT,
                        `deviceId` TEXT NOT NULL,
                        `authorizationMode` TEXT NOT NULL,
                        `runId` TEXT,
                        `phase` TEXT NOT NULL,
                        `reason` TEXT NOT NULL,
                        `blockingEventId` INTEGER,
                        `attemptCount` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        `nextRetryAtMs` INTEGER,
                        `checkpointADigest` TEXT,
                        `checkpointBDigest` TEXT,
                        `stagingDatabaseName` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_recovery_baseline` (
                        `id` INTEGER NOT NULL,
                        `generationId` TEXT NOT NULL,
                        `ownerHash` TEXT NOT NULL,
                        `storeScope` TEXT NOT NULL,
                        `shopId` TEXT NOT NULL,
                        `deviceId` TEXT NOT NULL,
                        `scopeKind` TEXT NOT NULL,
                        `scopeKey` TEXT NOT NULL,
                        `checkpointJson` TEXT NOT NULL,
                        `activatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_recovery_manifest` (
                        `generationId` TEXT NOT NULL,
                        `domain` TEXT NOT NULL,
                        `remoteId` TEXT NOT NULL,
                        `active` INTEGER NOT NULL,
                        `idLine` TEXT NOT NULL,
                        `versionLine` TEXT NOT NULL,
                        `identityLine` TEXT,
                        `payloadDigest` TEXT,
                        PRIMARY KEY(`generationId`, `domain`, `remoteId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS
                    `index_sync_recovery_manifest_generationId_domain_idLine`
                    ON `sync_recovery_manifest` (`generationId`, `domain`, `idLine`)
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_catalog_tombstones ADD COLUMN expectedUpdatedAt TEXT")
                db.execSQL("ALTER TABLE pending_catalog_tombstones ADD COLUMN archiveBlock TEXT")
            }
        }

        internal val PRODUCTION_MIGRATIONS: List<Migration> = listOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23
        )

        fun getDatabase(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: openOrdinaryDatabase(context.applicationContext).also { INSTANCE = it }
            }

        internal fun openOrdinaryDatabase(context: Context, name: String = "app_database"): AppDatabase {
            val qualification = OrdinaryLocalStoreQualification(
                context.getDatabasePath(name), File(context.noBackupFilesDir, "qualification-witnesses")
            )
            return Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(*PRODUCTION_MIGRATIONS.toTypedArray())
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        qualification.bindOpenedStore(db.path)
                    }
                })
                .build().also { it.ordinaryLocalQualification = qualification }
        }

        private fun SupportSQLiteDatabase.hasTable(name: String): Boolean =
            query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$name' LIMIT 1").use { cursor ->
                cursor.moveToFirst()
            }

        private fun SupportSQLiteDatabase.hasColumn(tableName: String, columnName: String): Boolean =
            query("PRAGMA table_info(`$tableName`)").use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == columnName) {
                        return@use true
                    }
                }
                false
            }

        private fun SupportSQLiteDatabase.normalizeHistoryEntriesTableName() {
            if (hasTable("HistoryEntry") && !hasTable("history_entries")) {
                execSQL("ALTER TABLE HistoryEntry RENAME TO history_entries")
            }
        }

        private fun SupportSQLiteDatabase.rebuildProductsToCurrentSchema() {
            val oldPurchasePriceSelect =
                if (hasColumn("products", "oldPurchasePrice")) "oldPurchasePrice" else "NULL"
            val oldRetailPriceSelect =
                if (hasColumn("products", "oldRetailPrice")) "oldRetailPrice" else "NULL"
            val categoryIdSelect =
                if (hasColumn("products", "categoryId")) "categoryId" else "NULL"

            execSQL("""
                CREATE TABLE IF NOT EXISTS products_new (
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
            """.trimIndent())
            execSQL("""
                INSERT INTO products_new (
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
                )
                SELECT
                    id,
                    barcode,
                    itemNumber,
                    productName,
                    secondProductName,
                    purchasePrice,
                    retailPrice,
                    $oldPurchasePriceSelect,
                    $oldRetailPriceSelect,
                    supplierId,
                    $categoryIdSelect,
                    stockQuantity
                FROM products
            """.trimIndent())
            execSQL("DROP TABLE products")
            execSQL("ALTER TABLE products_new RENAME TO products")
            execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_products_barcode ON products(barcode)")
            execSQL("CREATE INDEX IF NOT EXISTS index_products_supplierId ON products(supplierId)")
            execSQL("CREATE INDEX IF NOT EXISTS index_products_categoryId ON products(categoryId)")
        }

        private fun SupportSQLiteDatabase.normalizeProductPricesIndices() {
            execSQL("DROP INDEX IF EXISTS idx_prices_unique")
            execSQL("DROP INDEX IF EXISTS idx_prices_lookup")
            execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_product_prices_productId_type_effectiveAt ON product_prices(productId,type,effectiveAt)")
            execSQL("CREATE INDEX IF NOT EXISTS index_product_prices_productId_type_createdAt ON product_prices(productId,type,createdAt)")
        }

        private fun SupportSQLiteDatabase.recreateProductPriceSummaryView() {
            execSQL("DROP VIEW IF EXISTS product_price_summary")
            execSQL("CREATE VIEW `product_price_summary` AS $PRODUCT_PRICE_SUMMARY_QUERY")
        }
    }
}
