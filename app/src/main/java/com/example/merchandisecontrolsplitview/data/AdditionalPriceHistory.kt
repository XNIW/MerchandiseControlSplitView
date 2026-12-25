package com.example.merchandisecontrolsplitview.data

import java.io.File
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Only same-second entries missing from the legacy projection. Never feed
 * display-only entries to Room, recovery digests, exports or write planning. */
@Serializable
data class AdditionalPrice(
    val ordinal: Long,
    val id: String,
    @SerialName("operation_id") val operation: String,
    @SerialName("shop_id") val shop: String,
    @SerialName("product_id") val product: String,
    val type: String,
    val price: Double,
    @SerialName("effective_at") val effective: String,
    @SerialName("accepted_at") val accepted: String,
    val projected: Boolean
)

internal class AdditionalPriceHistory(private val shop: String, private val product: String) {
    private val rows = mutableListOf<AdditionalPrice>()
    private val ids = mutableSetOf<String>()
    private val operations = mutableSetOf<Pair<String, String>>()
    val cursor: Long? get() = rows.lastOrNull()?.ordinal

    fun append(page: List<AdditionalPrice>) {
        require(page.size <= PAGE_SIZE)
        for (row in page) {
            require(!row.projected && row.shop == shop && row.product == product &&
                row.ordinal > 0 && (cursor?.let { row.ordinal < it } != false) &&
                (row.type == "PURCHASE" || row.type == "RETAIL") &&
                row.price.isFinite() && row.price >= 0.0 &&
                UUID.fromString(row.id).toString() == row.id &&
                UUID.fromString(row.operation).toString() == row.operation &&
                ids.add(row.id) && operations.add(row.operation to row.type))
            utc.format(OffsetDateTime.parse(row.effective))
            utc.format(OffsetDateTime.parse(row.accepted))
            rows += row
        }
    }

    fun display(localID: Long) = rows.map {
        ProductPrice(-it.ordinal, localID, it.type, it.price, utc.format(OffsetDateTime.parse(it.effective)),
            source = "MANUAL", createdAt = utc.format(OffsetDateTime.parse(it.accepted)))
    }

    // Private, evictable cache, addressed by the complete account / installation /
    // local store / generation / product tuple. No database or backup migration.
    fun restore(file: File) {
        require(file.length() in 1..MAX_BYTES)
        Json.decodeFromString<List<AdditionalPrice>>(file.readText()).chunked(PAGE_SIZE).forEach(::append)
    }

    fun store(file: File) {
        if (rows.isEmpty()) return
        val data = Json.encodeToString(rows).toByteArray()
        if (data.size > MAX_BYTES) return
        val tmp = File.createTempFile("extra-", ".tmp", file.parentFile)
        try {
            tmp.writeBytes(data)
            check(tmp.renameTo(file))
        } finally {
            tmp.delete()
        }
    }

    companion object {
        const val PAGE_SIZE = 100
        private const val MAX_BYTES = 2_000_000L
        private val utc = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC)
    }
}
