/*
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import androidx.test.platform.app.InstrumentationRegistry
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.util.OpenCVUtils
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ext.LocalMaskedTeleaInpainting
import dev.shell.photoeditor.models.ModelStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Runs the same OCR -> pixel capture -> Telea/GaRNet -> render -> pixel-audit
 * production functions used by CanvasApp on a real Android emulator.
 *
 * The image and model files are supplied by the CI job as androidTest assets;
 * no private user image is committed to the repository.
 */
@RunWith(AndroidJUnit4::class)
class ReceiptReplacementPipelineInstrumentedTest {
    @Test
    fun pythonReferenceScannerKeepsExactEightConnectedComponentPixels() {
        val bitmap = Bitmap.createBitmap(96, 48, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.WHITE)

            // Two same-row components with known native pixel geometry.
            for (y in 15 until 31) {
                for (x in 20 until 24) bitmap.setPixel(x, y, android.graphics.Color.BLACK)
                for (x in 42 until 46) bitmap.setPixel(x, y, android.graphics.Color.BLACK)
            }

            // Three diagonal pixels must remain one 8-connected component.
            bitmap.setPixel(70, 8, android.graphics.Color.BLACK)
            bitmap.setPixel(71, 9, android.graphics.Color.BLACK)
            bitmap.setPixel(72, 10, android.graphics.Color.BLACK)

            fun label(id: Int, text: String, left: Float): OcrCharacterRegion =
                OcrCharacterRegion(
                    id = id,
                    text = text,
                    quadrilateral = listOf(
                        androidx.compose.ui.geometry.Offset(left, 15f),
                        androidx.compose.ui.geometry.Offset(left + 4f, 15f),
                        androidx.compose.ui.geometry.Offset(left + 4f, 31f),
                        androidx.compose.ui.geometry.Offset(left, 31f),
                    ),
                    confidence = 1f,
                    isVertical = false,
                    regionId = 0,
                )

            val appContext = InstrumentationRegistry.getInstrumentation().targetContext
            // Match production load order: Chaquopy cv2 before OpenCV JNI.
            PythonReferenceReplacement.prepareRuntime(appContext)
            assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
            val diagnostics = mutableListOf<String>()
            val scan = scanPythonReferenceGlyphs(
                source = bitmap,
                ocrCharacters = listOf(label(1, "5", 20f), label(2, "6", 42f)),
                diagnostics = diagnostics,
            )

            assertEquals("Only the three expected connected components should exist", 3, scan.componentCount)
            assertEquals("Every qualifying component must retain its own pixel cell", 3, scan.glyphs.size)
            assertEquals("Both OCR anchors must map directly to their source components", 2, scan.labelsByGlyphIndex.size)

            val targetIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == 1 }.key
            val sampleIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == 2 }.key
            val target = scan.glyphs[targetIndex]
            val sample = scan.glyphs[sampleIndex]

            assertEquals(64, target.cell.sourceInkPixelIndices.size)
            assertEquals(64, sample.cell.sourceInkPixelIndices.size)
            assertEquals(19, target.cell.cropBounds.left)
            assertEquals(14, target.cell.cropBounds.top)
            assertEquals(25, target.cell.cropBounds.right)
            assertEquals(32, target.cell.cropBounds.bottom)
            assertEquals("Same baseline digits must be grouped into one row", target.lineId, sample.lineId)
            assertTrue(
                "Diagonal pixels should be one 8-connected component",
                scan.glyphs.any { it.cell.sourceInkPixelIndices.size == 3 },
            )
            assertTrue(
                "The scanner must report the Python adaptive-threshold parameters",
                diagnostics.any { it.contains("blockSize=25") && it.contains("C=11") },
            )
        } finally {
            bitmap.recycle()
        }
    }


    @Test
    fun bundledPythonReferenceRunsOpenCvPixelReplacementOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Match production load order: import cv2 before the Android OpenCV AAR.
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("Chaquopy Python runtime failed to start", Python.isStarted())
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))

        val source = Bitmap.createBitmap(96, 48, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(android.graphics.Color.WHITE)

            // A printed 5 and 6 with identical height/baseline but different real ink geometry.
            for (y in 15 until 31) {
                for (x in 20 until 27) {
                    val inFive =
                        y in 15..16 || y in 22..23 || y in 29..30 ||
                            (x in 20..21 && y in 15..21) ||
                            (x in 25..26 && y in 22..30)
                    if (inFive) source.setPixel(x, y, android.graphics.Color.BLACK)

                    val inSix =
                        y in 15..16 || y in 22..23 || y in 29..30 ||
                            (x in 20..21 && y in 15..30) ||
                            (x in 25..26 && y in 22..30)
                    if (inSix) source.setPixel(x + 22, y, android.graphics.Color.BLACK)
                }
            }

            val encoded = ByteArrayOutputStream().use { stream ->
                check(source.compress(Bitmap.CompressFormat.PNG, 100, stream))
                stream.toByteArray()
            }

            val result = Python.getInstance()
                .getModule("receipt_local_glyph_replacement")
                .callAttr(
                    "replace_from_bytes",
                    encoded,
                    23.5,
                    23.0,
                    45.5,
                    23.0,
                    25,
                    11,
                    2.0,
                )
            val outputBytes = result.callAttr("__getitem__", "output_png")
                .toJava(ByteArray::class.java)
            val report = result.callAttr("__getitem__", "report_json").toString()
            val output = BitmapFactory.decodeByteArray(outputBytes, 0, outputBytes.size)
                ?: error("Python reference did not return a decodable output PNG")
            try {
                assertEquals(source.width, output.width)
                assertEquals(source.height, output.height)
                assertTrue(
                    "Python OpenCV/NumPy did not report a passing pixel audit: $report",
                    report.contains("\"pass\": true") || report.contains("\"pass\":true"),
                )
                val targetChanged = (15 until 31).any { y ->
                    (20 until 27).any { x ->
                        output.getPixel(x, y) != source.getPixel(x, y)
                    }
                }
                assertTrue(
                    "The source 5 and sample 6 fixtures must differ after Python replacement",
                    targetChanged,
                )
                for (y in 15 until 31) {
                    for (x in 42 until 49) {
                        assertEquals(
                            "The same-row sample 6 must remain untouched",
                            source.getPixel(x, y),
                            output.getPixel(x, y),
                        )
                    }
                }
            } finally {
                output.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun replacesFiveWithSixThroughTheProductionAndroidPipeline() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/$name").use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output ->
                    input.copyTo(output)
                }
            }
        }

        // This test is independent of instrumentation test ordering.
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val sourceBitmap = testContext.assets.open("regression/receipt_monospace.png").use { input ->
            BitmapFactory.decodeStream(input)
                ?: error("Could not decode receipt regression fixture")
        }
        var recognizer: PaddleOCR? = null
        var outputBitmap: Bitmap? = null
        var patchBitmap: Bitmap? = null
        try {
            recognizer = PaddleOCR.create(
                appContext,
                PaddleOCRConfig(
                    detLimitSideLen = 64,
                    detLimitType = "min",
                    detMaxSideLimit = 4000,
                    recBatchSize = 1,
                ),
                EngineConfig(numThreads = 2),
                File(modelDirectory, "ocr_det.onnx").absolutePath,
                File(modelDirectory, "ocr_rec.onnx").absolutePath,
                File(modelDirectory, "ocr_rec.yml").absolutePath,
            )
            val ocrResult = recognizer.recognize(sourceBitmap)
            val ocrRegions = buildOcrTextRegions(ocrResult.results)
            val candidateLine = groupOcrTextRegions(ocrRegions).firstOrNull { line ->
                line.regions.flatMap { it.characters }.any { it.text == "5" } &&
                    line.regions.flatMap { it.characters }.any { it.text == "6" }
            }
            val selectedLine = candidateLine ?: error(
                "PaddleOCR did not find a text line containing both 5 and 6. OCR=" +
                    ocrRegions.joinToString(" | ") { it.text },
            )
            val lineCharacters = selectedLine.regions
                .flatMap { it.characters }
                .sortedBy { it.bounds.left }
            val selectedTarget = lineCharacters.firstOrNull { it.text == "5" }
                ?: error("The selected OCR line has no 5 character box")
            assertTrue(
                "The same OCR line has no independent 6 glyph sample",
                lineCharacters.any { it.text == "6" && it.id != selectedTarget.id },
            )

            val allCharacters = ocrRegions.flatMap { it.characters }
            val capture = captureTextCharacterSnapshots(
                image = sourceBitmap.asImageBitmap(),
                characters = listOf(selectedTarget),
                referenceCharacters = allCharacters,
                replacements = listOf("6"),
            )
            assertEquals(1, capture.snapshots.size)
            assertEquals(
                "Original 79-field character archive must remain complete",
                79,
                capture.snapshots.single().rendererReadbackFieldHashes.size,
            )

            // OpenCV is already loaded; Chaquopy must now import cv2 against the
            // app-packaged Chaquopy libc++ runtime without relying on startup order.
            val pythonPatch = PythonReferenceReplacement.replace(
                context = appContext,
                source = sourceBitmap,
                selectedCharacters = listOf(selectedTarget),
                referenceCharacters = allCharacters,
                replacements = listOf("6"),
            )
            patchBitmap = pythonPatch.bitmap.asAndroidBitmap()
            outputBitmap = Bitmap.createBitmap(
                sourceBitmap.width,
                sourceBitmap.height,
                Bitmap.Config.ARGB_8888,
            )
            val canvas = android.graphics.Canvas(outputBitmap!!)
            canvas.drawBitmap(sourceBitmap, 0f, 0f, null)
            canvas.drawBitmap(
                patchBitmap!!,
                pythonPatch.offset.x.toFloat(),
                pythonPatch.offset.y.toFloat(),
                android.graphics.Paint().apply {
                    isFilterBitmap = false
                    isAntiAlias = false
                },
            )

            val originalPixels = IntArray(sourceBitmap.width * sourceBitmap.height)
            val outputPixels = IntArray(sourceBitmap.width * sourceBitmap.height)
            sourceBitmap.getPixels(
                originalPixels, 0, sourceBitmap.width, 0, 0, sourceBitmap.width, sourceBitmap.height,
            )
            outputBitmap!!.getPixels(
                outputPixels, 0, outputBitmap!!.width, 0, 0, outputBitmap!!.width, outputBitmap!!.height,
            )
            val changed = originalPixels.indices.filter {
                originalPixels[it] != outputPixels[it]
            }
            assertEquals(
                "The action patch must reproduce the exact Python output pixel count",
                pythonPatch.changedPixels,
                changed.size,
            )

            val sample = lineCharacters.first { it.text == "6" && it.id != selectedTarget.id }
            for (y in sample.bounds.top until sample.bounds.bottom) {
                for (x in sample.bounds.left until sample.bounds.right) {
                    assertEquals(
                        "Python replacement changed the original sample glyph",
                        sourceBitmap.getPixel(x, y),
                        outputBitmap!!.getPixel(x, y),
                    )
                }
            }
            assertTrue(
                "Python reference script did not record a passing strict pixel audit",
                pythonPatch.reports.single().contains("\"pass\": true") ||
                    pythonPatch.reports.single().contains("\"pass\":true"),
            )

            val reportText = buildString {
                appendLine("Engine: bundled Python reference via Chaquopy")
                appendLine("OCR row: " + selectedLine.regions.joinToString(" ") { it.text })
                appendLine("Target: 5 -> 6")
                appendLine("OCR total: ${ocrResult.totalTimeMs} ms")
                appendLine("Python changed pixels: ${pythonPatch.changedPixels}")
                appendLine("Patch: ${patchBitmap!!.width}x${patchBitmap!!.height} at ${pythonPatch.offset}")
                appendLine("Android patch reconstruction changed pixels: ${changed.size}")
                appendLine("Archive fields: ${capture.snapshots.single().rendererReadbackFieldHashes.size}/79")
                capture.diagnostics.forEach(::appendLine)
                pythonPatch.reports.forEach(::appendLine)
            }
            val outputDirectory = checkNotNull(appContext.getExternalFilesDir(null))
            File(outputDirectory, "receipt-pipeline-report.txt").writeText(reportText)
            File(outputDirectory, "receipt-pipeline-output.png").outputStream().buffered().use {
                check(outputBitmap!!.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } catch (failure: Throwable) {
            appContext.getExternalFilesDir(null)?.let { directory ->
                File(directory, "receipt-pipeline-failure.txt").writeText(failure.stackTraceToString())
            }
            throw failure
        } finally {
            runCatching { recognizer?.release() }
            patchBitmap?.takeIf { !it.isRecycled }?.recycle()
            outputBitmap?.takeIf { !it.isRecycled }?.recycle()
            sourceBitmap.recycle()
        }
    }
}
