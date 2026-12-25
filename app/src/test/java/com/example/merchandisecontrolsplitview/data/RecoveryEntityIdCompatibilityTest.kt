package com.example.merchandisecontrolsplitview.data

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class RecoveryEntityIdCompatibilityTest {
    private val format = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    private fun compare(raw: String) {
        val normalized = raw.trim().lowercase()
        val reference = normalized.takeIf {
            format.matches(it) && runCatching { UUID.fromString(it).toString() }.getOrNull() == it
        }
        assertEquals(reference, canonicalShopSyncRecoveryEntityIdOrNull(raw))
    }

    @Test
    fun everyAsciiSubstitutionVersionVariantAndSeparatorMatchesTheRecoveryContract() {
        val example = "78fdce89-6a50-446a-8136-c27cb17cc23b"
        for (index in example.indices) {
            for (code in 0..127) compare(example.replaceRange(index, index + 1, code.toChar().toString()))
        }
        for (version in "0123456789abcdef") for (variant in "0123456789abcdef") {
            val id = example.replaceRange(14, 15, version.toString()).replaceRange(19, 20, variant.toString())
            compare(id)
            compare("  ${id.uppercase()}  ")
        }
        listOf("", example.drop(1), example + "a", example.replace("8", "８"),
            example.replace("-", "−"), example.replace("a", "á")).forEach(::compare)
    }
}
