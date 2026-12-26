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
    private fun createSyntheticDigitReceipt(): Pair<Bitmap, List<OcrCharacterRegion>> {
        val bitmap = Bitmap.createBitmap(220, 108, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        val font = mapOf(
            '0' to listOf("01110", "10001", "10011", "10101", "11001", "10001", "01110"),
            '1' to listOf("00100", "01100", "00100", "00100", "00100", "00100", "01110"),
            '2' to listOf("01110", "10001", "00001", "00010", "00100", "01000", "11111"),
            '3' to listOf("11110", "00001", "00001", "01110", "00001", "00001", "11110"),
            '4' to listOf("00010", "00110", "01010", "10010", "11111", "00010", "00010"),
            '5' to listOf("11111", "10000", "10000", "11110", "00001", "00001", "11110"),
            '6' to listOf("01110", "10000", "10000", "11110", "10001", "10001", "01110"),
            '7' to listOf("11111", "00001", "00010", "00100", "01000", "01000", "01000"),
            '8' to listOf("01110", "10001", "10001", "01110", "10001", "10001", "01110"),
            '9' to listOf("01110", "10001", "10001", "01111", "00001", "00001", "01110"),
        )
        val labels = ArrayList<OcrCharacterRegion>()
        fun drawRow(text: String, top: Int, scale: Int, firstId: Int, regionId: Int) {
            val gap = 3 * scale
            var left = 20
            text.forEachIndexed { index, character ->
                val rows = checkNotNull(font[character])
                rows.forEachIndexed { y, row ->
                    row.forEachIndexed { x, bit ->
                        if (bit == '1') {
                            for (dy in 0 until scale) {
                                for (dx in 0 until scale) {
                                    bitmap.setPixel(
                                        left + x * scale + dx,
                                        top + y * scale + dy,
                                        android.graphics.Color.BLACK,
                                    )
                                }
                            }
                        }
                    }
                }
                val width = 5 * scale
                val height = 7 * scale
                labels += OcrCharacterRegion(
                    id = firstId + index,
                    text = character.toString(),
                    quadrilateral = listOf(
                        androidx.compose.ui.geometry.Offset(left.toFloat(), top.toFloat()),
                        androidx.compose.ui.geometry.Offset((left + width).toFloat(), top.toFloat()),
                        androidx.compose.ui.geometry.Offset((left + width).toFloat(), (top + height).toFloat()),
                        androidx.compose.ui.geometry.Offset(left.toFloat(), (top + height).toFloat()),
                    ),
                    confidence = 1f,
                    isVertical = false,
                    regionId = regionId,
                )
                left += width + gap
            }
        }
        // Main row contains three independent same-row replacement pairs.
        drawRow("37495068", top = 16, scale = 2, firstId = 3001, regionId = 1)
        // Smaller duplicates on another row must never become replacement samples.
        drawRow("790", top = 66, scale = 1, firstId = 4001, regionId = 2)
        return bitmap to labels
    }

    private fun saveDigitScanOverlay(
        source: Bitmap,
        scan: dev.shell.photoeditor.ui.PythonReferencePixelScan,
        targetId: Int,
        replacement: String,
        output: File,
    ) {
        val targetEntry = scan.labelsByGlyphIndex.entries.firstOrNull { it.value.id == targetId }
            ?: return
        val targetLineId = scan.glyphs[targetEntry.key].lineId
        val overlay = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = android.graphics.Canvas(overlay)
        scan.labelsByGlyphIndex.forEach { (index, label) ->
            val glyph = scan.glyphs[index]
            val box = glyph.cell.cropBounds
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = if (label.id == targetId) 3f else 1.4f
                color = when {
                    label.id == targetId -> android.graphics.Color.RED
                    label.text == replacement && glyph.lineId == targetLineId -> android.graphics.Color.GREEN
                    glyph.lineId == targetLineId -> android.graphics.Color.BLUE
                    label.text == replacement -> android.graphics.Color.MAGENTA
                    else -> android.graphics.Color.GRAY
                }
            }
            canvas.drawRect(
                box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat(), paint,
            )
            paint.style = android.graphics.Paint.Style.FILL
            paint.textSize = 8f
            canvas.drawText(
                label.text + "#" + label.id + "/L" + glyph.lineId,
                box.left.toFloat(),
                (box.top - 1).coerceAtLeast(8).toFloat(),
                paint,
            )
        }
        output.parentFile?.mkdirs()
        output.outputStream().buffered().use {
            check(overlay.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        overlay.recycle()
    }

    private fun saveSyntheticReplacement(
        source: Bitmap,
        patch: dev.shell.photoeditor.ui.PythonReferenceReplacementResult,
        file: File,
    ) {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val patchBitmap = patch.bitmap.asAndroidBitmap()
        try {
            val canvas = android.graphics.Canvas(output)
            canvas.drawBitmap(source, 0f, 0f, null)
            canvas.drawBitmap(
                patchBitmap,
                patch.offset.x.toFloat(),
                patch.offset.y.toFloat(),
                android.graphics.Paint().apply {
                    isFilterBitmap = false
                    isAntiAlias = false
                },
            )
            file.parentFile?.mkdirs()
            file.outputStream().buffered().use {
                check(output.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            patchBitmap.recycle()
            output.recycle()
        }
    }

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
    fun syntheticReceiptReplacesThreeDifferentDigitPairsOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))

        val (source, labels) = createSyntheticDigitReceipt()
        val outputDirectory = checkNotNull(context.getExternalFilesDir(null))
        val report = StringBuilder()
        try {
            val scanDiagnostics = mutableListOf<String>()
            val targetIds = setOf(3001, 3003, 3005)
            val scan = scanPythonReferenceGlyphs(
                source = source,
                ocrCharacters = labels,
                diagnostics = scanDiagnostics,
                diagnosticOcrIds = targetIds,
            )
            assertEquals("All synthetic digits must map to original pixels", labels.size, scan.labelsByGlyphIndex.size)
            listOf(
                Triple(3001, "3", "7"),
                Triple(3003, "4", "9"),
                Triple(3005, "5", "0"),
            ).forEach { (targetId, original, replacement) ->
                val target = labels.first { it.id == targetId }
                val sameRowSample = labels.first {
                    it.regionId == target.regionId && it.text == replacement
                }
                val smallOtherRowSample = labels.first {
                    it.regionId != target.regionId && it.text == replacement
                }
                val targetIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == targetId }.key
                val sampleIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == sameRowSample.id }.key
                val otherRowIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == smallOtherRowSample.id }.key
                assertEquals("Same-row same-height digit pair should share one visual line", scan.glyphs[targetIndex].lineId, scan.glyphs[sampleIndex].lineId)
                assertTrue("Smaller duplicate on another row must remain a separate visual line", scan.glyphs[targetIndex].lineId != scan.glyphs[otherRowIndex].lineId)

                val capture = captureTextCharacterSnapshots(
                    image = source.asImageBitmap(),
                    characters = listOf(target),
                    referenceCharacters = labels,
                    replacements = listOf(replacement),
                )
                assertEquals("Expected exactly one captured glyph for $original->$replacement", 1, capture.snapshots.size)
                assertEquals("The 79-field archive must remain complete", 79, capture.snapshots.single().rendererReadbackFieldHashes.size)
                val patch = PythonReferenceReplacement.replace(
                    context = context,
                    source = source,
                    selectedCharacters = listOf(target),
                    referenceCharacters = labels,
                    replacements = listOf(replacement),
                )
                val pythonReport = patch.reports.joinToString("\n")
                assertTrue("Python pixel audit failed for $original->$replacement: $pythonReport",
                    pythonReport.contains("\\\"pass\\\": true") || pythonReport.contains("\\\"pass\\\":true"))
                assertTrue("No pixels changed for $original->$replacement", patch.changedPixels > 0)

                val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                val patchBitmap = patch.bitmap.asAndroidBitmap()
                try {
                    val canvas = android.graphics.Canvas(output)
                    canvas.drawBitmap(source, 0f, 0f, null)
                    canvas.drawBitmap(patchBitmap, patch.offset.x.toFloat(), patch.offset.y.toFloat(),
                        android.graphics.Paint().apply { isFilterBitmap = false; isAntiAlias = false })
                    val sampleBox = sameRowSample.quadrilateral
                    val left = sampleBox.minOf { it.x }.toInt()
                    val top = sampleBox.minOf { it.y }.toInt()
                    val right = sampleBox.maxOf { it.x }.toInt()
                    val bottom = sampleBox.maxOf { it.y }.toInt()
                    for (y in top until bottom) for (x in left until right) {
                        assertEquals("Same-row source digit $replacement changed during $original->$replacement",
                            source.getPixel(x, y), output.getPixel(x, y))
                    }
                    val file = File(outputDirectory, "synthetic-$original-to-$replacement.png")
                    file.outputStream().buffered().use { check(output.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    patchBitmap.recycle()
                    output.recycle()
                }
                saveDigitScanOverlay(
                    source, scan, targetId, replacement,
                    File(outputDirectory, "synthetic-scan-$original-to-$replacement.png"),
                )
                report.appendLine("CASE $original->$replacement PASS; changedPixels=${patch.changedPixels}; sampleUnchanged=0; archive=79/79")
                report.append(capture.diagnostics.joinToString("\n")).appendLine()
                report.append(pythonReport).appendLine()
            }
            report.insert(0, scanDiagnostics.joinToString("\n") + "\n")
            File(outputDirectory, "synthetic-digit-matrix-report.txt").writeText(report.toString())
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

            // Re-run the two digit pairs which failed on the user's 974x1615 receipt.
            // Preserve strict same-row/same-height/top-edge rules; capture the exact rejection evidence.
            val extraCases = listOf(
                Triple(1021, "3", "7"),
                Triple(835, "4", "9"),
            )
            val extraOutput = StringBuilder()
            val visualScanDiagnostics = mutableListOf<String>()
            val visualScan = scanPythonReferenceGlyphs(
                source = sourceBitmap,
                ocrCharacters = allCharacters,
                diagnostics = visualScanDiagnostics,
                diagnosticOcrIds = extraCases.mapTo(mutableSetOf()) { it.first } + selectedTarget.id,
            )
            extraCases.forEach { (targetId, original, replacement) ->
                val target = allCharacters.firstOrNull { it.id == targetId && it.text == original }
                if (target == null) {
                    extraOutput.appendLine("CASE $original->$replacement: OCR target id=$targetId not found.")
                } else {
                    saveDigitScanOverlay(
                        sourceBitmap,
                        visualScan,
                        targetId,
                        replacement,
                        File(checkNotNull(appContext.getExternalFilesDir(null)), "receipt-scan-$original-to-$replacement.png"),
                    )
                    try {
                        val extraCapture = captureTextCharacterSnapshots(
                            image = sourceBitmap.asImageBitmap(),
                            characters = listOf(target),
                            referenceCharacters = allCharacters,
                            replacements = listOf(replacement),
                        )
                        extraOutput.appendLine("CASE $original->$replacement: capture PASS; archive=${extraCapture.snapshots.single().rendererReadbackFieldHashes.size}/79")
                        extraOutput.appendLine(extraCapture.diagnostics.joinToString("\n"))
                        val extraPatch = PythonReferenceReplacement.replace(
                            context = appContext,
                            source = sourceBitmap,
                            selectedCharacters = listOf(target),
                            referenceCharacters = allCharacters,
                            replacements = listOf(replacement),
                        )
                        extraOutput.appendLine("CASE $original->$replacement: replacement PASS; changedPixels=${extraPatch.changedPixels}")
                        extraOutput.appendLine(extraPatch.reports.joinToString("\n"))
                        extraPatch.bitmap.asAndroidBitmap().recycle()
                    } catch (failure: TextReplacementCaptureException) {
                        extraOutput.appendLine("CASE $original->$replacement: capture BLOCKED by strict sample validation.")
                        extraOutput.appendLine(failure.message ?: failure.javaClass.name)
                        extraOutput.appendLine(failure.diagnostics.joinToString("\n"))
                        assertTrue(
                            "Candidate filter details are missing for $original->$replacement",
                            failure.diagnostics.any { it.contains("样本候选逐级过滤") },
                        )
                    }
                }
            }
            extraOutput.insert(0, visualScanDiagnostics.joinToString("\n") + "\n")
            File(checkNotNull(appContext.getExternalFilesDir(null)), "receipt-additional-digit-cases.txt")
                .writeText(extraOutput.toString())

            val reportText = buildString {
                appendLine("Engine: bundled Python reference via Chaquopy")
                appendLine("Additional digit cases: " + extraCases.joinToString { "${it.second}->${it.third}" })
                appendLine(extraOutput.toString())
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
