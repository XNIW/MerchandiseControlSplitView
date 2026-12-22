package com.example.merchandisecontrolsplitview.data

import androidx.paging.PagingSource
import androidx.room.*
import kotlinx.coroutines.flow.Flow

private const val CURRENT_PRODUCT_DETAILS = """
    SELECT p.*, s.name AS supplier_name, c.name AS category_name,
           NULL AS lastPurchase, NULL AS prevPurchase, NULL AS lastRetail, NULL AS prevRetail
    FROM products p
    LEFT JOIN suppliers s ON p.supplierId = s.id
    LEFT JOIN categories c ON p.categoryId = c.id
"""

private const val PRODUCT_SEARCH_FILTER = """
    (:filter IS NULL
       OR p.barcode LIKE '%' || :filter || '%'
       OR p.productName LIKE '%' || :filter || '%'
       OR p.secondProductName LIKE '%' || :filter || '%'
       OR s.name LIKE '%' || :filter || '%'
       OR p.itemNumber LIKE '%' || :filter || '%'
       OR c.name LIKE '%' || :filter || '%')
"""

@Dao
interface ProductDao {

    /**
     * Recupera una lista paginata di prodotti, filtrabile per barcode, nome, fornitore o codice articolo.
     * @param filter La stringa di ricerca. Se null, restituisce tutti i prodotti.
     * @return Un PagingSource per l'integrazione con la libreria Paging 3.
     */
    @Query("""
    SELECT p.* 
    FROM products p
    LEFT JOIN suppliers s ON p.supplierId = s.id
    LEFT JOIN categories c ON p.categoryId = c.id
    WHERE $PRODUCT_SEARCH_FILTER
    ORDER BY p.id ASC
""")
    fun getAllPaged(filter: String?): PagingSource<Int, Product>


    /**
     * Inserisce una lista di prodotti. Se un prodotto con lo stesso barcode esiste già,
     * viene sostituito (logica "upsert").
     * @param products La lista di prodotti da inserire/aggiornare.
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(products: List<Product>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(product: Product)

    @Update
    suspend fun update(product: Product)

    @Delete
    suspend fun delete(product: Product)

    /**
     * Aggiorna una lista di prodotti esistenti.
     * @param products La lista di prodotti da aggiornare.
     */
    @Update
    suspend fun updateAll(products: List<Product>)

    /**
     * Trova un prodotto specifico tramite il suo barcode.
     * @param barcode Il barcode univoco del prodotto da cercare.
     * @return Il prodotto trovato, o null se non esiste.
     */
    @Query("SELECT * FROM products WHERE barcode = :barcode LIMIT 1")
    suspend fun findByBarcode(barcode: String): Product?

    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON p.supplierId = s.id
        LEFT JOIN categories c ON p.categoryId = c.id
        LEFT JOIN product_price_summary v ON v.productId = p.id
        WHERE p.barcode = :barcode
        LIMIT 1
    """)
    suspend fun findDetailsByBarcode(barcode: String): ProductWithDetails?

    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON p.supplierId = s.id
        LEFT JOIN categories c ON p.categoryId = c.id
        LEFT JOIN product_price_summary v ON v.productId = p.id
        WHERE p.id = :productId
        LIMIT 1
    """)
    suspend fun getDetailsById(productId: Long): ProductWithDetails?

    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON p.supplierId = s.id
        LEFT JOIN categories c ON p.categoryId = c.id
        LEFT JOIN product_price_summary v ON v.productId = p.id
        WHERE p.id IN (:productIds)
    """)
    suspend fun getDetailsByIds(productIds: List<Long>): List<ProductWithDetails>

    @Query(CURRENT_PRODUCT_DETAILS + " WHERE p.id IN (:productIds)")
    suspend fun getCurrentDetailsByIds(productIds: List<Long>): List<ProductWithDetails>

    @Query("SELECT * FROM product_price_summary WHERE productId = :productId")
    fun observePriceSummaryForProduct(productId: Long): Flow<ProductPriceSummary?>

    /**
     * Task 041 (hardening): match barcode tollerante a whitespace sul lato locale.
     * Coerente con la partial UNIQUE remota `(owner_user_id, barcode) WHERE deleted_at IS NULL`:
     * due device che importano lo stesso Excel con spazi accidentali ("12345 ") generano
     * la stessa chiave UNIQUE remota, ma `findByBarcode` esatto non match­erebbe il locale
     * con quel whitespace. Il chiamante normalizza con `trim()` Kotlin (unicode-aware).
     */
    @Query("SELECT * FROM products WHERE TRIM(barcode) = :trimmedBarcode LIMIT 1")
    suspend fun findByTrimmedBarcode(trimmedBarcode: String): Product?

    @Query("SELECT * FROM products WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): Product?

    /**
     * Recupera tutti i prodotti presenti nel database.
     * Utile per operazioni di confronto in memoria, come l'analisi pre-importazione.
     * @return Una lista di tutti i prodotti.
     */
    @Query("SELECT * FROM products")
    suspend fun getAll(): List<Product>

    @Query(
        """
        SELECT p.*,
               v.lastPurchase AS lastPurchase,
               v.lastRetail AS lastRetail,
               r.id AS ref_id,
               r.productId AS ref_productId,
               r.remoteId AS ref_remoteId,
               r.localChangeRevision AS ref_localChangeRevision,
               r.lastSyncedLocalRevision AS ref_lastSyncedLocalRevision,
               r.lastRemoteAppliedAt AS ref_lastRemoteAppliedAt,
               r.lastRemotePayloadFingerprint AS ref_lastRemotePayloadFingerprint,
               r.remoteUpdatedAt AS ref_remoteUpdatedAt,
               r.localChangedFields AS ref_localChangedFields
        FROM products p
        LEFT JOIN product_remote_refs r ON r.productId = p.id
        LEFT JOIN product_price_summary v ON v.productId = p.id
        WHERE r.id IS NULL
           OR r.lastRemoteAppliedAt IS NULL
           OR r.localChangeRevision > r.lastSyncedLocalRevision
        ORDER BY p.id ASC
        """
    )
    suspend fun getCatalogPushCandidates(): List<ProductCatalogPushCandidate>

    /** The caller supplies only revisions established by the strict local resolution ledger. */
    suspend fun getEffectiveCatalogPushCandidates(resolved: Set<Pair<String, Int>>): List<ProductCatalogPushCandidate> =
        getCatalogPushCandidates().filter { candidate -> candidate.remoteRef?.let {
            (it.remoteId to it.localChangeRevision) !in resolved
        } ?: true }


    @Query("SELECT id FROM products WHERE supplierId = :supplierId")
    suspend fun getIdsForSupplier(supplierId: Long): List<Long>

    @Query("SELECT id FROM products WHERE categoryId = :categoryId")
    suspend fun getIdsForCategory(categoryId: Long): List<Long>

    @Query("SELECT EXISTS(SELECT 1 FROM products LIMIT 1)")
    suspend fun hasCatalogRows(): Boolean

    @Query("SELECT COUNT(*) FROM products")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM products WHERE supplierId = :supplierId")
    suspend fun countLinkedToSupplier(supplierId: Long): Int

    @Query("SELECT COUNT(*) FROM products WHERE categoryId = :categoryId")
    suspend fun countLinkedToCategory(categoryId: Long): Int

    @Query("UPDATE products SET supplierId = :replacementId WHERE supplierId = :supplierId")
    suspend fun reassignSupplier(supplierId: Long, replacementId: Long): Int

    @Query("UPDATE products SET categoryId = :replacementId WHERE categoryId = :categoryId")
    suspend fun reassignCategory(categoryId: Long, replacementId: Long): Int

    @Query("UPDATE products SET supplierId = NULL WHERE supplierId = :supplierId")
    suspend fun clearSupplierAssignments(supplierId: Long): Int

    @Query("UPDATE products SET categoryId = NULL WHERE categoryId = :categoryId")
    suspend fun clearCategoryAssignments(categoryId: Long): Int

    /**
     * Riferimento immagine remoto-autoritativo. Non incrementa la revisione
     * catalogo locale e non entra nell'outbox prodotto.
     */
    @Query(
        """
        UPDATE products
        SET primaryImageVersionId = :versionId,
            primaryImageUpdatedAt = :updatedAt
        WHERE id = :productId
        """
    )
    suspend fun updateRemoteImageReference(
        productId: Long,
        versionId: String?,
        updatedAt: String?
    ): Int

    /**
     * Elimina tutti i prodotti dalla tabella.
     * Utile per operazioni di reset o test.
     */
    @Query("DELETE FROM products")
    suspend fun deleteAll()

    /**
     * Sostituisce completamente i dati in un'unica transazione.
     * Prima cancella tutti i prodotti esistenti e poi inserisce la nuova lista.
     * Questo garantisce che l'operazione sia atomica: o va a buon fine interamente, o non fa nulla.
     * @param products La nuova lista di prodotti che sostituirà completamente i dati esistenti.
     */
    @Transaction
    suspend fun replaceAll(products: List<Product>) {
        deleteAll()
        insertAll(products)
    }

    /**
    * Recupera una lista di prodotti basata su una lista di barcode.
    * Ottimizzato per evitare il problema N+1 query.
    * @param barcodes La lista di barcode da cercare.
    * @return Una lista di prodotti che corrispondono ai barcode forniti.
    */
    @Query("SELECT * FROM products WHERE barcode IN (:barcodes)")
    suspend fun findByBarcodes(barcodes: List<String>): List<Product>

    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON p.supplierId = s.id
        LEFT JOIN categories c ON p.categoryId = c.id
        LEFT JOIN product_price_summary v ON v.productId = p.id
        WHERE p.barcode IN (:barcodes)
        ORDER BY p.id ASC
    """)
    suspend fun findDetailsByBarcodes(barcodes: List<String>): List<ProductWithDetails>

    @Transaction
    @Query("""
SELECT 
  p.*, 
  s.name AS supplier_name, 
  c.name AS category_name,
  v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
FROM products p
LEFT JOIN suppliers s ON p.supplierId = s.id
LEFT JOIN categories c ON p.categoryId = c.id
LEFT JOIN product_price_summary v ON v.productId = p.id
WHERE $PRODUCT_SEARCH_FILTER
ORDER BY p.id ASC
""")
    fun getAllWithDetailsPaged(filter: String?): PagingSource<Int, ProductWithDetails>

    @Transaction
    @Query("""
SELECT
  p.*,
  s.name AS supplier_name,
  c.name AS category_name,
  v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
FROM products p
LEFT JOIN suppliers s ON p.supplierId = s.id
LEFT JOIN categories c ON p.categoryId = c.id
LEFT JOIN product_price_summary v ON v.productId = p.id
WHERE (:applyProductIds = 0 OR p.id IN (:productIds))
  AND $PRODUCT_SEARCH_FILTER
ORDER BY p.id ASC
""")
    fun getAllWithDetailsPagedForProductIds(
        filter: String?,
        applyProductIds: Boolean,
        productIds: List<Long>
    ): PagingSource<Int, ProductWithDetails>

    @Query(CURRENT_PRODUCT_DETAILS +
        " WHERE (:applyProductIds = 0 OR p.id IN (:productIds)) ORDER BY p.barcode, p.id")
    fun getCurrentDetailsPaged(
        applyProductIds: Boolean, productIds: List<Long>
    ): PagingSource<Int, ProductWithDetails>

    @Query(CURRENT_PRODUCT_DETAILS + " WHERE p.barcode = :barcode")
    fun exactCatalogPage(barcode: String): PagingSource<Int, ProductWithDetails>

    @Query("SELECT count(*) FROM products WHERE barcode < :anchor")
    suspend fun catalogPosition(anchor: String): Int

    // A numeric fragment is a necessary condition, never a sufficient one.
    // instr has no wildcard semantics. The complete comparison is shared with recovery.
    @Query(CURRENT_PRODUCT_DETAILS + """
        WHERE (:digits IS NULL OR instr(p.barcode, :digits) > 0 OR instr(p.itemNumber, :digits) > 0
            OR instr(p.productName, :digits) > 0 OR instr(p.secondProductName, :digits) > 0
            OR instr(s.name, :digits) > 0 OR instr(c.name, :digits) > 0)
          AND (:probe IS NULL OR p.barcode GLOB :probe OR p.itemNumber GLOB :probe
            OR p.productName GLOB :probe OR p.secondProductName GLOB :probe
            OR s.name GLOB :probe OR c.name GLOB :probe)
          AND p.barcode >= COALESCE(:after, '')
          AND (:after IS NULL OR p.barcode != :after)
        ORDER BY p.barcode, p.id LIMIT :limit
    """)
    suspend fun catalogBlock(digits: String?, probe: String?, after: String?, limit: Int): List<ProductWithDetails>

    @Query(CURRENT_PRODUCT_DETAILS + " ORDER BY p.barcode, p.id LIMIT :limit OFFSET :offset")
    suspend fun unfilteredCatalogPage(limit: Int, offset: Long): List<ProductWithDetails>

    suspend fun getCurrentDetailsPage(filter: String?, limit: Int, offset: Long): List<ProductWithDetails> {
        val query = filter?.trim().orEmpty()
        if (query.isEmpty()) return unfilteredCatalogPage(limit, offset)
        return matchingCatalogRows(query, null, null, offset, limit)
    }

    @Transaction
    suspend fun applyImport(newProducts: List<Product>, updatedProducts: List<Product>) {
        if (newProducts.isNotEmpty()) insertAll(newProducts)
        if (updatedProducts.isNotEmpty()) updateAll(updatedProducts)
    }

    data class PrevPricesRow(
        val barcode: String,
        val prevPurchase: Double?,
        val prevRetail: Double?
    )

    @Query("""
    SELECT 
        p.barcode AS barcode,
        (SELECT price FROM product_prices pr
         WHERE pr.productId = p.id AND pr.type = 'PURCHASE' AND pr.effectiveAt < :at
         ORDER BY pr.effectiveAt DESC LIMIT 1) AS prevPurchase,
        (SELECT price FROM product_prices pr
         WHERE pr.productId = p.id AND pr.type = 'RETAIL' AND pr.effectiveAt < :at
         ORDER BY pr.effectiveAt DESC LIMIT 1) AS prevRetail
    FROM products p
    WHERE p.barcode IN (:barcodes)
    ORDER BY p.id ASC
""")
    suspend fun getPreviousPricesForBarcodes(
        barcodes: List<String>,
        at: String
    ): List<PrevPricesRow>

    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON s.id = p.supplierId
        LEFT JOIN categories c ON c.id = p.categoryId
        LEFT JOIN product_price_summary v ON v.productId = p.id
        ORDER BY p.id ASC
    """)
    suspend fun getAllWithDetailsOnce(): List<ProductWithDetails>

    /** Stesso ordinamento di [getAllWithDetailsOnce] per export chunked senza caricare tutto in RAM. */
    @Query("""
        SELECT p.*,
               s.name AS supplier_name,
               c.name AS category_name,
               v.lastPurchase, v.prevPurchase, v.lastRetail, v.prevRetail
        FROM products p
        LEFT JOIN suppliers s ON s.id = p.supplierId
        LEFT JOIN categories c ON c.id = p.categoryId
        LEFT JOIN product_price_summary v ON v.productId = p.id
        ORDER BY p.id ASC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun getWithDetailsPage(limit: Int, offset: Int): List<ProductWithDetails>

    data class ProductLite(val id: Long, val barcode: String, val purchasePrice: Double?, val retailPrice: Double?)
    @Query("SELECT id, barcode, purchasePrice, retailPrice FROM products")
    suspend fun getAllLite(): List<ProductLite>
}
