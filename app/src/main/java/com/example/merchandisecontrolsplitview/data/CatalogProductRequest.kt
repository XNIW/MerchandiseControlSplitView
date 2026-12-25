package com.example.merchandisecontrolsplitview.data

import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Sealed with the patch, before dispatch. The effective instant belongs to the proposal. */
@Serializable
data class CatalogProductOperation(val id: String, val proposedAtMs: Long) {
    internal fun checkValid() {
        require(UUID.fromString(id).toString() == id && proposedAtMs > 0) { "catalog_invalid_operation" }
    }
    companion object {
        internal fun create(proposedAtMs: Long) = CatalogProductOperation(UUID.randomUUID().toString(), proposedAtMs)
    }
}

sealed interface CatalogProductResult {
    data class Applied(val product: InventoryProductRow) : CatalogProductResult
    data object Stale : CatalogProductResult
}

internal class CatalogProductRequest(
    private val id: String, private val owner: String, private val shop: String,
    private val device: String, private val operation: CatalogProductOperation,
    private val expected: String, patch: InventoryProductPatch
) {
    private val values = buildJsonObject {
        require(!patch.isEmpty && patch.deletedAt == null)
        for (field in patch.changedFields) when (field) {
            "barcode" -> put("barcode", requireNotNull(patch.barcode))
            "itemnumber" -> put("item_number", JsonPrimitive(patch.itemNumber))
            "productname" -> put("product_name", JsonPrimitive(patch.productName))
            "secondproductname" -> put("second_product_name", JsonPrimitive(patch.secondProductName))
            "purchaseprice" -> put("purchase_price", JsonPrimitive(patch.purchasePrice))
            "retailprice" -> put("retail_price", JsonPrimitive(patch.retailPrice))
            "supplier" -> put("supplier_id", JsonPrimitive(patch.supplierId))
            "category" -> put("category_id", JsonPrimitive(patch.categoryId))
            "stockquantity" -> put("stock_quantity", JsonPrimitive(patch.stockQuantity))
            else -> error("catalog_unknown_product_field")
        }
    }

    private val effective = Instant.ofEpochMilli(operation.proposedAtMs)
    private val revision = OffsetDateTime.parse(expected).toInstant()

    fun parameters() = buildJsonObject {
        operation.checkValid()
        require(device.isNotBlank() && revision.nano % 1_000 == 0)
        for (uuid in listOf(owner, shop, id)) require(UUID.fromString(uuid).toString() == uuid)
        put("p_operation", operation.id)
        put("p_owner", owner)
        put("p_shop", shop)
        put("p_product", id)
        put("p_device", device)
        put("p_expected", expected)
        put("p_effective", effective.toString())
        put("p_patch", values)
    }

    fun validate(result: JsonObject): CatalogProductResult {
        fun text(key: String) = result.getValue(key).jsonPrimitive.also { require(it.isString) }.content
        require(text("operation_id") == operation.id && text("owner_user_id") == owner &&
            text("shop_id") == shop && text("product_id") == id && text("device_id") == device &&
            OffsetDateTime.parse(text("expected_at")).toInstant() == revision &&
            OffsetDateTime.parse(text("effective_at")).toInstant() == effective) { "catalog_receipt_scope_mismatch" }
        val returned = result.getValue("patch").jsonObject
        require(returned.keys == values.keys && values.all { (key, value) ->
            val actual = returned.getValue(key).jsonPrimitive
            if (value is JsonPrimitive && !value.isString && value != JsonNull)
                !actual.isString && actual != JsonNull && value.content.toBigDecimal().compareTo(actual.content.toBigDecimal()) == 0
            else value == actual
        }) { "catalog_receipt_patch_mismatch" }
        return when (text("status")) {
            "stale" -> {
                require("product" !in result)
                CatalogProductResult.Stale
            }
            "applied" -> {
                val row = Json.decodeFromJsonElement<InventoryProductRow>(result.getValue("product"))
                require(row.id == id && row.ownerUserId == owner && row.shopId == shop && row.deletedAt == null &&
                    OffsetDateTime.parse(requireNotNull(row.updatedAt)).toInstant() >= revision)
                CatalogProductResult.Applied(row)
            }
            else -> error("catalog_receipt_unconfirmed")
        }
    }
}
