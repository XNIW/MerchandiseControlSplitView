package com.example.merchandisecontrolsplitview.data

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.InvalidationTracker
import java.lang.ref.WeakReference
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class CatalogCopy { UNAVAILABLE, INITIAL, LEGACY, COMPLETE }

private fun String.catalogKey(): String = Normalizer.normalize(lowercase(), Normalizer.Form.NFC)

// Prefiltro necessario, mai sufficiente. GLOB riceve solo classi costruite
// qui, mai il termine dell'utente. Si evita I/K (İ e simbolo Kelvin).
private val plainRun = Regex("[a-hjl-z]{2,}")
private val digitRun = Regex("[0-9]{3,}")

private val compatibilityIdeographs by lazy {
    val aliases = mutableMapOf<Char, StringBuilder>()
    for (range in listOf(0xF900..0xFAFF, 0x2F800..0x2FA1F)) {
        for (codePoint in range) {
            val value = String(Character.toChars(codePoint))
            val unified = value.catalogKey().singleOrNull() ?: continue
            if (unified in '\u4e00'..'\u9fff') aliases.getOrPut(unified) { StringBuilder() }.append(value)
        }
    }
    aliases.mapValues { it.value.toString() }
}

private fun catalogProbe(key: String): String? {
    val latin = plainRun.findAll(key).maxByOrNull { it.value.length }?.value
    if (latin != null) return latin.take(12).map { "[$it${it.uppercaseChar()}]" }.joinToString("", "*", "*")
    val ideograph = key.firstOrNull { it in '\u4e00'..'\u9fff' } ?: return null
    // Include anche gli ideogrammi di compatibilità equivalenti in NFC.
    val choices = compatibilityIdeographs[ideograph].orEmpty()
    return "*[$ideograph$choices]*"
}

internal suspend fun ProductDao.matchingCatalogRows(
    query: String, allowedIds: Set<Long>?, after: String?, skip: Long, limit: Int, firstBlock: Int = CANDIDATE_BLOCK
): List<ProductWithDetails> {
    require(limit > 0 && skip >= 0 && firstBlock in 1..CANDIDATE_BLOCK)
    if (allowedIds?.isEmpty() == true) return emptyList()
    val key = query.catalogKey()
    fun matches(text: String?): Boolean = text != null && text.catalogKey().contains(key)
    val digits = digitRun.findAll(key).maxByOrNull { it.value.length }?.value
    val probe = if (digits == null) catalogProbe(key) else null
    var cursor = after
    var batch = firstBlock
    var omitted = 0L
    val result = ArrayList<ProductWithDetails>(limit)
    while (true) {
        currentCoroutineContext().ensureActive()
        val block = catalogBlock(digits, probe, cursor, batch)
        currentCoroutineContext().ensureActive()
        for (row in block) {
            val p = row.product
            if (allowedIds != null && p.id !in allowedIds) continue
            if (key.isNotEmpty() && !matches(p.barcode) && !matches(p.itemNumber) &&
                !matches(p.productName) && !matches(p.secondProductName) &&
                !matches(row.supplierName) && !matches(row.categoryName)) continue
            if (omitted < skip) { omitted++; continue }
            result.add(row)
            if (result.size == limit) return result
        }
        if (block.size < batch) return result
        batch = CANDIDATE_BLOCK
        cursor = block.last().product.barcode
    }
}

private const val CANDIDATE_BLOCK = 128

/**
 * One continuation per observer and Room invalidation. It never grants access:
 * the scoped transaction must qualify the complete domain before every read.
 * The lookahead is checked again, never cached as a product or skipped.
 */
internal class QualifiedCatalogWindow {
    private data class Revision(
        val generation: String, val changes: Long, val dataVersion: Long
    )
    private data class Next(
        val query: String, val page: Int, val revision: Revision, val after: String,
        val firstId: Long, val firstCode: String
    )

    private var next: Next? = null

    // A window may outlive several reads, never a new collection or Room
    // invalidation. An ordinary-store receipt is not a Catalog body proof.
    private data class ProvenBody(
        val database: AppDatabase, val binding: BusinessDataScopeBinding,
        val baseline: SyncRecoveryBaseline, val revision: Revision, val physical: String
    )
    private var proven: ProvenBody? = null

    fun invalidate() {
        proven = null
        clear()
    }

    suspend fun validateBody(db: AppDatabase, binding: BusinessDataScopeBinding,
        baseline: SyncRecoveryBaseline, checkpoint: ShopSyncRecoveryCheckpoint
    ) {
        check(db.inTransaction())
        fun current(): ProvenBody? {
            val files = db.ordinaryLocalQualification?.catalogFileStamp() ?: return null
            val revision = revision(db) ?: return null
            if (revision.generation != baseline.generationId) return null
            return ProvenBody(db, binding, baseline, revision, files)
        }
        val previous = proven
        proven = null
        val before = current()
        if (before != null && before == previous && before == current()) {
            currentCoroutineContext().ensureActive()
            proven = before
            return
        }
        // A newly proven body can have a different prefix even when its
        // first row after the old cursor happens to be the same.
        clear()
        validateShopSyncCommittedCatalogProof(db, baseline.generationId, checkpoint)
        currentCoroutineContext().ensureActive()
        if (before != null && before == current()) proven = before
    }

    // A write can precede Room's observer notification. Inside the same
    // transaction total_changes tracks the writer's own changes, data_version
    // tracks commits by other connections. Never reuse an unknown revision.
    private fun revision(db: AppDatabase): Revision? {
        check(db.inTransaction())
        val sql = db.openHelper.readableDatabase
        val version = sql.query("PRAGMA data_version").use {
            if (!it.moveToFirst() || it.isNull(0)) return null
            it.getLong(0)
        }
        return sql.query("SELECT generationId, total_changes() FROM sync_recovery_baseline WHERE id=1").use {
            if (!it.moveToFirst() || it.isNull(0) || it.isNull(1)) null
            else Revision(it.getString(0), it.getLong(1), version)
        }
    }

    fun clear() { next = null }

    suspend fun read(db: AppDatabase, query: String, page: Int): List<ProductWithDetails> {
        require(query.isNotEmpty() && page >= 0)
        val previous = next
        clear()
        val current = revision(db)
        val cursor = previous?.takeIf { it.page == page && it.query == query && it.revision == current }
        val size = QUALIFIED_CATALOG_PAGE_SIZE
        val dao = db.productDao()
        suspend fun fromStart() = dao.getCurrentDetailsPage(query, size + 1, page.toLong() * size)
        val rows = if (cursor == null) fromStart() else {
            val part = dao.matchingCatalogRows(query, null, cursor.after, 0, size + 1, firstBlock = size + 1)
            val first = part.firstOrNull()?.product
            if (first?.id == cursor.firstId && first.barcode == cursor.firstCode) part else fromStart()
        }
        currentCoroutineContext().ensureActive()
        if (current != null && rows.size > size && page < Int.MAX_VALUE) {
            val lookahead = rows[size].product
            next = Next(query, page + 1, current, rows[size - 1].product.barcode, lookahead.id, lookahead.barcode)
        }
        return rows
    }
}

/**
 * Keys count matches, not raw rows. A cursor belongs only to this filter and Room
 * generation. A dropped cursor can be recovered by scanning bounded blocks.
 */
internal class CatalogSearchSource(
    private val db: AppDatabase, private val query: String, private val allowedIds: Set<Long>?
) : PagingSource<Int, ProductWithDetails>() {
    private val cursors = LinkedHashMap<Int, String>()
    // A Pager may be discarded without invalidating its last source. Room must
    // never retain the search text, allowed IDs or caller through that source.
    private class CatalogObserver(
        private val tracker: InvalidationTracker, source: CatalogSearchSource
    ) : InvalidationTracker.Observer("products", "categories", "suppliers") {
        private val owner = WeakReference(source)
        override fun onInvalidated(tables: Set<String>) {
            val source = owner.get()
            if (source == null) tracker.removeObserver(this) else source.invalidate()
        }
    }

    private val observer = CatalogObserver(db.invalidationTracker, this)
    private var registered = false

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ProductWithDetails> =
        withContext(Dispatchers.IO) {
            try {
                synchronized(observer) {
                    if (!registered) {
                        if (invalid) return@withContext LoadResult.Invalid()
                        db.invalidationTracker.addObserver(observer)
                        registered = true
                        registerInvalidatedCallback {
                            db.queryExecutor.execute { db.invalidationTracker.removeObserver(observer) }
                        }
                    }
                }
                if (invalid) return@withContext LoadResult.Invalid()
                val key = params.key ?: 0
                val backwards = params is LoadParams.Prepend
                val start = if (backwards) (key - params.loadSize).coerceAtLeast(0) else key
                val size = if (backwards) key - start else params.loadSize
                if (size == 0) return@withContext LoadResult.Page(emptyList(), null, key)
                val after = synchronized(cursors) { cursors[start] }
                val rows = db.productDao().matchingCatalogRows(query, allowedIds, after,
                    if (after == null) start.toLong() else 0L, size + 1)
                if (invalid) return@withContext LoadResult.Invalid()
                if (rows.isEmpty() && start > 0 && params is LoadParams.Refresh) {
                    // The last page may have disappeared while the source was invalid.
                    return@withContext load(LoadParams.Refresh(null, params.loadSize, params.placeholdersEnabled))
                }
                val next = if (rows.size > size) start + size else null
                if (next != null) synchronized(cursors) {
                    cursors[next] = rows[size - 1].product.barcode
                    if (cursors.size > 12) cursors.remove(cursors.keys.first())
                }
                LoadResult.Page(rows.take(size), start.takeIf { it > 0 }, next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LoadResult.Error(error)
            }
        }

    override fun getRefreshKey(state: PagingState<Int, ProductWithDetails>): Int? {
        val anchor = state.anchorPosition ?: return null
        return state.closestPageToPosition(anchor)?.prevKey
    }
}
