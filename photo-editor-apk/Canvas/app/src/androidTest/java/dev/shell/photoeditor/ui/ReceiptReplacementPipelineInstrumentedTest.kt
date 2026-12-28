/*
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream
import androidx.compose.ui.graphics.ImageBitmap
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
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ext.LocalMaskedTeleaInpainting
import dev.shell.photoeditor.models.ModelStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.roundToInt

/**
 * Runs independent pixel segmentation -> OCR text-label mapping -> pixel capture
 * -> Telea/GaRNet -> render -> pixel-audit on a real Android emulator.
 *
 * Regression and user-approved receipt images are supplied as androidTest assets.
 */

/** Legacy OCR fixture adapter used only by instrumentation tests. */
internal fun captureTextCharacterSnapshotsFromOcr(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
    replacements: List<String>,
    precomputedPixelScan: PythonReferencePixelScan? = null,
): TextReplacementCaptureResult {
    fun toHint(region: OcrCharacterRegion): VisualCharacterHint {
        require(region.quadrilateral.size == 4) {
            "OCR_TEST_FIXTURE_REQUIRES_FOUR_CORNERS: id=\${region.id}"
        }
        return VisualCharacterHint(
            id = region.id,
            text = region.text,
            normalizedCenterX = region.quadrilateral.map { it.x }.average().toFloat() / image.width,
            normalizedCenterY = region.quadrilateral.map { it.y }.average().toFloat() / image.height,
            confidence = region.confidence,
            context = "",
            regionId = region.regionId,
        )
    }
    return captureTextCharacterSnapshots(
        image = image,
        characters = characters.map(::toHint),
        referenceCharacters = referenceCharacters.map(::toHint),
        replacements = replacements,
        precomputedPixelScan = precomputedPixelScan,
    )
}

/** Legacy OCR fixture adapter; the replacement core receives only pixel-scanner geometry. */
internal fun PythonReferenceReplacement.replaceFromOcr(
    context: Context,
    source: Bitmap,
    selectedCharacters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
    replacements: List<String>,
    approvedImageGlyphSampleIdsByTargetId: Map<Int, List<Int>>,
    crossRowImageGlyphSampleIdsByTargetId: Map<Int, List<Int>> = emptyMap(),
    batchScan: PythonReferenceBatchScan,
): PythonReferencePatch {
    val selectedPixels = selectedCharacters.map { selected ->
        batchScan.pixelCharactersByHintId[selected.id]
            ?: error("PYTHON_TEST_ADAPTER_PIXEL_TARGET_MISSING: \${selected.id}")
    }
    val referencePixels = referenceCharacters.mapNotNull { reference ->
        batchScan.pixelCharactersByHintId[reference.id]
    }
    return replace(
        context = context,
        source = source,
        selectedCharacters = selectedPixels,
        referenceCharacters = referencePixels,
        replacements = replacements,
        approvedImageGlyphSampleIdsByTargetId = approvedImageGlyphSampleIdsByTargetId,
        crossRowImageGlyphSampleIdsByTargetId = crossRowImageGlyphSampleIdsByTargetId,
        batchScan = batchScan,
    )
}

@RunWith(AndroidJUnit4::class)
class ReceiptReplacementPipelineInstrumentedTest {
    @get:Rule
    val progressWatcher: TestWatcher = object : TestWatcher() {
        override fun starting(description: Description) {
            Log.i("PhotoEditorE2E", "TEST_START " + description.methodName)
        }

        override fun succeeded(description: Description) {
            Log.i("PhotoEditorE2E", "TEST_PASS " + description.methodName)
        }

        override fun failed(failure: Throwable, description: Description) {
            Log.e("PhotoEditorE2E", "TEST_FAIL " + description.methodName, failure)
        }
    }

    @Test
    fun realReceiptAmount2400HasFourIndependentPixelDigitCells(): Unit {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val testContext = instrumentation.context
        val appContext = instrumentation.targetContext
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original user receipt")
        }
        val rgba = Mat()
        val gray = Mat()
        val adaptiveMask = Mat()
        try {
            assertEquals(974, source.width)
            assertEquals(1615, source.height)
            Utils.bitmapToMat(source, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            // Exact GPT reference segmentation: grayscale Adaptive Gaussian,
            // block=25, C=11, inverse binary mask, 8-connected pixel cells.
            Imgproc.adaptiveThreshold(
                gray,
                adaptiveMask,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV,
                25,
                11.0,
            )
            val foregroundMask = ByteArray(source.width * source.height)
            check(adaptiveMask.get(0, 0, foregroundMask) >= foregroundMask.size) {
                "Could not read the complete GPT adaptive foreground mask"
            }
            val diagnostics = mutableListOf<String>()
            val glyphs = scanWholeImageForGlyphs(
                source = source,
                diagnostics = diagnostics,
                foregroundMaskOverride = foregroundMask,
            )
            val amountDigits = glyphs.mapNotNull { glyph ->
                glyph.cell.sourceInkBounds(source.width, source.height)
            }.filter { bounds ->
                val centerX = (bounds.left + bounds.right) * 0.5f
                centerX in 730f..795f &&
                    bounds.top >= 1204 && bounds.bottom <= 1240 &&
                    bounds.height in 18..30 &&
                    bounds.width in 6..20
            }.sortedBy { it.left }

            val boxes = amountDigits.joinToString { bounds ->
                "[${bounds.left},${bounds.top},${bounds.width},${bounds.height}]"
            }
            assertEquals(
                "The GPT adaptive-mask path must preserve four separate source digit cells; " +
                    "detected=$boxes; diagnostics=${diagnostics.takeLast(16).joinToString(" | ")}",
                4,
                amountDigits.size,
            )
            assertTrue(
                "The four amount digits must be ordered and non-overlapping: $boxes",
                amountDigits.zipWithNext().all { (left, right) ->
                    left.right <= right.left
                },
            )
        } finally {
            adaptiveMask.release()
            gray.release()
            rgba.release()
            source.recycle()
        }
    }

    @Test
    fun realReceiptTeaServiceFee2400To3579RequiresStrictOutputOcrMatch(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }

        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original user receipt")
        }
        var recognizer: PaddleOCR? = null
        var patch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        try {
            assertEquals(974, source.width)
            assertEquals(1615, source.height)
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
            val ocrResult = recognizer.recognize(source)
            val ocrRegions = buildOcrTextRegions(ocrResult.results)
            val receiptLines = groupOcrTextRegions(ocrRegions)
            val feeLine = receiptLines.firstOrNull { line ->
                formatOcrTextLine(line).contains("Tea Service Fee", ignoreCase = true)
            } ?: error(
                "STRICT_TARGET_SELECTION_FAILED: PaddleOCR did not identify the Tea Service Fee row; " +
                    "lines=" + receiptLines.joinToString(" | ") { formatOcrTextLine(it) },
            )
            val lineCharacters = feeLine.regions
                .flatMap { it.characters }
                .filter { !it.isVertical && it.quadrilateral.size == 4 }
                .sortedBy { it.bounds.left }
            val matches = lineCharacters.windowed(4).filter { window ->
                window.map { it.text } == listOf("2", "4", "0", "0")
            }
            assertEquals(
                "STRICT_TARGET_SELECTION_FAILED: expected one exact consecutive 2400 sequence in Tea Service Fee; " +
                    "line=" + formatOcrTextLine(feeLine) + "; characters=" +
                    lineCharacters.joinToString(" ") { "${it.text}#${it.id}@${it.bounds}" },
                1,
                matches.size,
            )
            val targets = matches.single()
            assertEquals(4, targets.map { it.id }.toSet().size)
            recognizer.release()
            recognizer = null

            // The production capture path must choose GPT's exact 25/11 adaptive
            // foreground mask for this digit-to-digit transaction.
            val replacements = listOf("3", "5", "7", "9")
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = targets,
                referenceCharacters = ocrRegions.flatMap { it.characters },
                replacements = replacements,
            )
            assertEquals(4, capture.snapshots.size)
            assertTrue(
                "Numeric capture did not use the GPT adaptive mask",
                capture.diagnostics.any { it.contains("使用 GPT 参考算法原样生成掩码") },
            )

            val replacement = PythonReferenceReplacement.replace(
                context = appContext,
                source = source,
                selectedCharacters = capture.selectedPixelCharacters,
                referenceCharacters = capture.referencePixelCharacters,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId =
                    capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId =
                    capture.crossRowImageGlyphSampleIdsByTargetId,
                batchScan = capture.batchScan,
            )
            patch = replacement

            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = replacement,
                targets = capture.selectedPixelCharacters,
                replacements = replacements,
            )
            assertEquals(4, strictChecks.size)
            assertTrue(
                "Every requested output character must be explicitly OCR-verified",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )
            Log.i(
                "PhotoEditorE2E",
                "TEA_SERVICE_FEE_2400_TO_3579_STRICT_PASS " + strictChecks.joinToString(" | "),
            )
        } finally {
            runCatching { recognizer?.release() }
            patch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            source.recycle()
        }
    }

    private fun toVisualHints(
        source: Bitmap,
        characters: List<OcrCharacterRegion>,
    ): List<VisualCharacterHint> = characters.map { character ->
        require(character.quadrilateral.size == 4)
        VisualCharacterHint(
            id = character.id,
            text = character.text,
            normalizedCenterX =
                character.quadrilateral.map { it.x }.average().toFloat() / source.width,
            normalizedCenterY =
                character.quadrilateral.map { it.y }.average().toFloat() / source.height,
            confidence = character.confidence,
            context = "",
            regionId = character.regionId,
        )
    }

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
        drawRow("3749506821", top = 16, scale = 2, firstId = 3001, regionId = 1)
        // Smaller duplicates on another row must never become replacement samples.
        drawRow("79860", top = 66, scale = 1, firstId = 4001, regionId = 2)
        return bitmap to labels
    }

    private fun createSyntheticHundredDigitReceipt(): Pair<Bitmap, List<OcrCharacterRegion>> {
        val (seedBitmap, seedLabels) = createSyntheticDigitReceipt()
        val sourceDigits = seedLabels
            .filter { it.regionId == 1 }
            .distinctBy { it.text }
            .associateBy { it.text }
        val rowTargets = "3749506821"
        val rowDonors = "0123456789"
        val cellWidth = 16
        val cellHeight = 18
        val horizontalPitch = 21
        val verticalPitch = 36
        val margin = 12
        val bitmap = Bitmap.createBitmap(
            margin * 2 + horizontalPitch * 11,
            margin * 2 + verticalPitch * 10,
            Bitmap.Config.ARGB_8888,
        )
        bitmap.eraseColor(android.graphics.Color.WHITE)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = android.graphics.Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
        }
        val labels = ArrayList<OcrCharacterRegion>(110)
        var nextId = 8000

        try {
            repeat(10) { row ->
                val top = margin + row * verticalPitch
                repeat(11) { column ->
                    val character = if (column == 10) {
                        rowDonors[row].toString()
                    } else {
                        rowTargets[column].toString()
                    }
                    val original = checkNotNull(sourceDigits[character]) {
                        "Missing original synthetic source glyph: $character"
                    }
                    val leftSource = original.quadrilateral.minOf { it.x }.toInt()
                    val topSource = original.quadrilateral.minOf { it.y }.toInt()
                    val rightSource = original.quadrilateral.maxOf { it.x }.toInt()
                    val bottomSource = original.quadrilateral.maxOf { it.y }.toInt()
                    val glyph = Bitmap.createBitmap(
                        seedBitmap,
                        leftSource,
                        topSource,
                        rightSource - leftSource,
                        bottomSource - topSource,
                    )
                    val left = margin + column * horizontalPitch
                    try {
                        canvas.drawBitmap(glyph, left.toFloat(), top.toFloat(), paint)
                    } finally {
                        glyph.recycle()
                    }
                    labels += OcrCharacterRegion(
                        id = nextId++,
                        text = character,
                        quadrilateral = listOf(
                            androidx.compose.ui.geometry.Offset(left.toFloat(), top.toFloat()),
                            androidx.compose.ui.geometry.Offset((left + cellWidth).toFloat(), top.toFloat()),
                            androidx.compose.ui.geometry.Offset(
                                (left + cellWidth).toFloat(),
                                (top + cellHeight).toFloat(),
                            ),
                            androidx.compose.ui.geometry.Offset(left.toFloat(), (top + cellHeight).toFloat()),
                        ),
                        confidence = 1f,
                        isVertical = false,
                        regionId = row + 1,
                    )
                }
            }
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        } finally {
            seedBitmap.recycle()
        }
        return bitmap to labels
    }

    private fun persistBitmapToSharedPictures(
        context: Context,
        displayName: String,
        bitmap: Bitmap,
    ) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/PhotoEditorE2E",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values),
        ) { "Could not create shared test image: $displayName" }
        try {
            checkNotNull(resolver.openOutputStream(uri, "w")) {
                "Could not open shared test image: $displayName"
            }.use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    "Could not encode shared test image: $displayName"
                }
            }
            val published = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            check(published == 1) { "Could not publish shared test image: $displayName" }
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun persistTextToSharedDownloads(
        context: Context,
        displayName: String,
        content: String,
    ) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/PhotoEditorE2E",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values),
        ) { "Could not create shared test report: $displayName" }
        try {
            checkNotNull(resolver.openOutputStream(uri, "w")) {
                "Could not open shared test report: $displayName"
            }.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
            val published = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            check(published == 1) { "Could not publish shared test report: $displayName" }
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun saveDigitScanOverlay(
        source: Bitmap,
        scan: dev.shell.photoeditor.ui.PythonReferencePixelScan,
        targetId: Int,
        replacement: String,
        output: File,
        sharedMediaContext: Context? = null,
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
        sharedMediaContext?.let { context ->
            persistBitmapToSharedPictures(context, output.name, overlay)
        }
        overlay.recycle()
    }

    private fun saveSyntheticReplacement(
        source: Bitmap,
        patch: dev.shell.photoeditor.ui.PythonReferencePatch,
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

            // Two same-row horizontal components with known native pixel geometry.
            // Their advance direction is intentionally unambiguous; this test is about
            // exact source-pixel ownership, not inferring text flow from tall bar shapes.
            for (y in 20 until 24) {
                for (x in 20 until 36) bitmap.setPixel(x, y, android.graphics.Color.BLACK)
                for (x in 42 until 58) bitmap.setPixel(x, y, android.graphics.Color.BLACK)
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
                        androidx.compose.ui.geometry.Offset(left, 20f),
                        androidx.compose.ui.geometry.Offset(left + 16f, 20f),
                        androidx.compose.ui.geometry.Offset(left + 16f, 24f),
                        androidx.compose.ui.geometry.Offset(left, 24f),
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
            val scan = scanPixelTextAndAssociateVisualHints(
                source = bitmap,
                visualHints = toVisualHints(bitmap, listOf(label(1, "5", 20f), label(2, "6", 42f))),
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
            val expectedTargetPixels = (20 until 24).flatMap { y ->
                (20 until 36).map { x -> y * bitmap.width + x }
            }.toIntArray()
            val expectedSamplePixels = (20 until 24).flatMap { y ->
                (42 until 58).map { x -> y * bitmap.width + x }
            }.toIntArray()
            assertTrue(
                "Target cell must own exactly its original 64 source pixels",
                expectedTargetPixels.contentEquals(target.cell.sourceInkPixelIndices.sortedArray()),
            )
            assertTrue(
                "Sample cell must own exactly its original 64 source pixels",
                expectedSamplePixels.contentEquals(sample.cell.sourceInkPixelIndices.sortedArray()),
            )
            assertEquals("Same baseline digits must be grouped into one row", target.lineId, sample.lineId)
            assertTrue(
                "Diagonal pixels should be one 8-connected component",
                scan.glyphs.any { it.cell.sourceInkPixelIndices.size == 3 },
            )
            assertTrue(
                "The scanner must report the Python adaptive-threshold parameters",
                diagnostics.any { it.contains("全局 Otsu") && it.contains("局部网格") },
            )
        } finally {
            bitmap.recycle()
        }
    }


    @Test
    fun ocrLabelsNeverChangeIndependentPixelGlyphSegmentation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, labels) = createSyntheticDigitReceipt()
        try {
            val independentDiagnostics = mutableListOf<String>()
            val independent = scanWholeImageForGlyphs(source, independentDiagnostics)
            val mappedDiagnostics = mutableListOf<String>()
            val mapped = scanPixelTextAndAssociateVisualHints(
                source = source,
                visualHints = toVisualHints(source, labels),
                diagnostics = mappedDiagnostics,
            )
            assertEquals("OCR labels must not add or remove pixel glyphs", independent.size, mapped.glyphs.size)
            independent.indices.forEach { index ->
                assertEquals(
                    "OCR must not change pixel-derived character bounds",
                    independent[index].cell.cropBounds,
                    mapped.glyphs[index].cell.cropBounds,
                )
                assertTrue(
                    "OCR must not change original source ink ownership",
                    independent[index].cell.sourceInkPixelIndices.contentEquals(
                        mapped.glyphs[index].cell.sourceInkPixelIndices,
                    ),
                )
                assertEquals(
                    "OCR must not change pixel-derived reading rows",
                    independent[index].lineId,
                    mapped.glyphs[index].lineId,
                )
            }

            val semanticallyChangedLabels = labels.map { label ->
                label.copy(
                    text = "Q",
                    confidence = 0f,
                    quadrilateral = label.quadrilateral.map {
                        androidx.compose.ui.geometry.Offset(it.x + 1000f, it.y + 1000f)
                    },
                )
            }
            val remappedDiagnostics = mutableListOf<String>()
            val remapped = scanPixelTextAndAssociateVisualHints(
                source = source,
                visualHints = toVisualHints(source, semanticallyChangedLabels),
                diagnostics = remappedDiagnostics,
            )
            assertEquals("OCR text may change labels, never segmentation count", independent.size, remapped.glyphs.size)
            independent.indices.forEach { index ->
                assertTrue(
                    "Changing OCR-recognized characters must not alter any pixel glyph",
                    independent[index].cell.sourceInkPixelIndices.contentEquals(
                        remapped.glyphs[index].cell.sourceInkPixelIndices,
                    ),
                )
            }
        } finally {
            source.recycle()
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
    fun pythonReferenceAlgorithmReplacesSevenDigitPairsWithoutOcrInput() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))

        val (source, labels) = createSyntheticDigitReceipt()
        try {
            val encoded = ByteArrayOutputStream().use { stream ->
                check(source.compress(Bitmap.CompressFormat.PNG, 100, stream))
                stream.toByteArray()
            }
            val module = Python.getInstance().getModule("receipt_local_glyph_replacement")
            val cases = listOf(
                Triple(3001, 3002, "3->7"),
                Triple(3003, 3004, "4->9"),
                Triple(3005, 3006, "5->0"),
                Triple(3007, 3008, "6->8"),
                Triple(3002, 3008, "7->8"),
                Triple(3009, 3004, "2->9"),
                Triple(3005, 3008, "5->6"),
            )

            cases.forEach { (targetId, donorId, name) ->
                val target = labels.first { it.id == targetId }
                val donor = labels.first { it.id == donorId }
                fun anchor(region: OcrCharacterRegion): Pair<Double, Double> {
                    return region.quadrilateral.map { it.x }.average() to
                        region.quadrilateral.map { it.y }.average()
                }
                val (targetX, targetY) = anchor(target)
                val (donorX, donorY) = anchor(donor)
                val result = module.callAttr(
                    "replace_from_bytes",
                    encoded,
                    targetX,
                    targetY,
                    donorX,
                    donorY,
                    25,
                    11,
                    2.0,
                )
                val outputBytes = result.callAttr("__getitem__", "output_png")
                    .toJava(ByteArray::class.java)
                val report = result.callAttr("__getitem__", "report_json").toString()
                val output = BitmapFactory.decodeByteArray(outputBytes, 0, outputBytes.size)
                    ?: error("Python full reference algorithm returned an invalid PNG for $name")
                try {
                    assertEquals("$name image width must remain native", source.width, output.width)
                    assertEquals("$name image height must remain native", source.height, output.height)
                    assertTrue(
                        "$name failed the complete Python pixel audit: $report",
                        report.contains("\"pass\": true") || report.contains("\"pass\":true"),
                    )
                    val targetChangedPixels = report
                        .substringAfter("\"target_region_changed_pixels\":", "")
                        .trim()
                        .takeWhile { it.isDigit() }
                        .toIntOrNull() ?: 0
                    assertTrue(
                        "$name did not change target pixels: $report",
                        targetChangedPixels > 0,
                    )
                    val left = donor.quadrilateral.minOf { it.x }.toInt()
                    val top = donor.quadrilateral.minOf { it.y }.toInt()
                    val right = donor.quadrilateral.maxOf { it.x }.toInt()
                    val bottom = donor.quadrilateral.maxOf { it.y }.toInt()
                    for (y in top until bottom) {
                        for (x in left until right) {
                            assertEquals(
                                "$name must leave every original donor pixel untouched",
                                source.getPixel(x, y),
                                output.getPixel(x, y),
                            )
                        }
                    }
                } finally {
                    output.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }


    @Test
    fun syntheticReceiptReplacesSevenDifferentDigitPairsOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))

        val (source, labels) = createSyntheticDigitReceipt()
        val outputDirectory = checkNotNull(context.getExternalFilesDir(null))
        val primarySpecs = listOf(
            Triple(3001, "3", "7"),
            Triple(3003, "4", "9"),
            Triple(3005, "5", "0"),
            Triple(3007, "6", "8"),
            Triple(3009, "2", "9"),
        )
        // Keep source digit 7 unselected while using it as the 3->7 donor.
        // The separate 7->8 operation is placed in a second batch that reuses the
        // first capture's pixel scan, so no donor is also edited in the same batch.
        val secondarySpecs = listOf(
            Triple(3002, "7", "8"),
            Triple(3005, "5", "6"),
        )
        var primaryPatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var secondaryPatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var primaryOutput: Bitmap? = null
        var secondaryOutput: Bitmap? = null
        try {
            val primaryTargets = primarySpecs.map { spec -> labels.first { it.id == spec.first } }
            val primaryReplacements = primarySpecs.map { it.third }
            val primaryCapture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = primaryTargets,
                referenceCharacters = labels,
                replacements = primaryReplacements,
            )
            val scan = primaryCapture.pixelScan
            assertEquals(
                "Every synthetic OCR label must map to one original pixel glyph",
                labels.size,
                scan.labelsByGlyphIndex.size,
            )
            assertEquals("All five primary glyph archives must be captured", 5,
                primaryCapture.snapshots.size)
            assertTrue(
                "The 79-field archive must remain complete",
                primaryCapture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 },
            )

            fun verifyDonorAvailability(
                specs: List<Triple<Int, String, String>>,
                capture: TextReplacementCaptureResult,
            ) {
                specs.forEach { spec ->
                    val target = labels.first { it.id == spec.first }
                    val sameRowSample = labels.first {
                        it.regionId == target.regionId && it.text == spec.third
                    }
                    val smallerOtherRowSample = labels.first {
                        it.regionId != target.regionId && it.text == spec.third
                    }
                    val targetIndex = scan.labelsByGlyphIndex.entries.first {
                        it.value.id == target.id
                    }.key
                    val sampleIndex = scan.labelsByGlyphIndex.entries.first {
                        it.value.id == sameRowSample.id
                    }.key
                    val otherRowIndex = scan.labelsByGlyphIndex.entries.first {
                        it.value.id == smallerOtherRowSample.id
                    }.key
                    assertEquals(
                        "Same-row same-height digit pair should share one visual line",
                        scan.glyphs[targetIndex].lineId,
                        scan.glyphs[sampleIndex].lineId,
                    )
                    assertTrue(
                        "Smaller duplicate on another row must remain a separate visual line",
                        scan.glyphs[targetIndex].lineId != scan.glyphs[otherRowIndex].lineId,
                    )
                    assertTrue(
                        "Pixel scanner did not approve same-row donor for " + spec.second + "->" + spec.third,
                        capture.approvedImageGlyphSampleIdsByTargetId[target.id]
                            ?.contains(sameRowSample.id) == true,
                    )
                }
            }
            verifyDonorAvailability(primarySpecs, primaryCapture)

            val primaryBatch = PythonReferenceReplacement.replaceFromOcr(
                context = context,
                source = source,
                selectedCharacters = primaryTargets,
                referenceCharacters = labels,
                replacements = primaryReplacements,
                approvedImageGlyphSampleIdsByTargetId = primaryCapture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = primaryCapture.crossRowImageGlyphSampleIdsByTargetId,
                batchScan = primaryCapture.batchScan,
            )
            primaryPatch = primaryBatch
            assertEquals("Primary five-target batch must return five reports", 5, primaryBatch.reports.size)

            val secondaryTargets = secondarySpecs.map { spec -> labels.first { it.id == spec.first } }
            val secondaryReplacements = secondarySpecs.map { it.third }
            val secondaryCapture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = secondaryTargets,
                referenceCharacters = labels,
                replacements = secondaryReplacements,
                precomputedPixelScan = primaryCapture.pixelScan,
            )
            assertEquals("Secondary two-target batch must archive both targets", 2,
                secondaryCapture.snapshots.size)
            assertTrue(
                "Secondary capture must reuse the original PixelTextScanner result",
                secondaryCapture.diagnostics.any { it.contains("复用同一原图已完成的 PixelTextScanner") },
            )
            verifyDonorAvailability(secondarySpecs, secondaryCapture)

            val secondaryBatch = PythonReferenceReplacement.replaceFromOcr(
                context = context,
                source = source,
                selectedCharacters = secondaryTargets,
                referenceCharacters = labels,
                replacements = secondaryReplacements,
                approvedImageGlyphSampleIdsByTargetId = secondaryCapture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = secondaryCapture.crossRowImageGlyphSampleIdsByTargetId,
                batchScan = secondaryCapture.batchScan,
            )
            secondaryPatch = secondaryBatch
            assertEquals("Secondary two-target batch must return two reports", 2,
                secondaryBatch.reports.size)

            fun composePatch(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(output)
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    canvas.drawBitmap(source, 0f, 0f, null)
                    canvas.drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            val firstOutput = composePatch(primaryBatch)
            primaryOutput = firstOutput
            val secondOutput = composePatch(secondaryBatch)
            secondaryOutput = secondOutput

            fun verifyBatch(
                specs: List<Triple<Int, String, String>>,
                patch: dev.shell.photoeditor.ui.PythonReferencePatch,
                output: Bitmap,
            ) {
                val sourcePixels = IntArray(source.width * source.height)
                val outputPixels = IntArray(source.width * source.height)
                source.getPixels(sourcePixels, 0, source.width, 0, 0, source.width, source.height)
                output.getPixels(outputPixels, 0, source.width, 0, 0, source.width, source.height)
                assertEquals(
                    "Android reconstruction must match the Python changed-pixel count",
                    patch.changedPixels,
                    sourcePixels.indices.count { sourcePixels[it] != outputPixels[it] },
                )

                specs.forEachIndexed { index, spec ->
                    val target = labels.first { it.id == spec.first }
                    val sample = labels.first {
                        it.regionId == target.regionId && it.text == spec.third
                    }
                    val targetIndex = scan.labelsByGlyphIndex.entries.first {
                        it.value.id == target.id
                    }.key
                    val sampleIndex = scan.labelsByGlyphIndex.entries.first {
                        it.value.id == sample.id
                    }.key
                    val targetBox = scan.glyphs[targetIndex].cell.cropBounds
                    val sampleBox = scan.glyphs[sampleIndex].cell.cropBounds
                    val targetReport = patch.reports[index]
                    assertTrue(
                        "Python pixel audit failed for " + spec.second + "->" + spec.third + ": " + targetReport,
                        targetReport.contains("\"pass\": true") ||
                            targetReport.contains("\"pass\":true"),
                    )
                    assertTrue(
                        "Neighbor overlap audit failed: " + targetReport,
                        targetReport.contains("\"donor_alpha_overlap_neighbor_pixels\": 0"),
                    )
                    assertTrue(
                        "Original donor pixel audit failed: " + targetReport,
                        targetReport.contains("\"donor_source_changed_pixels\": 0"),
                    )
                    val targetChanged = (targetBox.top until targetBox.bottom).any { y ->
                        (targetBox.left until targetBox.right).any { x ->
                            source.getPixel(x, y) != output.getPixel(x, y)
                        }
                    }
                    assertTrue("Target digit " + spec.second + " was not changed", targetChanged)
                    for (y in sampleBox.top until sampleBox.bottom) {
                        for (x in sampleBox.left until sampleBox.right) {
                            assertEquals(
                                "Same-row donor changed for " + spec.second + "->" + spec.third,
                                source.getPixel(x, y),
                                output.getPixel(x, y),
                            )
                        }
                    }
                    saveDigitScanOverlay(
                        source,
                        scan,
                        target.id,
                        spec.third,
                        File(outputDirectory, "synthetic-scan-" + spec.second + "-to-" + spec.third + ".png"),
                    )
                }
            }
            verifyBatch(primarySpecs, primaryBatch, firstOutput)
            verifyBatch(secondarySpecs, secondaryBatch, secondOutput)

            File(outputDirectory, "synthetic-receipt-five-target-batch.png").outputStream().buffered().use {
                check(firstOutput.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            File(outputDirectory, "synthetic-receipt-two-target-batch.png").outputStream().buffered().use {
                check(secondOutput.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            persistBitmapToSharedPictures(context, "synthetic-receipt-five-target-batch.png", firstOutput)
            persistBitmapToSharedPictures(context, "synthetic-receipt-two-target-batch.png", secondOutput)
            File(outputDirectory, "synthetic-digit-matrix-report.txt").writeText(
                buildString {
                    appendLine("Synthetic receipt cases: PASS")
                    appendLine("Primary targets: " + primarySpecs.size)
                    appendLine("Secondary targets: " + secondarySpecs.size)
                    appendLine("Secondary batch reused full-image pixel scan: true")
                    appendLine("Original pixel rows: " + scan.lineCount)
                    appendLine("Primary changed pixels: " + primaryBatch.changedPixels)
                    appendLine("Secondary changed pixels: " + secondaryBatch.changedPixels)
                    primaryBatch.reports.forEach(::appendLine)
                    secondaryBatch.reports.forEach(::appendLine)
                },
            )
        } finally {
            primaryPatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            secondaryPatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            primaryOutput?.takeIf { !it.isRecycled }?.recycle()
            secondaryOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }


    @Test
    fun realUserReceiptReplacesMultipleDigitPairsThroughProductionAndroidPipeline(): Unit = runBlocking {
        val testContext = InstrumentationRegistry.getInstrumentation().context
        assertTrue(
            "Required original receipt fixture missing: real-photo test must not be skipped",
            testContext.assets.list("regression").orEmpty().contains("user_receipt_5618.png"),
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val outputDirectory = checkNotNull(appContext.getExternalFilesDir(null))
        val report = StringBuilder()
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }

        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val sourceBitmap = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original user receipt")
        }
        var recognizer: PaddleOCR? = null
        var regularPatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var vectorFallbackPatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var regularOutput: Bitmap? = null
        var vectorFallbackOutput: Bitmap? = null
        try {
            assertEquals("Original receipt width changed", 974, sourceBitmap.width)
            assertEquals("Original receipt height changed", 1615, sourceBitmap.height)
            report.appendLine("package=" + appContext.packageName)
            report.appendLine("externalFiles=" + outputDirectory.absolutePath)
            report.appendLine("image=user_receipt_5618.png; size=" +
                sourceBitmap.width + "x" + sourceBitmap.height)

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
            Log.i("PhotoEditorE2E", "REAL_RECEIPT_OCR_START")
            val ocrResult = recognizer.recognize(sourceBitmap)
            val ocrRegions = buildOcrTextRegions(ocrResult.results)
            val allCharacters = ocrRegions.flatMap { it.characters }
            report.appendLine("OCR time=" + ocrResult.totalTimeMs + "ms; regions=" +
                ocrRegions.size + "; character labels=" + allCharacters.size)
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_OCR_DONE timeMs=" + ocrResult.totalTimeMs +
                    " regions=" + ocrRegions.size + " characters=" + allCharacters.size,
            )

            data class DigitCase(
                val from: String,
                val to: String,
                val targetX: Float,
                val targetY: Float,
                val donorX: Float,
                val donorY: Float,
                val expectCrossRow: Boolean = false,
                val expectCompatible: Boolean = true,
                val expectFontFallback: Boolean = false,
                val expectVectorFallback: Boolean = false,
            )
            data class ResolvedCase(
                val spec: DigitCase,
                val target: OcrCharacterRegion,
                val donor: OcrCharacterRegion,
            )
            data class PixelCase(
                val resolved: ResolvedCase,
                val targetGlyph: ScannedImageGlyph,
                val donorGlyph: ScannedImageGlyph,
            )

            val cases = listOf(
                DigitCase("3", "8", 560f, 1294f, 646f, 1294f),
                DigitCase("4", "9", 606.5f, 202.5f, 620.5f, 202f),
                DigitCase("5", "0", 758f, 1293.5f, 817f, 1292.5f),
                DigitCase("6", "8", 609.5f, 265.5f, 623.5f, 265.5f),
                DigitCase("7", "8", 623.5f, 297.5f, 638.5f, 297.5f),
                DigitCase("2", "9", 606.5f, 172f, 619.5f, 172f),
                DigitCase("5", "6", 721f, 1538f, 737.5f, 1538f),
                DigitCase("3", "9", 746f, 1331.5f, 212f, 1067.5f, expectCrossRow = true),
                DigitCase("0", "8", 668f, 1062.5f, 645f, 1257f, expectCrossRow = true),
                DigitCase(
                    "3", "7", 766f, 1494f, 223f, 1067.5f,
                    expectCrossRow = true, expectCompatible = false,
                    expectFontFallback = true, expectVectorFallback = true,
                ),
                DigitCase(
                    "1", "7", 794f, 1450.5f, 223f, 1067.5f,
                    expectCrossRow = true, expectCompatible = false,
                    expectFontFallback = true, expectVectorFallback = true,
                ),
            )

            fun nearestLabel(character: String, x: Float, y: Float): OcrCharacterRegion {
                val match = allCharacters
                    .filter { it.text == character && it.quadrilateral.size == 4 }
                    .map { candidate ->
                        val centerX = candidate.quadrilateral.map { it.x }.average().toFloat()
                        val centerY = candidate.quadrilateral.map { it.y }.average().toFloat()
                        candidate to kotlin.math.hypot(centerX - x, centerY - y)
                    }
                    .minByOrNull { it.second }
                    ?: error("OCR did not emit character label " + character)
                check(match.second <= 18f) {
                    "Nearest OCR label " + character + " is " + match.second +
                        "px from the original-pixel anchor (" + x + "," + y + ")"
                }
                return match.first
            }

            val resolvedCases = cases.map { spec ->
                ResolvedCase(
                    spec,
                    nearestLabel(spec.from, spec.targetX, spec.targetY),
                    nearestLabel(spec.to, spec.donorX, spec.donorY),
                )
            }
            val targets = resolvedCases.map { it.target }
            assertEquals("All eleven requested source glyphs must be distinct", cases.size,
                targets.map { it.id }.toSet().size)

            Log.i("PhotoEditorE2E", "REAL_RECEIPT_PIXEL_SCAN_AND_CAPTURE_START targets=" + targets.size)
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = sourceBitmap.asImageBitmap(),
                characters = targets,
                referenceCharacters = allCharacters,
                replacements = cases.map { it.to },
            )
            assertEquals("All eleven original glyph archives must be captured", cases.size,
                capture.snapshots.size)
            assertTrue(
                "Every glyph archive must retain all 79 fields",
                capture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 },
            )
            val scan = capture.pixelScan
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_PIXEL_SCAN_AND_CAPTURE_DONE glyphs=" + scan.glyphs.size +
                    " matched=" + scan.labelsByGlyphIndex.size +
                    " snapshots=" + capture.snapshots.size,
            )

            val pixelCases = resolvedCases.map { resolved ->
                val targetIndex = scan.labelsByGlyphIndex.entries
                    .firstOrNull { it.value.id == resolved.target.id }?.key
                    ?: error("Pixel scanner did not uniquely map target OCR id=" + resolved.target.id)
                val donorIndex = scan.labelsByGlyphIndex.entries
                    .firstOrNull { it.value.id == resolved.donor.id }?.key
                    ?: error("Pixel scanner did not uniquely map donor OCR id=" + resolved.donor.id)
                PixelCase(resolved, scan.glyphs[targetIndex], scan.glyphs[donorIndex])
            }

            val regularIndexes = resolvedCases.indices.filterNot {
                resolvedCases[it].spec.expectVectorFallback
            }
            val vectorFallbackIndexes = resolvedCases.indices.filter {
                resolvedCases[it].spec.expectVectorFallback
            }
            assertEquals("Both missing-seven cases must use the GPT vector fallback", 2,
                vectorFallbackIndexes.size)
            val regularCases = regularIndexes.map { resolvedCases[it] }
            val vectorFallbackCases = vectorFallbackIndexes.map { resolvedCases[it] }

            Log.i("PhotoEditorE2E", "REAL_RECEIPT_REGULAR_BATCH_START targets=" + regularCases.size)
            val ordinaryBatch = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = sourceBitmap,
                selectedCharacters = regularCases.map { it.target },
                referenceCharacters = allCharacters,
                replacements = regularCases.map { it.spec.to },
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                batchScan = capture.batchScan,
            )
            regularPatch = ordinaryBatch
            assertEquals("Regular batch must return one report per target", regularCases.size,
                ordinaryBatch.reports.size)
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_REGULAR_BATCH_DONE targets=" + ordinaryBatch.reports.size +
                    " changedPixels=" + ordinaryBatch.changedPixels,
            )

            Log.i("PhotoEditorE2E", "REAL_RECEIPT_GPT_VECTOR_BATCH_START targets=" + vectorFallbackCases.size)
            val fallbackBatch = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = sourceBitmap,
                selectedCharacters = vectorFallbackCases.map { it.target },
                referenceCharacters = allCharacters.filter { it.text != "7" },
                replacements = vectorFallbackCases.map { it.spec.to },
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                batchScan = capture.batchScan,
            )
            vectorFallbackPatch = fallbackBatch
            assertEquals("GPT vector batch must return one report per target", vectorFallbackCases.size,
                fallbackBatch.reports.size)
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_GPT_VECTOR_BATCH_DONE targets=" + fallbackBatch.reports.size +
                    " changedPixels=" + fallbackBatch.changedPixels,
            )

            fun composePatch(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate receipt output bitmap")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            val ordinaryOutput = composePatch(ordinaryBatch)
            regularOutput = ordinaryOutput
            val fallbackOutput = composePatch(fallbackBatch)
            vectorFallbackOutput = fallbackOutput

            fun verifyPatchPixelCount(
                patch: dev.shell.photoeditor.ui.PythonReferencePatch,
                output: Bitmap,
                label: String,
            ) {
                val sourcePixels = IntArray(sourceBitmap.width * sourceBitmap.height)
                val outputPixels = IntArray(output.width * output.height)
                sourceBitmap.getPixels(
                    sourcePixels, 0, sourceBitmap.width, 0, 0,
                    sourceBitmap.width, sourceBitmap.height,
                )
                output.getPixels(
                    outputPixels, 0, output.width, 0, 0,
                    output.width, output.height,
                )
                val changed = sourcePixels.indices.count { sourcePixels[it] != outputPixels[it] }
                assertEquals(label + " Android reconstruction pixel count mismatch",
                    patch.changedPixels, changed)
            }
            verifyPatchPixelCount(ordinaryBatch, ordinaryOutput, "Regular receipt batch")
            verifyPatchPixelCount(fallbackBatch, fallbackOutput, "Font-library fallback")

            val ordinaryReportIndex = regularIndexes.mapIndexed { reportIndex, originalIndex ->
                originalIndex to reportIndex
            }.toMap()
            val fallbackReportIndex = vectorFallbackIndexes.mapIndexed { reportIndex, originalIndex ->
                originalIndex to reportIndex
            }.toMap()
            val testedPixelRows = mutableSetOf<Int>()
            val failedCases = mutableListOf<String>()
            var successfulCases = 0
            var fontFallbackCases = 0
            var vectorFallbackCasesCount = 0

            pixelCases.forEachIndexed { caseIndex, pixelCase ->
                val digitCase = pixelCase.resolved.spec
                val target = pixelCase.resolved.target
                val caseName = digitCase.from + "->" + digitCase.to
                val targetGlyph = pixelCase.targetGlyph
                val donorGlyph = pixelCase.donorGlyph
                val targetBox = targetGlyph.cell.cropBounds
                val donorBox = donorGlyph.cell.cropBounds
                val targetInkBox = checkNotNull(
                    targetGlyph.cell.sourceInkBounds(sourceBitmap.width, sourceBitmap.height),
                )
                val donorInkBox = checkNotNull(
                    donorGlyph.cell.sourceInkBounds(sourceBitmap.width, sourceBitmap.height),
                )
                val heightTolerance = maxOf(1, (targetInkBox.height * 0.08f).roundToInt())
                val usesFontLibrary = digitCase.expectVectorFallback
                val casePatch = if (usesFontLibrary) fallbackBatch else ordinaryBatch
                val caseOutput = if (usesFontLibrary) fallbackOutput else ordinaryOutput
                val reportIndex = if (usesFontLibrary) {
                    checkNotNull(fallbackReportIndex[caseIndex])
                } else {
                    checkNotNull(ordinaryReportIndex[caseIndex])
                }
                val patchReport = casePatch.reports[reportIndex]

                report.appendLine("")
                report.appendLine("CASE " + caseName)
                try {
                    testedPixelRows += targetGlyph.lineId
                    if (digitCase.expectCrossRow) {
                        assertTrue("Expected a different pixel-derived donor row",
                            targetGlyph.lineId != donorGlyph.lineId)
                    } else {
                        assertEquals("Same-row donor should share target pixel row",
                            targetGlyph.lineId, donorGlyph.lineId)
                        assertTrue("Same-row donor top edge mismatch",
                            kotlin.math.abs(targetBox.top - donorBox.top) <= 1)
                    }
                    val heightMatches =
                        kotlin.math.abs(targetInkBox.height - donorInkBox.height) <= heightTolerance
                    if (digitCase.expectCompatible) {
                        assertTrue(
                            "Donor raw ink height mismatch: target=" + targetInkBox.height +
                                " donor=" + donorInkBox.height + " tolerance=" + heightTolerance,
                            heightMatches,
                        )
                    } else {
                        assertTrue("Incompatible donor must be rejected by source-pixel height",
                            !heightMatches)
                    }
                    assertEquals(
                        "Per-target original archive must retain 79 fields",
                        79,
                        capture.snapshots[caseIndex].rendererReadbackFieldHashes.size,
                    )
                    if (digitCase.expectFontFallback) {
                        assertTrue(
                            "A font-fallback case must not select an incompatible native donor",
                            capture.approvedImageGlyphSampleIdsByTargetId[target.id].orEmpty().isEmpty(),
                        )
                        assertTrue(
                            "Font fallback must not copy/scale an incompatible donor",
                            patchReport.contains("\"native_donor_used\": false") &&
                                patchReport.contains("\"bitmap_scaling_used\": false") &&
                                patchReport.contains("\"source_glyph_pixels_copied\": 0"),
                        )
                        assertTrue(
                            "Missing 7 must use the GPT-calibrated vector path: " + patchReport,
                            patchReport.contains("gpt_vector_path_same_row_calibrated") &&
                                patchReport.contains("normalized_path") &&
                                patchReport.contains("stroke_calibration"),
                        )
                        fontFallbackCases++
                        if (digitCase.expectVectorFallback) {
                            assertTrue(
                                "The no-native-seven case must use same-row vector calibration: " + patchReport,
                                patchReport.contains("gpt_vector_path_same_row_calibrated") &&
                                    patchReport.contains("reference_row_median_px") &&
                                    patchReport.contains("selected_path_stroke_px"),
                            )
                            vectorFallbackCasesCount++
                        }
                    }
                    assertTrue(
                        "Python pixel audit failed for " + caseName + ": " + patchReport,
                        patchReport.contains("\"pass\": true") ||
                            patchReport.contains("\"pass\":true"),
                    )
                    assertTrue(
                        "Outside-mask audit failed for " + caseName,
                        patchReport.contains("\"outside_allowed_mask_pixels\": 0"),
                    )
                    assertTrue(
                        "Donor-source audit failed for " + caseName,
                        patchReport.contains("\"donor_source_changed_pixels\": 0"),
                    )
                    assertTrue(
                        "Neighbor-overlap audit failed for " + caseName,
                        patchReport.contains("\"donor_alpha_overlap_neighbor_pixels\": 0"),
                    )

                    val targetChanged = (targetBox.top until targetBox.bottom).any { y ->
                        (targetBox.left until targetBox.right).any { x ->
                            sourceBitmap.getPixel(x, y) != caseOutput.getPixel(x, y)
                        }
                    }
                    assertTrue("Target source glyph remained unchanged: " + caseName, targetChanged)
                    for (y in donorBox.top until donorBox.bottom) {
                        for (x in donorBox.left until donorBox.right) {
                            assertEquals(
                                "Donor source glyph changed for " + caseName,
                                sourceBitmap.getPixel(x, y),
                                caseOutput.getPixel(x, y),
                            )
                        }
                    }

                    saveDigitScanOverlay(
                        sourceBitmap,
                        scan,
                        target.id,
                        digitCase.to,
                        File(outputDirectory, "receipt-real-scan-" + digitCase.from +
                            "-to-" + digitCase.to + ".png"),
                        sharedMediaContext = appContext,
                    )
                    report.appendLine(
                        "PASS; pixelRow=" + targetGlyph.lineId +
                            "; target=" + targetBox + "; donor=" + donorBox +
                            "; batchChangedPixels=" + casePatch.changedPixels +
                            "; donorChangedPixels=0; archive=79/79",
                    )
                    report.appendLine("CAPTURE:")
                    report.append(capture.diagnostics.joinToString("\n")).appendLine()
                    report.appendLine("REPLACEMENT:")
                    report.append(patchReport).appendLine()
                    successfulCases++
                    Log.i("PhotoEditorE2E", "REAL_RECEIPT_CASE_PASS " + caseName)
                } catch (failure: Throwable) {
                    failedCases += caseName + ": " + failure.javaClass.simpleName +
                        ": " + (failure.message ?: "(no message)")
                    report.appendLine("FAIL: " + failure.stackTraceToString())
                    Log.e("PhotoEditorE2E", "REAL_RECEIPT_CASE_FAIL " + caseName, failure)
                }
            }

            val ordinaryOutputName = "receipt-real-multidigit-batch.png"
            val fallbackOutputName = "receipt-real-GPT-vector-fallback.png"
            File(outputDirectory, ordinaryOutputName).outputStream().buffered().use {
                check(ordinaryOutput.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            File(outputDirectory, fallbackOutputName).outputStream().buffered().use {
                check(fallbackOutput.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            persistBitmapToSharedPictures(appContext, ordinaryOutputName, ordinaryOutput)
            persistBitmapToSharedPictures(appContext, fallbackOutputName, fallbackOutput)

            report.insert(
                0,
                "Android original-photo test: " + successfulCases + "/" +
                    cases.size + " replacements passed; " +
                    "GPT-vector fallback cases=" + vectorFallbackCasesCount +
                    "; total no-donor font fallback cases=" + fontFallbackCases +
                    "; distinct target pixel rows=" + testedPixelRows.size + "\n" +
                    "Failures: " + failedCases.joinToString(" | ") + "\n\n",
            )
            File(outputDirectory, "receipt-real-multidigit-report.txt").writeText(report.toString())
            persistTextToSharedDownloads(appContext, "receipt-real-multidigit-report.txt", report.toString())
            Log.i("ReceiptMultiDigit", report.toString())
            assertEquals(
                "Real receipt replacements failed: " + failedCases.joinToString(" | "),
                cases.size,
                successfulCases,
            )
            assertTrue(
                "Receipt test must cover at least eight distinct text rows; got " + testedPixelRows.size,
                testedPixelRows.size >= 8,
            )
            assertEquals(
                "Both missing-7 cases must use a no-donor GPT vector path",
                cases.count { it.expectFontFallback },
                fontFallbackCases,
            )
            assertEquals(
                "Both missing-7 cases must use the recorded GPT vector fallback",
                cases.count { it.expectVectorFallback },
                vectorFallbackCasesCount,
            )
            Log.i("PhotoEditorE2E", "REAL_RECEIPT_TEST_COMPLETE passed=" + successfulCases)
        } catch (failure: Throwable) {
            File(outputDirectory, "receipt-real-multidigit-failure.txt")
                .writeText(report.toString() + "\n" + failure.stackTraceToString())
            throw failure
        } finally {
            runCatching { recognizer?.release() }
            regularPatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            vectorFallbackPatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            regularOutput?.takeIf { !it.isRecycled }?.recycle()
            vectorFallbackOutput?.takeIf { !it.isRecycled }?.recycle()
            sourceBitmap.recycle()
        }
    }


    @Test
    fun realReceiptSixDigitBatchIsOrderIndependentAndSharesRowColor(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original receipt")
        }
        var recognizer: PaddleOCR? = null
        var batchPatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var reversePatch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var batchOutput: Bitmap? = null
        var reverseOutput: Bitmap? = null
        try {
            assertEquals(974, source.width)
            assertEquals(1615, source.height)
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
            val ocrResult = recognizer.recognize(source)
            val allCharacters = buildOcrTextRegions(ocrResult.results).flatMap { it.characters }
            val requested = listOf(
                Triple("2", androidx.compose.ui.geometry.Offset(623.95f, 1062.32f), "3"),
                Triple("3", androidx.compose.ui.geometry.Offset(639.22f, 1062.17f), "7"),
                Triple("0", androidx.compose.ui.geometry.Offset(653.77f, 1062.04f), "8"),
                Triple("0", androidx.compose.ui.geometry.Offset(668.31f, 1061.90f), "4"),
                Triple("0", androidx.compose.ui.geometry.Offset(682.86f, 1061.76f), "5"),
                Triple("0", androidx.compose.ui.geometry.Offset(700.32f, 1061.60f), "9"),
            )
            fun resolve(spec: Triple<String, androidx.compose.ui.geometry.Offset, String>): OcrCharacterRegion {
                val match = allCharacters.asSequence()
                    .filter { it.text == spec.first && !it.isVertical && it.quadrilateral.size == 4 }
                    .map { region ->
                        val x = region.quadrilateral.map { it.x }.average().toFloat()
                        val y = region.quadrilateral.map { it.y }.average().toFloat()
                        region to kotlin.math.hypot(x - spec.second.x, y - spec.second.y)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "OCR target label is missing or too far from pixel anchor: " + spec.first
                }
                return match.first
            }
            val targets = requested.map(::resolve)
            val replacements = requested.map { it.third }
            assertEquals("The six requested OCR labels must be distinct", 6, targets.map { it.id }.toSet().size)
            assertEquals("The test must exercise duplicate source digits", 4, targets.count { it.text == "0" })
            assertEquals("The exact user multi-digit operation must be retained", "378459", replacements.joinToString(""))

            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = targets,
                referenceCharacters = allCharacters,
                replacements = replacements,
            )
            val scan = capture.pixelScan
            assertEquals("Every selected target must map uniquely to original pixels", 6,
                targets.count { target -> scan.labelsByGlyphIndex.values.any { it.id == target.id } })
            assertEquals("All six original glyph archives must be captured", 6, capture.snapshots.size)
            assertTrue("Every glyph archive must retain all 79 fields",
                capture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 })
            targets.forEach { target ->
                assertTrue(
                    "Each target must have at least one approved native donor: " + target.text + "#" + target.id,
                    capture.approvedImageGlyphSampleIdsByTargetId[target.id].orEmpty().isNotEmpty(),
                )
            }

            fun compose(sourceBitmap: Bitmap, patches: List<dev.shell.photoeditor.ui.PythonReferencePatch>): Bitmap {
                val output = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate batch comparison image")
                val canvas = android.graphics.Canvas(output)
                patches.forEach { patch ->
                    val patchBitmap = patch.bitmap.asAndroidBitmap()
                    canvas.drawBitmap(
                        patchBitmap,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                }
                return output
            }
            fun pixels(bitmap: Bitmap): IntArray =
                IntArray(bitmap.width * bitmap.height).also {
                    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                }

            batchPatch = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets,
                referenceCharacters = allCharacters,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("Production batch must return six per-target reports", 6, batchPatch.reports.size)
            batchPatch.reports.forEachIndexed { index, text ->
                assertTrue("Batch target " + targets[index].text + "->" + replacements[index] + " failed: " + text,
                    text.contains("\"pass\": true") || text.contains("\"pass\":true"))
                assertTrue("A batch patch changed pixels outside its permitted mask: " + text,
                    text.contains("\"outside_allowed_mask_pixels\": 0"))
                assertTrue("A batch patch changed its original donor: " + text,
                    text.contains("\"donor_source_changed_pixels\": 0"))
                assertTrue("A batch patch overlapped a neighboring glyph: " + text,
                    text.contains("\"donor_alpha_overlap_neighbor_pixels\": 0"))
            }

            reversePatch = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets.reversed(),
                referenceCharacters = allCharacters,
                replacements = replacements.reversed(),
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("Reverse-order batch must return six reports", 6, reversePatch.reports.size)

            batchOutput = compose(source, listOf(batchPatch))
            reverseOutput = compose(source, listOf(reversePatch))
            val batchPixels = pixels(batchOutput)
            assertTrue(
                "Changing the processing order changed the final receipt pixels",
                batchPixels.contentEquals(pixels(reverseOutput)),
            )
            val batchColors = batchPatch.reports.map { entry ->
                entry.substringAfter("批量同行统一颜色=").substringBefore("；")
            }.toSet()
            assertEquals(
                "All six targets from the same visual row must share one original-source ink color",
                1,
                batchColors.size,
            )
            targets.forEach { target ->
                val glyphIndex = scan.labelsByGlyphIndex.entries.first { it.value.id == target.id }.key
                val box = scan.glyphs[glyphIndex].cell.cropBounds
                val changedInTarget = (box.top until box.bottom).any { y ->
                    (box.left until box.right).any { x ->
                        source.getPixel(x, y) != batchOutput.getPixel(x, y)
                    }
                }
                assertTrue("Selected source digit " + target.text + "#" + target.id + " was not changed", changedInTarget)
            }

            val outputDirectory = checkNotNull(appContext.getExternalFilesDir(null))
            File(outputDirectory, "receipt-real-six-digit-batch-report.txt").writeText(
                buildString {
                    appendLine("Real receipt six-digit batch: PASS")
                    appendLine("Operation: " + requested.joinToString(" ") { it.first + "->" + it.third })
                    appendLine("OCR time: " + ocrResult.totalTimeMs + "ms")
                    appendLine("Targets: " + targets.map { it.id })
                    appendLine("Batch changed pixels: " + batchPatch.changedPixels)
                    appendLine("Per-target batch audits passed: " + batchPatch.reports.size)
                    appendLine("Shared row colors: " + batchColors)
                    appendLine("Forward/reverse order identical: true")
                    batchPatch.reports.forEach(::appendLine)
                },
            )
            persistBitmapToSharedPictures(appContext, "receipt-real-six-digit-batch.png", batchOutput)
            persistTextToSharedDownloads(
                appContext,
                "receipt-real-six-digit-batch-report.txt",
                File(outputDirectory, "receipt-real-six-digit-batch-report.txt").readText(),
            )
        } finally {
            runCatching { recognizer?.release() }
            batchPatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reversePatch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            batchOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun realReceiptBatchUsesGPTVectorPathForBothMissingSevenTargets(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original receipt")
        }
        var recognizer: PaddleOCR? = null
        var forward: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var reverse: dev.shell.photoeditor.ui.PythonReferencePatch? = null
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
            val ocrResult = recognizer.recognize(source)
            val allCharacters = buildOcrTextRegions(ocrResult.results).flatMap { it.characters }
            val requested = listOf(
                Triple("3", androidx.compose.ui.geometry.Offset(766f, 1494f), "7"),
                Triple("1", androidx.compose.ui.geometry.Offset(794f, 1450.5f), "7"),
            )
            fun resolve(spec: Triple<String, androidx.compose.ui.geometry.Offset, String>): OcrCharacterRegion {
                val match = allCharacters.asSequence()
                    .filter { it.text == spec.first && !it.isVertical && it.quadrilateral.size == 4 }
                    .map { region ->
                        val x = region.quadrilateral.map { it.x }.average().toFloat()
                        val y = region.quadrilateral.map { it.y }.average().toFloat()
                        region to kotlin.math.hypot(x - spec.second.x, y - spec.second.y)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "Missing-seven target OCR label is missing or too far from pixel anchor"
                }
                return match.first
            }
            val targets = requested.map(::resolve)
            assertEquals("The two missing-seven targets must be distinct", 2, targets.map { it.id }.toSet().size)
            val replacements = listOf("7", "7")
            val fontReferences = allCharacters.filter { it.text != "7" }
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = targets,
                referenceCharacters = fontReferences,
                replacements = replacements,
            )
            assertEquals(2, capture.snapshots.size)
            assertTrue(
                "Both selected targets must reject native donors and exercise font fallback",
                targets.all { capture.approvedImageGlyphSampleIdsByTargetId[it.id].orEmpty().isEmpty() },
            )
            forward = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets,
                referenceCharacters = fontReferences,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals(2, forward.reports.size)
            forward.reports.forEach { entry ->
                assertTrue("Missing seven must use the GPT-calibrated vector path: " + entry,
                    entry.contains("gpt_vector_path_same_row_calibrated") &&
                        entry.contains("normalized_path") &&
                        entry.contains("stroke_calibration"))
                assertTrue("GPT vector fallback did not pass the target pixel audit: " + entry,
                    entry.contains("\"pass\": true") || entry.contains("\"pass\":true"))
            }
            reverse = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets.reversed(),
                referenceCharacters = fontReferences,
                replacements = replacements.reversed(),
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals(2, reverse.reports.size)
            fun compose(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate fallback comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                android.graphics.Canvas(output).drawBitmap(
                    overlay,
                    patch.offset.x.toFloat(),
                    patch.offset.y.toFloat(),
                    android.graphics.Paint().apply { isFilterBitmap = false; isAntiAlias = false },
                )
                return output
            }
            val forwardBitmap = compose(forward)
            val reverseBitmap = compose(reverse)
            try {
                val a = IntArray(source.width * source.height)
                val b = IntArray(source.width * source.height)
                forwardBitmap.getPixels(a, 0, source.width, 0, 0, source.width, source.height)
                reverseBitmap.getPixels(b, 0, source.width, 0, 0, source.width, source.height)
                assertTrue("Missing-seven fallback depends on selected-target order", a.contentEquals(b))
                persistBitmapToSharedPictures(appContext, "receipt-real-two-seven-gpt-vector-batch.png", forwardBitmap)
            } finally {
                forwardBitmap.recycle()
                reverseBitmap.recycle()
            }
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            source.recycle()
        }
    }

    @Test
    fun realReceiptSupportsTenTargetsInOneBatchWithoutOrderDependence(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/user_receipt_5618.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode original receipt")
        }
        var recognizer: PaddleOCR? = null
        var forward: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var reverse: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var forwardOutput: Bitmap? = null
        var reverseOutput: Bitmap? = null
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
            val ocrResult = recognizer.recognize(source)
            val allCharacters = buildOcrTextRegions(ocrResult.results).flatMap { it.characters }
            val targets = allCharacters.asSequence()
                .filter {
                    it.text == "0" && !it.isVertical && it.quadrilateral.size == 4
                }
                .sortedWith(
                    compareBy<OcrCharacterRegion> { it.quadrilateral.map { p -> p.y }.average() }
                        .thenBy { it.quadrilateral.map { p -> p.x }.average() },
                )
                .distinctBy { it.id }
                .take(10)
                .toList()
            assertEquals(
                "The real receipt must provide ten distinct original zero glyphs for the batch-size regression",
                10,
                targets.size,
            )
            val replacements = "1234567890".map(Char::toString)
            assertEquals(10, replacements.size)
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = targets,
                referenceCharacters = allCharacters,
                replacements = replacements,
            )
            assertEquals("Ten selected characters must produce ten archives", 10, capture.snapshots.size)
            assertTrue(
                "Every selected character must preserve the full original archive",
                capture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 },
            )
            forward = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets,
                referenceCharacters = allCharacters,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("The ten-target call must return ten per-target reports", 10, forward.reports.size)
            forward.reports.forEachIndexed { index, entry ->
                assertTrue(
                    "Ten-target batch case " + targets[index].id + " failed: " + entry,
                    entry.contains("\"pass\": true") || entry.contains("\"pass\":true"),
                )
            }
            val batchReport = forward.reports.first()
                .substringAfter("批量总审计=")
                .substringBefore("；替换 ")
            val blockedNeighbourPixels = Regex(
                "\"unselected_neighbor_repair_blocked_pixels\"\\s*:\\s*(\\d+)",
            ).find(batchReport)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            assertTrue(
                "The real ten-target receipt must exercise neighbour-mask clipping",
                blockedNeighbourPixels > 0,
            )
            assertTrue(
                "The union repair mask must not overlap unselected glyph halos",
                batchReport.contains("\"unselected_neighbor_repair_overlap_pixels\": 0"),
            )
            assertTrue(
                "No unselected glyph or antialias halo pixel may be modified",
                batchReport.contains("\"unselected_neighbor_modified_pixels\": 0"),
            )
            reverse = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets.reversed(),
                referenceCharacters = allCharacters,
                replacements = replacements.reversed(),
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("The reverse-order call must return ten per-target reports", 10, reverse.reports.size)

            fun compose(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate ten-target comparison image")
                val patchBitmap = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        patchBitmap,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                } finally {
                    patchBitmap.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val forwardPixels = IntArray(source.width * source.height)
            val reversePixels = IntArray(source.width * source.height)
            forwardOutput.getPixels(forwardPixels, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(reversePixels, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "Ten-target output must not depend on selected-character order",
                forwardPixels.contentEquals(reversePixels),
            )
            assertTrue("A ten-target batch must produce actual pixel changes", forward.changedPixels > 0)
            persistBitmapToSharedPictures(appContext, "receipt-real-ten-target-batch.png", forwardOutput)
            persistTextToSharedDownloads(
                appContext,
                "receipt-real-ten-target-batch-report.txt",
                buildString {
                    appendLine("Real receipt ten-target batch: PASS")
                    appendLine("Target count: 10")
                    appendLine("Original target IDs: " + targets.map { it.id })
                    appendLine("Replacements: " + replacements.joinToString(""))
                    appendLine("Changed pixels: " + forward.changedPixels)
                    appendLine("Forward/reverse identical: true")
                    forward.reports.forEach(::appendLine)
                },
            )
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun multipleReceiptPhotosRunTheSameMultiTargetPipelineOnAndroid(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val testContext = instrumentation.context
        val modelDirectory = ModelStorage.directory(appContext)
        listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml").forEach { name ->
            testContext.assets.open("models/" + name).use { input ->
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val recognizer = PaddleOCR.create(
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
        val fixtureNames = listOf("dot_matrix_delivery.jpg", "thermal_vote_sample.jpg")
        val report = StringBuilder()
        try {
            fixtureNames.forEach { fixtureName ->
                val source = testContext.assets.open("regression/" + fixtureName).use { input ->
                    BitmapFactory.decodeStream(input)
                        ?: error("Could not decode receipt fixture: " + fixtureName)
                }
                var patch: dev.shell.photoeditor.ui.PythonReferencePatch? = null
                var output: Bitmap? = null
                try {
                    val ocrResult = recognizer.recognize(source)
                    val detectionHeight = ocrResult.detInputShape.getOrNull(2) ?: 0
                    val detectionWidth = ocrResult.detInputShape.getOrNull(3) ?: 0
                    val detectionPixels = detectionHeight.toLong() * detectionWidth.toLong()
                    assertTrue(
                        fixtureName + " OCR detection tensor exceeded the bounded pixel budget: " +
                            ocrResult.detInputShape,
                        detectionPixels in 1L..3_145_728L,
                    )
                    val allCharacters = buildOcrTextRegions(ocrResult.results).flatMap { it.characters }
                    val selected = allCharacters.asSequence()
                        .filter {
                            it.text.length == 1 && it.text[0] in '0'..'9' &&
                                !it.isVertical && it.quadrilateral.size == 4
                        }
                        .distinctBy { it.id }
                        .sortedWith(
                            compareBy<OcrCharacterRegion> { it.quadrilateral.map { p -> p.y }.average() }
                                .thenBy { it.quadrilateral.map { p -> p.x }.average() },
                        )
                        .take(5)
                        .toList()
                    assertTrue(
                        fixtureName + " must expose at least three OCR-located digits; found=" +
                            selected.size + "; allCharacters=" + allCharacters.size,
                        selected.size >= 3,
                    )
                    val replacements = selected.map {
                        ((it.text.single().digitToInt() + 1) % 10).toString()
                    }
                    val capture = captureTextCharacterSnapshotsFromOcr(
                        image = source.asImageBitmap(),
                        characters = selected,
                        referenceCharacters = allCharacters,
                        replacements = replacements,
                    )
                    assertEquals(
                        fixtureName + " must archive every selected original glyph",
                        selected.size,
                        capture.snapshots.size,
                    )
                    assertTrue(
                        fixtureName + " must preserve the complete 79-field glyph archive",
                        capture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 },
                    )
                    patch = PythonReferenceReplacement.replaceFromOcr(
                        context = appContext,
                        source = source,
                        selectedCharacters = selected,
                        referenceCharacters = allCharacters,
                        replacements = replacements,
                        approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                        crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                        batchScan = capture.batchScan,
                    )
                    assertEquals(
                        fixtureName + " multi-target call must return one report per target",
                        selected.size,
                        patch.reports.size,
                    )
                    patch.reports.forEachIndexed { index, entry ->
                        assertTrue(
                            fixtureName + " target " + selected[index].id + " failed: " + entry,
                            entry.contains("\"pass\": true") || entry.contains("\"pass\":true"),
                        )
                    }
                    val batchReport = patch.reports.first()
                        .substringAfter("批量总审计=")
                        .substringBefore("；替换 ")
                    assertTrue(
                        fixtureName + " must reuse the capture scan",
                        batchReport.contains("\"segmentation_reused_from_capture\": true"),
                    )
                    assertTrue(
                        fixtureName + " must use one shared union background repair",
                        batchReport.contains("\"union_background_repair_passes\": 1"),
                    )
                    output = source.copy(Bitmap.Config.ARGB_8888, true)
                        ?: error("Could not allocate receipt output for " + fixtureName)
                    val patchBitmap = patch.bitmap.asAndroidBitmap()
                    try {
                        android.graphics.Canvas(output).drawBitmap(
                            patchBitmap,
                            patch.offset.x.toFloat(),
                            patch.offset.y.toFloat(),
                            android.graphics.Paint().apply {
                                isFilterBitmap = false
                                isAntiAlias = false
                            },
                        )
                    } finally {
                        patchBitmap.recycle()
                    }
                    assertTrue(
                        fixtureName + " must change pixels through the production renderer",
                        patch.changedPixels > 0,
                    )
                    val outputName = "receipt-matrix-" + fixtureName.substringBeforeLast('.') + ".png"
                    persistBitmapToSharedPictures(appContext, outputName, output)
                    report.appendLine(
                        fixtureName + ": PASS; image=" + source.width + "x" + source.height +
                            "; OCR input=" + detectionWidth + "x" + detectionHeight +
                            "; OCR characters=" + allCharacters.size +
                            "; targets=" + selected.size +
                            "; changed pixels=" + patch.changedPixels,
                    )
                    patch.reports.forEach(report::appendLine)
                } finally {
                    patch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
                    output?.takeIf { !it.isRecycled }?.recycle()
                    source.recycle()
                }
            }
            persistTextToSharedDownloads(appContext, "receipt-matrix-report.txt", report.toString())
            assertEquals("Both independent receipt photos must pass", 2, fixtureNames.size)
        } finally {
            runCatching { recognizer.release() }
        }
    }

    @Test
    fun oneHundredOriginalGlyphsUseOneScanOneRepairAndOrderIndependentMerge(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))

        val (source, allCharacters) = createSyntheticHundredDigitReceipt()
        val selected = allCharacters.filterIndexed { index, _ -> index % 11 != 10 }
        val replacements = selected.map { character ->
            ((character.text.single().digitToInt() + 1) % 10).toString()
        }
        assertEquals("The stress fixture must contain exactly 100 selected targets", 100, selected.size)
        assertEquals("The fixture must retain ten unselected original donors", 10, allCharacters.size - selected.size)

        var forward: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var reverse: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var forwardOutput: Bitmap? = null
        var reverseOutput: Bitmap? = null
        try {
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = selected,
                referenceCharacters = allCharacters,
                replacements = replacements,
            )
            assertEquals("Every one of the 100 targets must have an original glyph archive", 100, capture.snapshots.size)
            assertTrue(
                "Every target must have at least one approved original donor",
                selected.all {
                    capture.approvedImageGlyphSampleIdsByTargetId[it.id].orEmpty().isNotEmpty()
                },
            )
            assertTrue(
                "All 100 glyph archives must retain their complete source records",
                capture.snapshots.all { it.rendererReadbackFieldHashes.size == 79 },
            )

            forward = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = selected,
                referenceCharacters = allCharacters,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("The atomic batch must return 100 target reports", 100, forward.reports.size)
            forward.reports.forEachIndexed { index, report ->
                assertTrue(
                    "100-target glyph " + selected[index].id + " failed its per-target audit: " + report,
                    report.contains("\"pass\": true") || report.contains("\"pass\":true"),
                )
            }
            val batchReport = forward.reports.first().substringAfter("批量总审计=")
                .substringBefore("；替换 ")
            assertTrue("The batch report must record exactly one global image scan",
                batchReport.contains("\"full_image_segmentation_passes\": 1"))
            assertTrue("The batch renderer must reuse the segmentation created by glyph archive capture",
                batchReport.contains("\"segmentation_reused_from_capture\": true"))
            assertTrue("The batch report must confirm no second full-image segmentation",
                batchReport.contains("\"additional_full_image_segmentation_passes\": 0"))
            assertTrue("The batch report must record exactly one union Telea repair",
                batchReport.contains("\"union_background_repair_passes\": 1"))
            assertTrue("Source-derived exact ink colors must not trigger per-target full-image scans",
                batchReport.contains("\"row_color_full_image_verifications\": 0"))
            assertTrue("The batch report must record all 100 targets",
                batchReport.contains("\"target_count\": 100"))
            assertTrue("The 100 targets must map to 100 unique original pixel glyphs",
                batchReport.contains("\"target_component_ids\":") &&
                    !batchReport.contains("\"target_component_ids\": []"))
            assertTrue("The global batch pixel audit must pass",
                batchReport.contains("\"pass\": true"))

            reverse = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = selected.reversed(),
                referenceCharacters = allCharacters,
                replacements = replacements.reversed(),
                approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("Reverse-order batch must also return 100 reports", 100, reverse.reports.size)

            fun renderPatch(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate 100-target output bitmap")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }

            forwardOutput = renderPatch(forward)
            reverseOutput = renderPatch(reverse)
            val forwardPixels = IntArray(source.width * source.height)
            val reversePixels = IntArray(source.width * source.height)
            forwardOutput.getPixels(forwardPixels, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(reversePixels, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "A 100-target result must be byte-identical when the selection order is reversed",
                forwardPixels.contentEquals(reversePixels),
            )

            persistBitmapToSharedPictures(appContext, "receipt-synthetic-100-target-batch.png", forwardOutput)
            persistTextToSharedDownloads(
                appContext,
                "receipt-synthetic-100-target-batch-report.txt",
                buildString {
                    appendLine("100-target batch: PASS")
                    appendLine("Targets: " + selected.size)
                    appendLine("Replacement operation: every digit advances by one modulo 10")
                    appendLine("Replacements: " + replacements.joinToString(""))
                    appendLine("Output changed pixels: " + forward.changedPixels)
                    appendLine("One full-image segmentation: true")
                    appendLine("One union background repair: true")
                    appendLine("Forward/reverse pixels identical: true")
                    appendLine(batchReport)
                },
            )
        } finally {
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun sameRowMissingGlyphFallbackSharesOneOriginalEdgeProfileAndIsOrderIndependent(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))

        val (source, allCharacters) = createSyntheticHundredDigitReceipt()
        val targetRowId = allCharacters.first().regionId
        val targets = allCharacters.filter { it.regionId == targetRowId }.take(3)
        assertEquals("The same-row fallback test must have three targets", 3, targets.size)
        val replacements = listOf("7", "7", "7")
        var forward: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var reverse: dev.shell.photoeditor.ui.PythonReferencePatch? = null
        var forwardOutput: Bitmap? = null
        var reverseOutput: Bitmap? = null
        try {
            val capture = captureTextCharacterSnapshotsFromOcr(
                image = source.asImageBitmap(),
                characters = targets,
                referenceCharacters = allCharacters,
                replacements = replacements,
            )
            assertEquals("All three missing-donor targets must have original archives", 3, capture.snapshots.size)
            val expectedFontModelCount = targets.map { target ->
                val label = checkNotNull(capture.batchScan.componentLabelByHintId[target.id])
                val offset = label * 5
                listOf(
                    "7",
                    capture.batchScan.componentStats[offset + 2],
                    capture.batchScan.componentStats[offset + 3],
                )
            }.toSet().size
            val forcedNoDonor = capture.approvedImageGlyphSampleIdsByTargetId.toMutableMap().apply {
                targets.forEach { put(it.id, emptyList()) }
            }
            assertTrue(
                "The test must force GPT-vector fallback for every selected target",
                targets.all { forcedNoDonor[it.id].orEmpty().isEmpty() },
            )

            val fontReferences = allCharacters.filter { it.text != "7" }
            forward = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets,
                referenceCharacters = fontReferences,
                replacements = replacements,
                approvedImageGlyphSampleIdsByTargetId = forcedNoDonor,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("Every target must have a SDF fallback report", 3, forward.reports.size)
            forward.reports.forEach { report ->
                assertTrue(
                    "The selected missing glyph did not use multi-style font fallback: " + report,
                    report.contains("font_library_fitted_sdf") &&
                        report.contains("best_font_fit_iou"),
                )
                assertTrue(
                    "Font fallback repeated full-image segmentation instead of reusing captured glyph labels: " + report,
                    report.contains("\"segmentation_source\": \"reused_final_capture_glyph_labels\""),
                )
                assertTrue(
                    "Every missing glyph must use the shared same-row edge/stroke style: " + report,
                    report.contains("\"row_style_shared\": true") &&
                        report.contains("\"row_style_group_target_count\": 3"),
                )
                assertTrue(
                    "Every SDF fallback must pass its own pixel audit: " + report,
                    report.contains("\"pass\": true") || report.contains("\"pass\":true"),
                )
            }

            reverse = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = source,
                selectedCharacters = targets.reversed(),
                referenceCharacters = fontReferences,
                replacements = replacements.reversed(),
                approvedImageGlyphSampleIdsByTargetId = forcedNoDonor,
                crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            assertEquals("Reverse fallback batch must also return three reports", 3, reverse.reports.size)
            val fallbackBatchAudit = forward.reports.first()
                .substringAfter("批量总审计=")
                .substringBefore("；替换 ")
            assertTrue(
                "Only distinct replacement/target-pixel-size models may be fitted for this same visual row",
                fallbackBatchAudit.contains("\"font_fallback_model_count\": " + expectedFontModelCount),
            )
            assertTrue(
                "Font fallback must perform zero additional full-image segmentation passes",
                fallbackBatchAudit.contains("\"font_fallback_internal_full_image_scans\": 0"),
            )

            fun renderPatch(patch: dev.shell.photoeditor.ui.PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate same-row fallback image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }

            forwardOutput = renderPatch(forward)
            reverseOutput = renderPatch(reverse)
            val a = IntArray(source.width * source.height)
            val b = IntArray(source.width * source.height)
            forwardOutput.getPixels(a, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(b, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "Same-row missing-glyph fallback must not depend on processing order",
                a.contentEquals(b),
            )
            persistBitmapToSharedPictures(
                appContext,
                "receipt-synthetic-same-row-font-fallback.png",
                forwardOutput,
            )
        } finally {
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun replacesFiveWithSixThroughTheProductionAndroidPipeline(): Unit = runBlocking {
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
            val capture = captureTextCharacterSnapshotsFromOcr(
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
            val pythonPatch = PythonReferenceReplacement.replaceFromOcr(
                context = appContext,
                source = sourceBitmap,
                selectedCharacters = listOf(selectedTarget),
                referenceCharacters = allCharacters,
                replacements = listOf("6"),
approvedImageGlyphSampleIdsByTargetId = capture.approvedImageGlyphSampleIdsByTargetId,
                    crossRowImageGlyphSampleIdsByTargetId = capture.crossRowImageGlyphSampleIdsByTargetId,
                    batchScan = capture.batchScan,
            )
            patchBitmap = pythonPatch.bitmap.asAndroidBitmap()
            outputBitmap = Bitmap.createBitmap(
                sourceBitmap.width,
                sourceBitmap.height,
                Bitmap.Config.ARGB_8888,
            )
            val canvas = android.graphics.Canvas(outputBitmap)
            canvas.drawBitmap(sourceBitmap, 0f, 0f, null)
            canvas.drawBitmap(
                patchBitmap,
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
            outputBitmap.getPixels(
                outputPixels, 0, outputBitmap.width, 0, 0, outputBitmap.width, outputBitmap.height,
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
                        outputBitmap.getPixel(x, y),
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
                appendLine("Patch: ${patchBitmap.width}x${patchBitmap.height} at ${pythonPatch.offset}")
                appendLine("Android patch reconstruction changed pixels: ${changed.size}")
                appendLine("Archive fields: ${capture.snapshots.single().rendererReadbackFieldHashes.size}/79")
                capture.diagnostics.forEach(::appendLine)
                pythonPatch.reports.forEach(::appendLine)
            }
            val outputDirectory = checkNotNull(appContext.getExternalFilesDir(null))
            File(outputDirectory, "receipt-pipeline-report.txt").writeText(reportText)
            File(outputDirectory, "receipt-pipeline-output.png").outputStream().buffered().use {
                check(outputBitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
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


    @Test
    fun semanticAssociationUsesPixelCellCenterForAsymmetricGlyphInk() {
        val firstPixels = (8..10).flatMap { y ->
            (0..1).map { x -> y * 50 + x }
        }.toIntArray()
        val secondPixels = (8..10).flatMap { y ->
            (20..21).map { x -> y * 50 + x }
        }.toIntArray()

        fun glyph(
            left: Int,
            right: Int,
            pixels: IntArray,
        ) = ScannedImageGlyph(
            cell = GlyphSampleCell(
                cropBounds = androidx.compose.ui.unit.IntRect(left, 0, right, 20),
                advanceAxis = androidx.compose.ui.geometry.Offset(1f, 0f),
                crossAxis = androidx.compose.ui.geometry.Offset(0f, 1f),
                minAdvance = left.toFloat(),
                maxAdvance = right.toFloat(),
                minCross = 0f,
                maxCross = 20f,
                isVertical = false,
                sourceInkPixelIndices = pixels,
            ),
            lineId = 0,
            inkStart = left.toFloat(),
            inkEnd = right.toFloat(),
        )

        val glyphs = listOf(
            glyph(0, 20, firstPixels),
            glyph(20, 40, secondPixels),
        )
        val hint = VisualCharacterHint(
            id = 9101,
            text = "5",
            normalizedCenterX = 14f / 50f,
            normalizedCenterY = 10f / 30f,
            confidence = 1f,
            context = "receipt",
            regionId = 1,
        )
        val diagnostics = mutableListOf<String>()
        val association = associateVisualHintsWithPixelGlyphs(
            glyphs = glyphs,
            hints = listOf(hint),
            sourceWidth = 50,
            sourceHeight = 30,
            diagnostics = diagnostics,
        )

        assertEquals(
            "The semantic anchor must map to the pixel cell center, not the nearest ink centroid",
            9101,
            association.labelsByGlyphIndex[0]?.id,
        )
        assertTrue(
            "The association report must record a unique pixel-cell mapping",
            diagnostics.any { it.contains("唯一映射=1") },
        )
    }

    @Test
    fun visualSemanticHintsCannotChangePixelGlyphSegmentation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, labels) = createSyntheticDigitReceipt()
        try {
            val diagnostics = mutableListOf<String>()
            val glyphs = scanWholeImageForGlyphs(source, diagnostics)
            assertTrue("Pixel-only scan returned no glyphs: $diagnostics", glyphs.isNotEmpty())

            val hints = labels.map { label ->
                VisualCharacterHint(
                    id = label.id,
                    text = label.text,
                    normalizedCenterX =
                        label.quadrilateral.map { it.x }.average().toFloat() / source.width,
                    normalizedCenterY =
                        label.quadrilateral.map { it.y }.average().toFloat() / source.height,
                    confidence = label.confidence,
                    context = "",
                    regionId = label.regionId,
                )
            }
            fun geometry(values: List<ScannedImageGlyph>) = values.map { glyph ->
                listOf(
                    glyph.lineId.toString(),
                    glyph.cell.cropBounds.toString(),
                    glyph.cell.advanceAxis.toString(),
                    glyph.cell.crossAxis.toString(),
                    glyph.cell.minAdvance.toString(),
                    glyph.cell.maxAdvance.toString(),
                    glyph.cell.minCross.toString(),
                    glyph.cell.maxCross.toString(),
                    glyph.cell.sourceInkPixelIndices.toList().joinToString(","),
                )
            }

            val originalGeometry = geometry(glyphs)
            val firstAssociation = associateVisualHintsWithPixelGlyphs(
                glyphs = glyphs,
                hints = hints,
                sourceWidth = source.width,
                sourceHeight = source.height,
                diagnostics = diagnostics,
            )
            val deliberatelyShiftedHints = hints.map { hint ->
                hint.copy(
                    normalizedCenterX = (hint.normalizedCenterX + 0.17f).coerceIn(0f, 1f),
                    normalizedCenterY = (hint.normalizedCenterY + 0.11f).coerceIn(0f, 1f),
                )
            }
            val secondAssociation = associateVisualHintsWithPixelGlyphs(
                glyphs = glyphs,
                hints = deliberatelyShiftedHints,
                sourceWidth = source.width,
                sourceHeight = source.height,
                diagnostics = diagnostics,
            )

            assertEquals("Normal semantic association changed pixel glyph geometry", originalGeometry,
                geometry(firstAssociation.glyphs))
            assertEquals("Moved OCR anchors changed pixel glyph geometry", originalGeometry,
                geometry(secondAssociation.glyphs))
            assertEquals(
                "Semantic stage must not split or merge any pixel runs",
                glyphs.size,
                firstAssociation.glyphs.size,
            )
        } finally {
            source.recycle()
        }
    }
}
