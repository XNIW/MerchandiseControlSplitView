package com.example.merchandisecontrolsplitview.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.merchandisecontrolsplitview.data.Product
import com.example.merchandisecontrolsplitview.ui.theme.MerchandiseControlTheme
import com.example.merchandisecontrolsplitview.viewmodel.DraftProductConflictReviewState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DraftReviewActionsDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun priceSelectionKeepsCurrentStock() = checkActions(1f, dark = false)
    @Test fun largeDarkPriceSelectionKeepsCurrentStock() = checkActions(2f, dark = true)

    private fun checkActions(font: Float, dark: Boolean) {
        val original = Product(id = 1, barcode = "000025000005", productName = "Test",
            retailPrice = 1200.0, stockQuantity = 3.125)
        val current = original.copy(retailPrice = 1300.0, stockQuantity = 4.125)
        val desired = original.copy(retailPrice = 1450.0)
        val review = DraftProductConflictReviewState(1, original, desired, current)
        val prepared = mutableListOf<Product>()
        var dismissed = false
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) {
                MerchandiseControlTheme(dark) {
                    DraftProductConflictReview(review, emptyList(), emptyList(),
                        onPrepare = { prepared += selectCatalogReviewFields(current, desired, it) },
                        onDismiss = { dismissed = true })
                }
            }
        }
        fun action(id: String) = ui.onNodeWithTag("product-editor-draft-$id")
        action("field-retailprice").performScrollTo().performClick().assertIsOn()
        val buttons = listOf("use-current", "use-selected", "back").map { id ->
            action(id).assertIsEnabled().fetchSemanticsNode().boundsInRoot
        }
        for (i in buttons.indices) for (j in 0 until i) {
            assertFalse("Overlapping draft actions: $buttons", buttons[i].overlaps(buttons[j]))
        }
        action("use-selected").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertFalse(dismissed)
            assertEquals(listOf(current.copy(retailPrice = 1450.0)), prepared)
        }
    }
}
