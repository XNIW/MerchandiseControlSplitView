package com.example.merchandisecontrolsplitview

import android.os.Bundle
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.BarcodeView

/** CaptureActivity in portrait, as configured by the manifest. */
class PortraitCaptureActivity : CaptureActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra(EXTRA_DATABASE_EAN13_FALLBACK, false)) {
            val barcodeView = findViewById<BarcodeView>(com.google.zxing.client.android.R.id.zxing_barcode_surface)
            val primaryFactory = barcodeView.decoderFactory
            barcodeView.setDecoderFactory { hints -> Ean13FallbackDecoder(primaryFactory.createDecoder(hints)) }
        }
    }

    internal companion object {
        const val EXTRA_DATABASE_EAN13_FALLBACK = "merchandisecontrol.database.EAN13_FALLBACK"
    }
}
