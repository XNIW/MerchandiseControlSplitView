package com.example.merchandisecontrolsplitview.data

import com.example.merchandisecontrolsplitview.pos.PosScope
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

internal data class CatalogCursor(val barcode: String, val id: String)

internal data class PreviewRequest(
    val term: String = "",
    val exact: String? = null,
    val after: CatalogCursor? = null
) {
    init {
        require(term.trim() == term && term.toByteArray().size <= 1024)
        require(exact == null || (exact.isNotBlank() && term.isEmpty() && after == null))
    }
}

internal data class PreviewRow(
    val key: CatalogCursor, val name: String?, val secondName: String?, val item: String?,
    val category: String?, val supplier: String?, val purchase: String?, val retail: String?,
    val stock: String?, val updated: String
)

internal data class PreviewPage(val rows: List<PreviewRow>, val next: CatalogCursor?, val receivedAt: Long)

internal sealed interface PreviewResult {
    data class Ready(val page: PreviewPage) : PreviewResult
    data object Denied : PreviewResult
    data object Unavailable : PreviewResult
    data object Obsolete : PreviewResult
}

/** Session-owned, read only. No Room writes, global sync cursor or authority to edit. */
internal class CatalogPreviewRepository(
    private val rpc: ShopSyncRpcInvoker,
    private val current: () -> PosScope?,
    private val deviceStatus: suspend (PosScope) -> ShopDeviceAuthorizationSnapshot?,
    private val deny: (PosScope) -> Unit
) {
    suspend fun read(scope: PosScope, request: PreviewRequest, active: () -> Boolean): PreviewResult {
        val params = buildJsonObject {
            put("p_shop_id", scope.shopId)
            put("p_device_identifier", scope.deviceIdentifier)
            if (request.term.isNotEmpty()) put("p_query", request.term)
            request.exact?.let { put("p_barcode", it) }
            request.after?.let { put("p_after_barcode", it.barcode); put("p_after_id", it.id) }
        }
        fun valid() = current() == scope && active()
        // This is a read of the active device for a specific shop. An initial
        // download may still be gated. The page RPC rechecks the lease under lock.
        if (!valid()) return PreviewResult.Obsolete
        val device = try {
            deviceStatus(scope)
        } catch (failure: Exception) {
            if (current() != scope) return PreviewResult.Obsolete
            val status = SyncErrorClassifier.classify(failure).httpStatus
            if (status == 403 || failure is ShopAccessRejectedException) {
                deny(scope)
                return PreviewResult.Denied
            }
            currentCoroutineContext().ensureActive()
            if (status == 401) return PreviewResult.Denied
            null
        }
        currentCoroutineContext().ensureActive()
        if (current() != scope) return PreviewResult.Obsolete
        if (device == null || device.deviceIdentifier != scope.deviceIdentifier)
            return PreviewResult.Unavailable
        if (device.status in setOf("revoked", "retired", "suspended")) {
            deny(scope)
            return PreviewResult.Denied
        }
        if (device.status != "active") return PreviewResult.Unavailable
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            if (!valid()) return PreviewResult.Obsolete
            try {
                val response = rpc.call("mobile_catalog_page_v1", params, 524_288L, null)
                currentCoroutineContext().ensureActive()
                if (!valid()) return PreviewResult.Obsolete
                val page = decode(response.payload, scope, request)
                return if (valid()) PreviewResult.Ready(page) else PreviewResult.Obsolete
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                return if (valid()) PreviewResult.Unavailable else PreviewResult.Obsolete
            } catch (failure: Exception) {
                val status = (failure as? ShopSyncContractException)?.code
                    ?.removePrefix("shop_sync_rpc_http_")?.toIntOrNull()
                if (current() != scope) return PreviewResult.Obsolete
                if (status == 403 || status == 401) {
                    if (status == 403) deny(scope)
                    return PreviewResult.Denied
                }
                currentCoroutineContext().ensureActive()
                if (!active()) return PreviewResult.Obsolete
                if (attempt == 2 || (failure !is IOException &&
                        status !in setOf(408, 429, 500, 502, 503, 504))) return PreviewResult.Unavailable
                delay(if (attempt == 0) 400L else 1200L)
            }
        }
        return PreviewResult.Unavailable
    }

    private fun decode(body: JsonObject, scope: PosScope, request: PreviewRequest): PreviewPage {
        fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.let {
            require(it === JsonNull || it.isString)
            it.contentOrNull
        }
        fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.let {
            require(it === JsonNull || (!it.isString && it.content.toBigDecimalOrNull() != null))
            it.contentOrNull
        }
        fun JsonObject.cursor(): CatalogCursor {
            val id = requireNotNull(string("id"))
            require(UUID.fromString(id).toString() == id)
            return CatalogCursor(requireNotNull(string("barcode")), id)
        }
        require(body["contract_version"] == JsonPrimitive(1))
        require(body.string("principal_id") == scope.principalId && body.string("shop_id") == scope.shopId)
        val rows = body.getValue("rows").jsonArray
        require(rows.size <= if (request.exact == null) 20 else 1)
        var previous = request.after
        val ids = mutableSetOf<String>()
        val page = rows.map { element ->
            val row = element.jsonObject
            val key = row.cursor()
            require(ids.add(key.id) && (request.exact == null || request.exact == key.barcode))
            previous?.let { cursor ->
                val order = compareBytes(cursor.barcode, key.barcode)
                require(order < 0 || (order == 0 && cursor.id < key.id))
            }
            previous = key
            PreviewRow(key, row.string("product_name"), row.string("second_product_name"),
                row.string("item_number"), row.string("category_name"), row.string("supplier_name"),
                row.number("purchase_price"), row.number("retail_price"), row.number("stock_quantity"),
                requireNotNull(row.string("updated_at")))
        }
        val next = body.getValue("next").takeUnless { it === JsonNull }?.jsonObject?.cursor()
        require(next == null || (page.size == 20 && next == previous))
        return PreviewPage(page, next, System.currentTimeMillis())
    }

    private fun compareBytes(left: String, right: String): Int {
        val a = left.toByteArray()
        val b = right.toByteArray()
        for (i in 0 until minOf(a.size, b.size)) {
            val order = (a[i].toInt() and 255) - (b[i].toInt() and 255)
            if (order != 0) return order
        }
        return a.size - b.size
    }
}
