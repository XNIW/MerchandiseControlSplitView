package com.example.merchandisecontrolsplitview

import android.graphics.ImageFormat
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.SystemClock
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.example.merchandisecontrolsplitview.data.AppDatabase
import com.example.merchandisecontrolsplitview.data.Product
import com.google.zxing.BarcodeFormat
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.Result
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.Decoder
import com.journeyapps.barcodescanner.DecoderThread
import com.journeyapps.barcodescanner.SourceData
import com.journeyapps.barcodescanner.camera.CameraInstance
import com.journeyapps.barcodescanner.camera.PreviewCallback
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BarcodeCameraPipelineDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun virtualCameraOpensTheEditorWithoutAnInjectedResult() {
        requireIsolatedOfflineDevice()
        val dao = AppDatabase.getDatabase(context).productDao()
        val barcode = "2001234567893"
        assertNull(runBlocking { dao.findByBarcode(barcode) })
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithTag("root-tab-databaseScreen").performClick()
            compose.onNodeWithContentDescription(context.getString(R.string.scan_barcode)).performClick()
            waitForEditor(barcode, missing = true)
            dismissEditor(barcode)
        }
        assertNull(runBlocking { dao.findByBarcode(barcode) })
        File(context.filesDir, "barcode-virtual-camera-result.json").writeText(
            JSONObject().put("barcode", barcode).put("editor", "new").put("saved", false).toString(2)
        )
    }

    @Test
    fun cameraFramesUseTheDecoderAndOpenTheCorrectOfflineEditor() {
        requireIsolatedOfflineDevice()
        val dao = AppDatabase.getDatabase(context).productDao()
        val existingBarcode = "2007654321015"
        val existingName = "Scanner qualification product"
        val cases = listOf(
            ScanCase(BarcodeFormat.EAN_13, "2007654321022", 90),
            ScanCase(BarcodeFormat.EAN_13, existingBarcode, 270, existingName),
            ScanCase(BarcodeFormat.EAN_13, existingBarcode, 180, existingName),
            ScanCase(BarcodeFormat.UPC_A, "012345678905", 90),
            ScanCase(BarcodeFormat.CODE_128, "MC-SCANNER-128", 0),
            ScanCase(BarcodeFormat.QR_CODE, "MC-SCANNER-QR", 90)
        )
        runBlocking {
            check(dao.count() == 0)
            dao.insert(Product(barcode = existingBarcode, productName = existingName))
        }
        val receipt = JSONArray()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithTag("root-tab-databaseScreen").performClick()
                for (testCase in cases) {
                    val scanner = openScanner()
                    val probe = attachCameraProbe(scanner)
                    val frame = fixture(scanner, testCase)
                    if (receipt.length() == 0) {
                        probe.supply(fixture(scanner, null))
                        assertTrue(probe.firstFrame.await(8, TimeUnit.SECONDS))
                        assertNull(probe.success.get())
                        assertTrue(!onMain { scanner.activity.isFinishing })
                    }
                    val callback = probe.supply(frame)
                    waitForEditor(testCase.barcode, missing = testCase.name == null)
                    testCase.name?.let { compose.onNode(hasSetTextAction() and hasText(it)).assertExists() }
                    assertEquals(testCase.barcode, probe.success.awaitValue().text)
                    assertEquals(testCase.format, probe.success.awaitValue().barcodeFormat)
                    // Exercise a late callback after decodeSingle has closed this scan.
                    callback.onPreview(frame)
                    dismissEditor(testCase.barcode)
                    assertEquals(1, probe.successCount.get())
                    assertEquals(1, runBlocking { dao.count() })
                    assertEquals(testCase.name, runBlocking { dao.findByBarcode(testCase.barcode)?.productName })
                    receipt.put(JSONObject().put("format", testCase.format.name)
                        .put("barcode", testCase.barcode).put("rotation", testCase.rotation)
                        .put("previewWidth", scanner.previewWidth).put("previewHeight", scanner.previewHeight)
                        .put("destination", if (testCase.name == null) "new-editor" else "existing-editor"))
                }
            }
            File(context.filesDir, "barcode-deterministic-result.json").writeText(receipt.toString(2))
        } finally {
            runBlocking { dao.findByBarcode(existingBarcode)?.let { dao.delete(it) } }
        }
    }

    private fun requireIsolatedOfflineDevice() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("barcodeQualification") == "owned-avd")
        check(BuildConfig.SUPABASE_URL.isBlank())
        check(context.applicationContext is MerchandiseControlApplication)
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.getNetworkCapabilities(network.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
    }

    private fun waitForEditor(barcode: String, missing: Boolean) {
        val message = context.getString(R.string.catalog_missing_offline)
        var confirmed = false
        compose.waitUntil(7_500) {
            val editors = compose.onAllNodes(hasSetTextAction() and hasText(barcode)).fetchSemanticsNodes()
            if (missing && !confirmed) {
                // A local miss must not open a new record before explicit confirmation.
                check(editors.isEmpty())
                if (compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1) {
                    compose.onNodeWithText(context.getString(R.string.add_product)).performClick()
                    confirmed = true
                }
                false
            } else editors.size == 1
        }
        assertEquals(missing, confirmed)
    }

    private fun dismissEditor(barcode: String) {
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.waitUntil(7_500) {
            compose.onAllNodes(hasSetTextAction() and hasText(barcode)).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun openScanner(): Scanner {
        compose.onNodeWithContentDescription(context.getString(R.string.scan_barcode)).performClick()
        return await {
            onMain {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PortraitCaptureActivity>().singleOrNull() ?: return@onMain null
                val view = activity.findViewById<BarcodeView>(com.google.zxing.client.android.R.id.zxing_barcode_surface)
                val thread = field(BarcodeView::class.java, "decoderThread").get(view) as? DecoderThread
                val crop = view.previewFramingRect
                val preview = view.previewSize
                if (view.isPreviewActive && thread != null && crop != null && preview != null) {
                    Scanner(activity, view, thread, Rect(crop), preview.width, preview.height)
                } else null
            }
        }
    }

    private fun attachCameraProbe(scanner: Scanner): CameraProbe {
        val probe = onMain {
            val view = scanner.view
            val probe = CameraProbe()
            val factory = view.decoderFactory
            view.setDecoderFactory { hints -> RecordingDecoder(factory.createDecoder(hints), probe) }
            probe
        }
        // The stock CameraView owns the thread, framing and CaptureManager callback.
        // Install the camera-only test source at its normal preview request boundary.
        val armed = CountDownLatch(1)
        val thread = scanner.thread
        val decodeHandler = field(DecoderThread::class.java, "handler").get(thread) as Handler
        check(decodeHandler.post {
            field(DecoderThread::class.java, "cameraInstance").set(thread, probe)
            armed.countDown()
        })
        check(armed.await(3, TimeUnit.SECONDS))
        return probe
    }

    private inner class CameraProbe : CameraInstance(context) {
        val success = AtomicReference<Result>()
        val successCount = AtomicInteger()
        val firstFrame = CountDownLatch(1)
        private val waiting = AtomicReference<PreviewCallback>()
        private val sent = CountDownLatch(1)

        fun hasProbeInput(): Boolean = sent.count == 0L

        override fun requestPreview(callback: PreviewCallback) {
            waiting.set(callback)
        }

        fun supply(source: SourceData): PreviewCallback = await { waiting.getAndSet(null) }.also {
            sent.countDown()
            it.onPreview(source)
        }
    }

    private class RecordingDecoder(private val delegate: Decoder, private val probe: CameraProbe) : Decoder(MultiFormatReader()) {
        override fun decode(source: LuminanceSource): Result? = delegate.decode(source).also { result ->
            if (probe.hasProbeInput()) {
                if (result != null) {
                    probe.successCount.incrementAndGet()
                    probe.success.compareAndSet(null, result)
                }
                probe.firstFrame.countDown()
            }
        }

        override fun foundPossibleResultPoint(point: ResultPoint) = delegate.foundPossibleResultPoint(point)
        override fun getPossibleResultPoints(): MutableList<ResultPoint> = delegate.possibleResultPoints
    }

    private fun fixture(scanner: Scanner, testCase: ScanCase?): SourceData {
        val crop = scanner.crop
        val rotation = testCase?.rotation ?: 90
        // CameraPreview reports this size in display orientation, in the same space as the crop.
        val uprightWidth = scanner.previewWidth
        val uprightHeight = scanner.previewHeight
        check(Rect(0, 0, uprightWidth, uprightHeight).contains(crop)) {
            "Framing rect $crop must fit the ${uprightWidth}x$uprightHeight preview"
        }
        val swapped = rotation == 90 || rotation == 270
        val rawWidth = if (swapped) uprightHeight else uprightWidth
        val rawHeight = if (swapped) uprightWidth else uprightHeight
        val pixels = ByteArray(rawWidth * rawHeight * 3 / 2) { 128.toByte() }
        pixels.fill(235.toByte(), toIndex = rawWidth * rawHeight)
        if (testCase != null) {
            val matrix = MultiFormatWriter().encode(testCase.barcode, testCase.format,
                crop.width() * 4 / 5, crop.height() * 3 / 4)
            val left = crop.left + (crop.width() - matrix.width) / 2
            val top = crop.top + (crop.height() - matrix.height) / 2
            for (row in 0 until matrix.height) for (column in 0 until matrix.width) {
                if (!matrix[column, row]) continue
                val x = left + column
                val y = top + row
                val rawIndex = when (rotation) {
                    90 -> (rawHeight - 1 - x) * rawWidth + y
                    180 -> (rawHeight - 1 - y) * rawWidth + rawWidth - 1 - x
                    270 -> x * rawWidth + rawWidth - 1 - y
                    else -> y * rawWidth + x
                }
                pixels[rawIndex] = 24.toByte()
            }
        }
        return SourceData(pixels, rawWidth, rawHeight, ImageFormat.NV21, rotation)
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun <T : Any> AtomicReference<T>.awaitValue(): T = await { get() }

    private fun <T : Any> await(poll: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        do {
            poll()?.let { return it }
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out waiting for barcode frame or scanner")
    }

    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { isAccessible = true }

    private data class Scanner(val activity: PortraitCaptureActivity, val view: BarcodeView,
                               val thread: DecoderThread, val crop: Rect, val previewWidth: Int, val previewHeight: Int)
    private data class ScanCase(val format: BarcodeFormat, val barcode: String, val rotation: Int, val name: String? = null)
}
