package com.example.merchandisecontrolsplitview.data

import com.example.merchandisecontrolsplitview.pos.PosScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CatalogPreviewRepositoryTest {
    private val owner = PosScope("11111111-1111-4111-8111-111111111111",
        "22222222-2222-4222-8222-222222222222", "synthetic", 4, 8)
    private var current: PosScope? = owner
    private var denied = 0

    private fun row(i: Int) = buildJsonObject {
        put("id", "33333333-3333-4333-8333-" + i.toString().padStart(12, '0'))
        put("barcode", i.toString().padStart(6, '0'))
        put("product_name", "柠檬 Café")
        put("updated_at", "2026-01-01T00:00:00Z")
        put("retail_price", 9.99)
        for (field in listOf("item_number", "second_product_name", "supplier_name", "category_name",
            "purchase_price", "stock_quantity")) put(field, JsonNull)
    }

    private fun body(ids: List<Int>, nextId: Int? = null, principal: String = owner.principalId) =
        ShopSyncRpcResponse(buildJsonObject {
            put("contract_version", 1)
            put("principal_id", principal)
            put("shop_id", owner.shopId)
            put("rows", JsonArray(ids.map(::row)))
            put("next", nextId?.let(::row) ?: JsonNull)
        }, 256L)

    private fun snapshot(status: String) = ShopDeviceAuthorizationSnapshot(
        status, status, false, null, null, status, "test", 0, owner.deviceIdentifier)

    private fun api(
        device: suspend (PosScope) -> ShopDeviceAuthorizationSnapshot? = { snapshot("active") },
        block: suspend (JsonObject) -> ShopSyncRpcResponse
    ): CatalogPreviewRepository =
        CatalogPreviewRepository(ShopSyncRpcInvoker { function, params, limit, history ->
            assertEquals("mobile_catalog_page_v1", function)
            assertEquals(524_288L, limit)
            assertNull(history)
            assertEquals(JsonPrimitive(owner.shopId), params["p_shop_id"])
            assertEquals(JsonPrimitive(owner.deviceIdentifier), params["p_device_identifier"])
            block(params)
        }, { current }, device, { denied++ })

    @Test
    fun firstDownloadSeparatesReadFromWriteAndRejectsLateDeviceStatus() = runTest {
        var requests = 0
        suspend fun checkStatus(read: suspend (PosScope) -> ShopDeviceAuthorizationSnapshot?): PreviewResult =
            api(read) { requests++; body(listOf(1)) }.read(owner, PreviewRequest()) { true }

        assertTrue(checkStatus { snapshot("active") } is PreviewResult.Ready)
        assertEquals(PreviewResult.Unavailable, checkStatus { null })
        assertEquals(PreviewResult.Unavailable, checkStatus { throw kotlinx.coroutines.CancellationException() })
        assertEquals(PreviewResult.Unavailable, checkStatus { snapshot("active").copy(deviceIdentifier = "different") })
        assertEquals(PreviewResult.Denied, checkStatus { snapshot("suspended") })
        assertEquals(PreviewResult.Denied, checkStatus { throw ShopAccessRejectedException() })
        assertEquals(PreviewResult.Obsolete, checkStatus {
            current = owner.copy(authGeneration = owner.authGeneration + 1)
            snapshot("revoked")
        })
        assertEquals(2, denied)
        assertEquals(1, requests)
    }

    @Test
    fun keysetAndExactAreSeparateAndCrossScopeRowsFailClosed() = runTest {
        val page = api { params ->
            assertEquals(JsonPrimitive("café_%"), params["p_query"])
            assertFalse(params.containsKey("p_barcode"))
            body((1..20).toList(), 20)
        }.read(owner, PreviewRequest("café_%")) { true } as PreviewResult.Ready
        val cursor = requireNotNull(page.page.next)
        assertEquals("000020", cursor.barcode)
        val last = api { params ->
            assertEquals(JsonPrimitive(cursor.id), params["p_after_id"])
            assertEquals(JsonPrimitive(cursor.barcode), params["p_after_barcode"])
            body(listOf(21))
        }.read(owner, PreviewRequest("café_%", after = cursor)) { true } as PreviewResult.Ready
        assertEquals("000021", last.page.rows.single().key.barcode)
        val scan = PreviewRequest(exact = "000041")
        val verified = api { params ->
            assertFalse(params.containsKey("p_query"))
            assertEquals(JsonPrimitive("000041"), params["p_barcode"])
            body(listOf(41))
        }.read(owner, scan) { true } as PreviewResult.Ready
        assertEquals("9.99", verified.page.rows.single().retail)
        for (invalid in listOf(body(listOf(40)), body(listOf(41), principal = owner.shopId),
            body(listOf(41, 41)), body(listOf(41), nextId = 41))) {
            assertEquals(PreviewResult.Unavailable, api { invalid }.read(owner, scan) { true })
        }
        for (invalid in listOf(body(listOf(2, 1)), body((1..21).toList()), body((1..20).toList(), 19))) {
            assertEquals(PreviewResult.Unavailable, api { invalid }.read(owner, PreviewRequest()) { true })
        }
    }

    @Test
    fun changingGenerationOrEditorRejectsLatePageEvenOnReturnToA() = runTest {
        for (i in 0..3) {
            current = owner
            var request = 1
            val opened = CompletableDeferred<Unit>()
            val allow = CompletableDeferred<Unit>()
            val repo = api { opened.complete(Unit); allow.await(); body(listOf(41)) }
            val late = async { repo.read(owner, PreviewRequest(exact = "000041")) { request == 1 } }
            opened.await()
            when (i) {
                0 -> { current = null; current = owner.copy(authGeneration = 6) }
                1 -> { current = owner.copy(shopId = owner.principalId); current = owner.copy(deviceEpoch = 10) }
                2 -> request++
                3 -> current = null
            }
            allow.complete(Unit)
            assertEquals(PreviewResult.Obsolete, late.await())
        }
    }

    @Test
    fun noRetryAfterDenialAndNoEmptyPageOnTimeout() = runTest {
        for (code in listOf(401, 403, 400, 404, 503)) {
            var attempts = 0
            val result = api { attempts++; throw ShopSyncContractException("shop_sync_rpc_http_" + code) }
                .read(owner, PreviewRequest()) { true }
            assertEquals(if (code in listOf(401, 403)) PreviewResult.Denied else PreviewResult.Unavailable, result)
            assertEquals(if (code == 503) 3 else 1, attempts)
        }
        assertEquals(1, denied)
        var calls = 0
        val retry = api {
            if (++calls < 3) throw java.net.SocketTimeoutException()
            body(emptyList())
        }.read(owner, PreviewRequest()) { true } as PreviewResult.Ready
        assertTrue(retry.page.rows.isEmpty())
        assertEquals(3, calls)
    }
}
