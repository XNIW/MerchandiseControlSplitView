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
    query: String, allowedIds: Set<Long>?, after: String?, skip: Long, limit: Int
): List<ProductWithDetails> {
    require(limit > 0 && skip >= 0)
    if (allowedIds?.isEmpty() == true) return emptyList()
    val key = query.catalogKey()
    fun matches(text: String?): Boolean = text != null && text.catalogKey().contains(key)
    val digits = digitRun.findAll(key).maxByOrNull { it.value.length }?.value
    val probe = if (digits == null) catalogProbe(key) else null
    var cursor = after
    var omitted = 0L
    val result = ArrayList<ProductWithDetails>(limit)
    while (true) {
        currentCoroutineContext().ensureActive()
        val block = catalogBlock(digits, probe, cursor, CANDIDATE_BLOCK)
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
        if (block.size < CANDIDATE_BLOCK) return result
        cursor = block.last().product.barcode
    }
}

private const val CANDIDATE_BLOCK = 128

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
