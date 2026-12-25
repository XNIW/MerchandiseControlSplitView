package com.example.merchandisecontrolsplitview.data

import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogProductRequestTest {
    private val id = "30000000-0000-4000-8000-000000000001"
    private val shop = "20000000-0000-4000-8000-000000000001"
    private val owner = "10000000-0000-4000-8000-000000000001"
    private val at = "2026-12-25T10:00:00.123Z"
    private val version = "2026-12-25T09:00:00.000001Z"
    private val operation = CatalogProductOperation.create(Instant.parse(at).toEpochMilli())
    private val request = CatalogProductRequest(id, owner, shop, "a", operation, version,
        InventoryProductPatch(setOf("retailprice", "category", "stockquantity"),
            retailPrice = 1950.0, stockQuantity = 4.125))
    private fun response(status: String) = buildJsonObject {
        put("operation_id", operation.id)
        put("product_id", id)
        put("owner_user_id", owner)
        put("device_id", "a")
        put("shop_id", shop)
        put("expected_at", version)
        put("effective_at", "2026-12-25T10:00:00.123+00:00")
        put("status", status)
        put("patch", buildJsonObject {
            put("retail_price", 1950)
            put("stock_quantity", 4.125)
            put("category_id", JsonNull)
        })
        if (status == "applied") put("product", buildJsonObject {
            put("id", id)
            put("owner_user_id", owner)
            put("shop_id", shop)
            put("barcode", "00001")
            put("retail_price", 1950)
            put("stock_quantity", 4.125)
            put("updated_at", "2026-12-25T10:00:01.111111+00:00")
        })
    }

    @Test fun sealedFieldsAndNumericRepresentationSurviveReplay() {
        val body = request.parameters()
        assertEquals(JsonNull, body.getValue("p_patch").jsonObject.getValue("category_id"))
        assertEquals(body, request.parameters())
        assertEquals(CatalogProductResult.Stale, request.validate(response("stale")))
        val result = request.validate(response("applied")) as CatalogProductResult.Applied
        assertEquals("00001", result.product.barcode)
        assertEquals(4.125, result.product.stockQuantity)
        assertEquals(1950.0, result.product.retailPrice)
    }

    @Test fun staleAndAppliedRequireOriginalOperation() {
        for (status in listOf("stale", "applied")) {
            val supplied = response(status)
            for (field in supplied.keys) {
                val missing = JsonObject(supplied - field)
                assertTrue(field, runCatching { request.validate(missing) }.isFailure)
            }
            for ((key, other) in mapOf("device_id" to "b", "operation_id" to shop, "product_id" to owner,
                "shop_id" to id, "owner_user_id" to shop, "expected_at" to "2026-12-25T09:00:00.000002Z")) {
                val changed = JsonObject(supplied + (key to JsonPrimitive(other)))
                assertTrue(key, runCatching { request.validate(changed) }.isFailure)
            }
            val patch = supplied.getValue("patch").jsonObject
            val changed = JsonObject(supplied + ("patch" to JsonObject(patch + ("retail_price" to JsonPrimitive(1951)))))
            assertTrue(runCatching { request.validate(changed) }.isFailure)
        }
    }

    @Test fun extraHistoryPreservesOrderAndRejectsCrossProductAndReplay() {
        val row = AdditionalPrice(2, id, operation.id, shop, id, "RETAIL", 1850.0, at, version, false)
        val history = AdditionalPriceHistory(shop, id)
        history.append(listOf(row))
        val earlier = row.copy(ordinal = 1, id = owner, operation = shop, price = 1650.0)
        history.append(listOf(earlier))
        val rows = history.display(3)
        assertEquals(listOf(1850.0, 1650.0), rows.map { it.price })
        assertEquals("2026-12-25 10:00:00", rows.first().effectiveAt)
        assertEquals(rows[1].effectiveAt, rows[0].effectiveAt)
        assertEquals(1L, history.cursor)
        val cache = java.io.File.createTempFile("extra-", ".json")
        try {
            history.store(cache)
            val read = AdditionalPriceHistory(shop, id)
            read.restore(cache)
            assertEquals(rows, read.display(3))
            assertTrue(runCatching { AdditionalPriceHistory(owner, id).restore(cache) }.isFailure)
            assertTrue(runCatching { AdditionalPriceHistory(shop, owner).restore(cache) }.isFailure)
        } finally {
            cache.delete()
        }
        for (invalid in listOf(earlier.copy(ordinal = 2), earlier.copy(price = Double.NaN),
            earlier.copy(id = row.id), earlier.copy(operation = row.operation), earlier.copy(projected = true),
            earlier.copy(product = owner), earlier.copy(shop = owner), earlier.copy(type = "WHOLESALE"),
            earlier.copy(effective = "yesterday"), earlier.copy(accepted = ""))) {
            assertTrue(runCatching { AdditionalPriceHistory(shop, id).append(listOf(row, invalid)) }.isFailure)
        }
    }
}
