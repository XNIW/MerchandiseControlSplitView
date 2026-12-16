package com.example.merchandisecontrolsplitview

import com.google.zxing.Binarizer
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.ResultPoint
import com.google.zxing.common.BitArray
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.oned.EAN13Reader
import com.journeyapps.barcodescanner.Decoder

/** A second EAN-13 pass uses ZXing's unsharpened matrix to preserve narrow run widths. */
internal class Ean13FallbackDecoder(private val primary: Decoder) : Decoder(MultiFormatReader()) {
    private val reader = EAN13Reader()

    override fun decode(source: LuminanceSource): Result? = primary.decode(source) ?: try {
        // The standard multi-format decoder owns the UPC-A alias for EAN-13 with a leading zero.
        reader.decode(BinaryBitmap(MatrixRowBinarizer(source)))
            .takeUnless { it.text.startsWith('0') }
    } catch (_: ReaderException) {
        null
    }

    override fun foundPossibleResultPoint(point: ResultPoint) = primary.foundPossibleResultPoint(point)

    override fun getPossibleResultPoints(): MutableList<ResultPoint> = primary.possibleResultPoints

    private class MatrixRowBinarizer(source: LuminanceSource) : Binarizer(source) {
        private val matrix = GlobalHistogramBinarizer(source).blackMatrix

        override fun getBlackRow(y: Int, row: BitArray?): BitArray = matrix.getRow(y, row)

        override fun getBlackMatrix() = matrix

        override fun createBinarizer(source: LuminanceSource): Binarizer = MatrixRowBinarizer(source)
    }
}
