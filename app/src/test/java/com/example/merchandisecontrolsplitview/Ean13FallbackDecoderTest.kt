package com.example.merchandisecontrolsplitview

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.LuminanceSource
import com.journeyapps.barcodescanner.Decoder
import java.util.Random
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Ean13FallbackDecoderTest {
    @Test
    fun readsExactEan13FromCapturedCameraLuminance() {
        val primary = Decoder(MultiFormatReader())
        val source = luminance(capturedFrame())
        assertNull(primary.decode(source))

        val result = checkNotNull(Ean13FallbackDecoder(primary).decode(source))
        assertEquals(BarcodeFormat.EAN_13, result.barcodeFormat)
        assertEquals("2001234567893", result.text)
    }

    @Test
    fun rejectsEmptyPartialAndNoisyFrames() {
        val partial = capturedFrame()
        for (row in 0 until SIZE) {
            partial.fill(216.toByte(), row * SIZE + SIZE / 2, (row + 1) * SIZE)
        }
        val noise = ByteArray(SIZE * SIZE).also { Random(52L).nextBytes(it) }
        val blank = ByteArray(SIZE * SIZE) { 216.toByte() }
        val decoder = Ean13FallbackDecoder(Decoder(MultiFormatReader()))

        for (frame in listOf(blank, partial, noise)) assertNull(decoder.decode(luminance(frame)))
    }

    @Test
    fun preservesStockOneAndTwoDimensionalDecodes() {
        val decoder = Ean13FallbackDecoder(Decoder(MultiFormatReader()))
        for (format in listOf(BarcodeFormat.CODE_128, BarcodeFormat.QR_CODE)) {
            val barcode = "ORDINARY-${format.name}"
            val result = checkNotNull(decoder.decode(generatedBarcode(barcode, format)))
            assertEquals(format, result.barcodeFormat)
            assertEquals(barcode, result.text)
        }
    }

    @Test
    fun keepsUpcAliasWhenTheFallbackReadsTheSameBars() {
        val source = generatedBarcode("012345678905", BarcodeFormat.UPC_A)
        val primary = Decoder(MultiFormatReader())
        val stock = checkNotNull(Ean13FallbackDecoder(primary).decode(source))
        assertEquals(BarcodeFormat.UPC_A, stock.barcodeFormat)
        assertEquals("012345678905", stock.text)
        val stockMiss = object : Decoder(MultiFormatReader()) {
            override fun decode(source: LuminanceSource) = null
        }
        val fallback = checkNotNull(Ean13FallbackDecoder(stockMiss).decode(source))
        assertEquals(stock.barcodeFormat, fallback.barcodeFormat)
        assertEquals(stock.text, fallback.text)
    }

    // Synthetic camera frame from the API 35 AVD, exact 461×461 Y plane
    // at the Database decoder. SHA-256 a6ea788e1f4f0defcecf427a58fa2d78df054d313c2010aa34f10dfc931dd6cf.
    private fun capturedFrame(): ByteArray = GZIPInputStream(
        checkNotNull(javaClass.getResourceAsStream("/barcode/api35-ean13-camera-y.gz"))
    ).use { it.readBytes() }

    private fun luminance(frame: ByteArray) = PlanarYUVLuminanceSource(frame, SIZE, SIZE, 0, 0, SIZE, SIZE, false)

    private fun generatedBarcode(barcode: String, format: BarcodeFormat): PlanarYUVLuminanceSource {
        val matrix = MultiFormatWriter().encode(barcode, format, SIZE, SIZE)
        return luminance(ByteArray(SIZE * SIZE) { index ->
            if (matrix[index % SIZE, index / SIZE]) 24.toByte() else 235.toByte()
        })
    }

    private companion object {
        const val SIZE = 461
    }
}
