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
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ext.LocalMaskedTeleaInpainting
import dev.shell.photoeditor.models.ModelStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Ignore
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
        var patch: PythonReferencePatch? = null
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
            val selectedHints = toVisualHints(source, targets)
            val referenceHints = toVisualHints(source, ocrRegions.flatMap { it.characters })
            recognizer.release()
            recognizer = null

            val replacements = listOf("3", "5", "7", "9")
            // This enters the production GPT module directly. No Kotlin scanner,
            // old Python renderer, or OCR-derived rectangle is allowed to define
            // target/donor geometry.
            val replacement = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            patch = replacement
            assertEquals(4, replacement.verificationBounds.size)
            assertEquals(4, replacement.sourceArchives.size)
            assertTrue(
                "GPT reference pipeline did not record a single 25/11 8-neighbour scan",
                replacement.reports.any {
                    it.contains("adaptive_gaussian_inverse") &&
                        it.contains("\"scan_count\": 1") &&
                        it.contains("\"repair_pass_count\": 1")
                },
            )

            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = replacement,
                replacements = replacements,
            )
            assertEquals(4, strictChecks.size)
            assertTrue(
                "Every requested output character must be explicitly OCR-verified",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )
            Log.i(
                "PhotoEditorE2E",
                "TEA_SERVICE_FEE_2400_TO_3579_GPT_STRICT_PASS " +
                    strictChecks.joinToString(" | "),
            )
        } finally {
            runCatching { recognizer?.release() }
            patch?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            source.recycle()
        }
    }

    @Test
    fun realReceipt1200To3456UsesExactCrossRowNativeDonorsAndStrictAlphaMatch(): Unit = runBlocking {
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
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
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
            val ocrRegions = buildOcrTextRegions(recognizer.recognize(source).results)
            val allCharacters = ocrRegions
                .flatMap { it.characters }
                .filter { character ->
                    character.quadrilateral.size == 4 && !character.isVertical &&
                        character.text.length == 1 &&
                        character.bounds.left >= 0 && character.bounds.top >= 0 &&
                        character.bounds.right <= source.width &&
                        character.bounds.bottom <= source.height
                }
            val targetSpecs = listOf(
                "1" to androidx.compose.ui.geometry.Offset(747.8812f, 839.1312f),
                "2" to androidx.compose.ui.geometry.Offset(763.1062f, 839.3562f),
                "0" to androidx.compose.ui.geometry.Offset(777.0625f, 839.5625f),
                "0" to androidx.compose.ui.geometry.Offset(791.0188f, 839.7688f),
            )
            val targetSequence = targetSpecs.map { (expected, anchor) ->
                val match = allCharacters.asSequence()
                    .filter { it.text == expected && it.quadrilateral.size == 4 }
                    .map { candidate ->
                        val centerX = candidate.quadrilateral.map { it.x }.average().toFloat()
                        val centerY = candidate.quadrilateral.map { it.y }.average().toFloat()
                        candidate to kotlin.math.hypot(centerX - anchor.x, centerY - anchor.y)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "STRICT_TARGET_SELECTION_FAILED: expected=$expected; anchor=$anchor; " +
                        "nearestDistance=${match?.second}; candidates=" +
                        allCharacters.filter { it.text == expected }.joinToString {
                            "${it.text}#${it.id}@${it.bounds}"
                        }
                }
                match.first
            }
            assertEquals(
                "767 reproduction must select the exact four source glyphs in the original receipt row",
                "1200",
                targetSequence.joinToString("") { it.text },
            )
            assertEquals("1200 stress case must use four unique source glyphs", 4, targetSequence.map { it.id }.toSet().size)
            val selectedIds = targetSequence.mapTo(mutableSetOf()) { it.id }
            val selectedHints = toVisualHints(source, targetSequence)
            val referenceHints = toVisualHints(
                source,
                allCharacters.filter { it.id !in selectedIds },
            )
            recognizer.release()
            recognizer = null

            val replacements = listOf("3", "4", "5", "6")
            forward = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            assertEquals(4, forward.sourceArchives.size)
            assertEquals(4, forward.verificationBounds.size)
            val gptAudit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("1200→3456 must use one exact GPT component scan: $gptAudit",
                gptAudit.contains("\"scan_count\": 1"))
            assertTrue("1200→3456 must use one union Telea repair: $gptAudit",
                gptAudit.contains("\"repair_pass_count\": 1"))
            val exactCrossRowDonors = Regex("\"cross_row_exact_geometry_native\": true")
                .findAll(gptAudit).count()
            val crossRowAlphaMatches = Regex("\"cross_row_alpha_profile_match\": \\{")
                .findAll(gptAudit).count()
            assertEquals(
                "The 5 and 6 must use exact-size native donors from the original receipt",
                2,
                exactCrossRowDonors,
            )
            assertEquals(
                "Both cross-row donors must match original target alpha coverage",
                2,
                crossRowAlphaMatches,
            )
            assertTrue("1200→3456 pixel audit must pass without collateral changes: $gptAudit",
                gptAudit.contains("\"outside_allowed_mask_pixels\": 0") &&
                    gptAudit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                    gptAudit.contains("\"donor_source_modified_pixels\": 0") &&
                    gptAudit.contains("\"pass\": true"))

            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = forward,
                replacements = replacements,
            )
            assertEquals(4, strictChecks.size)
            assertTrue(
                "1200→3456 must OCR exactly as 3456; otherwise fail with per-character reasons: " +
                    strictChecks.joinToString(" | "),
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )

            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.reversed(),
                referenceCharacters = referenceHints,
                replacements = replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate 1200→3456 comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            forwardOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "1200→3456 output must be pixel-identical when target request order is reversed",
                first.contentEquals(second),
            )
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_1200_TO_3456_GPT_STRICT_PASS " +
                    strictChecks.joinToString(" | ") + "; " + gptAudit,
            )
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forward?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            reverse?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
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
    fun bundledGptReferencePipelineRunsOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("Chaquopy Python runtime failed to start", Python.isStarted())
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))

        val source = Bitmap.createBitmap(96, 48, Bitmap.Config.ARGB_8888)
        var patch: PythonReferencePatch? = null
        var output: Bitmap? = null
        try {
            source.eraseColor(android.graphics.Color.WHITE)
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
            fun hint(id: Int, text: String, left: Float, top: Float, right: Float, bottom: Float) =
                VisualCharacterHint(
                    id = id,
                    text = text,
                    normalizedCenterX = ((left + right) * 0.5f) / source.width,
                    normalizedCenterY = ((top + bottom) * 0.5f) / source.height,
                    confidence = 1f,
                    context = "synthetic-row",
                    regionId = 1,
                )
            val target = hint(1, "5", 20f, 15f, 27f, 31f)
            val donor = hint(2, "6", 42f, 15f, 49f, 31f)
            patch = PythonReferenceReplacement.replaceWithGptReference(
                context = context,
                source = source,
                selectedCharacters = listOf(target),
                referenceCharacters = listOf(donor),
                replacements = listOf("6"),
            )
            assertEquals(1, patch.sourceArchives.size)
            assertNotNull("GPT bridge must record the native donor bounds", patch.sourceArchives.single().donorBounds)
            val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("GPT bridge must perform one full-image segmentation", audit.contains("\"scan_count\": 1"))
            assertTrue("GPT bridge must perform one union background repair", audit.contains("\"repair_pass_count\": 1"))
            assertTrue("GPT source donor must remain unchanged", audit.contains("\"donor_source_modified_pixels\": 0"))
            assertTrue("GPT pixel audit must pass", audit.contains("\"pass\": true"))

            output = source.copy(Bitmap.Config.ARGB_8888, true)
                ?: error("Could not allocate GPT bridge output")
            val overlay = patch.bitmap.asAndroidBitmap()
            try {
                android.graphics.Canvas(output).drawBitmap(
                    overlay,
                    patch.offset.x.toFloat(),
                    patch.offset.y.toFloat(),
                    android.graphics.Paint().apply {
                        isFilterBitmap = false
                        isAntiAlias = false
                        isDither = false
                    },
                )
            } finally {
                overlay.recycle()
            }
            for (y in 15 until 31) {
                for (x in 42 until 49) {
                    assertEquals("Original donor pixel must be untouched", source.getPixel(x, y), output.getPixel(x, y))
                }
            }
            assertTrue("GPT bridge must alter target pixels", (15 until 31).any { y ->
                (20 until 27).any { x -> output.getPixel(x, y) != source.getPixel(x, y) }
            })
        } finally {
            patch?.let { value ->
                runCatching { value.bitmap.asAndroidBitmap().recycle() }
                value.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            output?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun gptReferenceAlgorithmReplacesSevenSyntheticDigitPairsUsingPixelAnchors(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, labels) = createSyntheticDigitReceipt()
        try {
            val allHints = toVisualHints(source, labels)
            val cases = listOf(
                Triple(3001, 3002, "7"),
                Triple(3003, 3004, "9"),
                Triple(3005, 3006, "0"),
                Triple(3007, 3008, "8"),
                Triple(3002, 3008, "8"),
                Triple(3009, 3004, "9"),
                Triple(3005, 3008, "6"),
            )
            cases.forEach { (targetId, donorId, replacement) ->
                val targetLabel = labels.single { it.id == targetId }
                val donorLabel = labels.single { it.id == donorId }
                val targetHint = allHints.single { it.id == targetId }
                val references = allHints.filter { it.id != targetId }
                val patch = PythonReferenceReplacement.replaceWithGptReference(
                    context = context,
                    source = source,
                    selectedCharacters = listOf(targetHint),
                    referenceCharacters = references,
                    replacements = listOf(replacement),
                )
                try {
                    assertEquals("GPT source archive missing for target=$targetId", 1, patch.sourceArchives.size)
                    assertNotNull("GPT did not record donor bounds for target=$targetId", patch.sourceArchives.single().donorBounds)
                    val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                        ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING: target=$targetId")
                    assertTrue("GPT one-scan audit missing for target=$targetId", audit.contains("\"scan_count\": 1"))
                    assertTrue("GPT one-repair audit missing for target=$targetId", audit.contains("\"repair_pass_count\": 1"))
                    assertTrue("GPT pixel audit failed for target=$targetId: $audit",
                        audit.contains("\"outside_allowed_mask_pixels\": 0") &&
                            audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                            audit.contains("\"donor_source_modified_pixels\": 0") &&
                            audit.contains("\"pass\": true"))
                    val output = source.copy(Bitmap.Config.ARGB_8888, true)
                        ?: error("Could not allocate GPT synthetic output for target=$targetId")
                    val overlay = patch.bitmap.asAndroidBitmap()
                    try {
                        android.graphics.Canvas(output).drawBitmap(
                            overlay,
                            patch.offset.x.toFloat(),
                            patch.offset.y.toFloat(),
                            android.graphics.Paint().apply {
                                isFilterBitmap = false
                                isAntiAlias = false
                                isDither = false
                            },
                        )
                    } finally {
                        overlay.recycle()
                    }
                    try {
                        val changed = (targetLabel.bounds.top until targetLabel.bounds.bottom).any { y ->
                            (targetLabel.bounds.left until targetLabel.bounds.right).any { x ->
                                output.getPixel(x, y) != source.getPixel(x, y)
                            }
                        }
                        assertTrue("GPT did not render target=$targetId replacement=$replacement", changed)
                        for (y in donorLabel.bounds.top until donorLabel.bounds.bottom) {
                            for (x in donorLabel.bounds.left until donorLabel.bounds.right) {
                                assertEquals(
                                    "GPT changed original donor pixels for target=$targetId replacement=$replacement",
                                    source.getPixel(x, y),
                                    output.getPixel(x, y),
                                )
                            }
                        }
                    } finally {
                        output.recycle()
                    }
                } finally {
                    patch.bitmap.asAndroidBitmap().recycle()
                    patch.sourceArchives.forEach { archive ->
                        runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                    }
                }
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun syntheticReceiptReplacesSevenDifferentDigitPairsOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, labels) = createSyntheticDigitReceipt()
        val primarySpecs = listOf(
            Triple(3001, "3", "7"),
            Triple(3003, "4", "9"),
            Triple(3005, "5", "0"),
            Triple(3007, "6", "8"),
            Triple(3009, "2", "9"),
        )
        val secondarySpecs = listOf(
            Triple(3002, "7", "8"),
            Triple(3005, "5", "6"),
        )
        var primary: PythonReferencePatch? = null
        var primaryReverse: PythonReferencePatch? = null
        var secondary: PythonReferencePatch? = null
        var secondaryReverse: PythonReferencePatch? = null
        val outputs = mutableListOf<Bitmap>()
        try {
            val allHints = toVisualHints(source, labels)
            fun assertGptAudit(patch: PythonReferencePatch, targets: Int) {
                assertEquals("GPT must archive every selected source component", targets, patch.sourceArchives.size)
                assertEquals("GPT must return one verification region per target", targets, patch.verificationBounds.size)
                val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                    ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
                assertTrue("GPT segmentation must execute exactly once", audit.contains("\"scan_count\": 1"))
                assertTrue("GPT background repair must execute exactly once", audit.contains("\"repair_pass_count\": 1"))
                assertTrue("GPT pixel audit must pass without collateral edits",
                    audit.contains("\"outside_allowed_mask_pixels\": 0") &&
                        audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                        audit.contains("\"donor_source_modified_pixels\": 0") &&
                        audit.contains("\"pass\": true"))
            }
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate synthetic GPT output")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                outputs += output
                return output
            }
            fun assertSamePixels(first: Bitmap, second: Bitmap, name: String) {
                val a = IntArray(source.width * source.height)
                val b = IntArray(source.width * source.height)
                first.getPixels(a, 0, source.width, 0, 0, source.width, source.height)
                second.getPixels(b, 0, source.width, 0, 0, source.width, source.height)
                assertTrue("$name must be independent of selection order", a.contentEquals(b))
            }

            val primaryTargets = primarySpecs.map { spec -> labels.single { it.id == spec.first } }
            val primaryHints = toVisualHints(source, primaryTargets)
            val primaryReplacements = primarySpecs.map { it.third }
            val primaryReferenceHints = allHints.filter { hint -> hint.id !in primaryTargets.map { it.id }.toSet() }
            primary = PythonReferenceReplacement.replaceWithGptReference(
                context, source, primaryHints, primaryReferenceHints, primaryReplacements,
            )
            assertGptAudit(primary, primarySpecs.size)
            primaryReverse = PythonReferenceReplacement.replaceWithGptReference(
                context, source, primaryHints.reversed(), primaryReferenceHints, primaryReplacements.reversed(),
            )
            assertGptAudit(primaryReverse, primarySpecs.size)
            assertSamePixels(compose(primary), compose(primaryReverse), "Primary five-target GPT batch")

            val secondaryTargets = secondarySpecs.map { spec -> labels.single { it.id == spec.first } }
            val secondaryHints = toVisualHints(source, secondaryTargets)
            val secondaryReplacements = secondarySpecs.map { it.third }
            val secondaryReferenceHints = allHints.filter { hint -> hint.id !in secondaryTargets.map { it.id }.toSet() }
            secondary = PythonReferenceReplacement.replaceWithGptReference(
                context, source, secondaryHints, secondaryReferenceHints, secondaryReplacements,
            )
            assertGptAudit(secondary, secondarySpecs.size)
            secondaryReverse = PythonReferenceReplacement.replaceWithGptReference(
                context, source, secondaryHints.reversed(), secondaryReferenceHints, secondaryReplacements.reversed(),
            )
            assertGptAudit(secondaryReverse, secondarySpecs.size)
            assertSamePixels(compose(secondary), compose(secondaryReverse), "Secondary two-target GPT batch")

            persistBitmapToSharedPictures(context, "synthetic-receipt-five-target-gpt-batch.png", outputs[0])
            persistBitmapToSharedPictures(context, "synthetic-receipt-two-target-gpt-batch.png", outputs[2])
            Log.i("PhotoEditorE2E", "SYNTHETIC_SEVEN_PAIR_GPT_PASS primary=5 secondary=2")
        } finally {
            listOf(primary, primaryReverse, secondary, secondaryReverse).filterNotNull().forEach { patch ->
                runCatching { patch.bitmap.asAndroidBitmap().recycle() }
                patch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            outputs.forEach { if (!it.isRecycled) it.recycle() }
            source.recycle()
        }
    }

    @Test
    fun realUserReceiptReplacesMultipleDigitPairsThroughProductionAndroidPipeline(): Unit = runBlocking {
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
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
        var forwardOutput: Bitmap? = null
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

            data class DigitCase(
                val from: String,
                val to: String,
                val targetX: Float,
                val targetY: Float,
            )
            val cases = listOf(
                DigitCase("3", "8", 560f, 1294f),
                DigitCase("4", "9", 606.5f, 202.5f),
                DigitCase("5", "0", 758f, 1293.5f),
                DigitCase("6", "8", 609.5f, 265.5f),
                DigitCase("7", "8", 623.5f, 297.5f),
                DigitCase("2", "9", 606.5f, 172f),
                DigitCase("5", "6", 721f, 1538f),
                DigitCase("3", "9", 746f, 1331.5f),
                DigitCase("0", "8", 668f, 1062.5f),
                DigitCase("3", "7", 766f, 1494f),
                DigitCase("1", "7", 794f, 1450.5f),
            )
            fun resolveTarget(spec: DigitCase): OcrCharacterRegion {
                val match = allCharacters.asSequence()
                    .filter { it.text == spec.from && it.quadrilateral.size == 4 }
                    .map { candidate ->
                        val x = candidate.quadrilateral.map { it.x }.average().toFloat()
                        val y = candidate.quadrilateral.map { it.y }.average().toFloat()
                        candidate to kotlin.math.hypot(x - spec.targetX, y - spec.targetY)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "STRICT_TARGET_SELECTION_FAILED: ${spec.from} anchor=(${spec.targetX},${spec.targetY}); " +
                        "nearestDistance=${match?.second}; matches=" +
                        allCharacters.filter { it.text == spec.from }.joinToString {
                            "${it.text}#${it.id}@${it.bounds}"
                        }
                }
                return match.first
            }
            val targets = cases.map(::resolveTarget)
            val replacements = cases.map { it.to }
            assertEquals("All eleven requested source glyphs must be distinct", 11, targets.map { it.id }.toSet().size)
            val selectedHints = toVisualHints(source, targets)
            // Excluding semantic 7 labels forces both 3->7 and 1->7 through
            // document/font SDF; only then may the explicit vector path be used.
            val referenceHints = toVisualHints(source, allCharacters.filter { it.text != "7" })

            forward = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            assertEquals("GPT must archive all 11 original pixel components", 11, forward.sourceArchives.size)
            assertEquals("GPT must expose 11 rendered-character regions", 11, forward.verificationBounds.size)
            val gptAudit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("GPT batch must use one full-image 25/11 component scan", gptAudit.contains("\"scan_count\": 1"))
            assertTrue("GPT batch must use one union background repair", gptAudit.contains("\"repair_pass_count\": 1"))
            assertTrue(
                "Both missing-seven targets must use the fitted alphanumeric SDF fallback: $gptAudit",
                gptAudit.split("fitted_alphanumeric_font_library_sdf").size - 1 >= 2,
            )
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = forward,
                replacements = replacements,
            )
            assertEquals(11, strictChecks.size)
            assertTrue(
                "Every one of the 11 rendered characters must exactly match PaddleOCR",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )

            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.reversed(),
                referenceCharacters = referenceHints,
                replacements = replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate GPT batch comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            forwardOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "The complete GPT 11-target image must be pixel-identical when selection order is reversed",
                first.contentEquals(second),
            )
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_11_TARGET_GPT_STRICT_PASS targets=11; " +
                    strictChecks.joinToString(" | "),
            )
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forward?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            reverse?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun realReceiptMissingLetterUsesFittedAsciiFontLibraryAndStrictOcr(): Unit = runBlocking {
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
        var patch: PythonReferencePatch? = null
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
            val ocrRegions = buildOcrTextRegions(recognizer.recognize(source).results)
            val allCharacters = ocrRegions
                .flatMap { it.characters }
                .filter { character ->
                    character.quadrilateral.size == 4 && !character.isVertical &&
                        character.text.length == 1 && character.text[0].code in 32..126 &&
                        character.bounds.left >= 0 && character.bounds.top >= 0 &&
                        character.bounds.right <= source.width &&
                        character.bounds.bottom <= source.height
                }
            val targetAndReplacement = groupOcrTextRegions(ocrRegions).asSequence()
                .mapNotNull { line ->
                    val rowCharacters = line.regions
                        .flatMap { it.characters }
                        .filter { character ->
                            character.quadrilateral.size == 4 && !character.isVertical &&
                                character.text.length == 1 && character.text[0].isLetter() &&
                                character.bounds.left >= 0 && character.bounds.top >= 0 &&
                                character.bounds.right <= source.width &&
                                character.bounds.bottom <= source.height
                        }
                    val target = rowCharacters.firstOrNull { it.text == "T" } ?: return@mapNotNull null
                    val replacement = ('A'..'Z').firstOrNull { candidate ->
                        candidate != 'T' &&
                            rowCharacters.none { it.text == candidate.toString() } &&
                            allCharacters.count { it.text == candidate.toString() } < 2
                    } ?: return@mapNotNull null
                    target to replacement.toString()
                }
                .firstOrNull()
                ?: error(
                    "STRICT_LETTER_TARGET_SELECTION_FAILED: no in-bounds T target with a replacement " +
                        "letter having fewer than two document samples",
                )
            val target = targetAndReplacement.first
            val replacement = targetAndReplacement.second
            val references = allCharacters.filter { it.id != target.id }
            val selectedHints = toVisualHints(source, listOf(target))
            val referenceHints = toVisualHints(source, references)
            recognizer.release()
            recognizer = null

            patch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = listOf(replacement),
            )
            assertEquals(1, patch.sourceArchives.size)
            assertEquals(1, patch.verificationBounds.size)
            val gptAudit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue(
                "Missing source letter must use the fitted alphanumeric font-library SDF: $gptAudit",
                gptAudit.contains("fitted_alphanumeric_font_library_sdf"),
            )
            assertTrue(
                "Missing source letter must not borrow a glyph from another visual row: $gptAudit",
                !gptAudit.contains("\"same_visual_row\": false"),
            )
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = patch,
                replacements = listOf(replacement),
            )
            assertEquals(1, strictChecks.size)
            assertTrue(
                "Letter output must exactly match '$replacement' or fail with a reason: " +
                    strictChecks.joinToString(" | "),
                strictChecks.single().contains("expected=$replacement") &&
                    strictChecks.single().contains("actual=$replacement") &&
                    strictChecks.single().contains("严格字符核验 PASS"),
            )
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_LETTER_FONT_LIBRARY_STRICT_PASS source=${target.text}; " +
                    "replacement=$replacement; ${strictChecks.single()}",
            )
        } finally {
            runCatching { recognizer?.release() }
            patch?.let { value ->
                runCatching { value.bitmap.asAndroidBitmap().recycle() }
                value.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            source.recycle()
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
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
        var forwardOutput: Bitmap? = null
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
            val allCharacters = buildOcrTextRegions(recognizer.recognize(source).results)
                .flatMap { it.characters }
            val requested = listOf(
                Triple("2", androidx.compose.ui.geometry.Offset(623.95f, 1062.32f), "3"),
                Triple("3", androidx.compose.ui.geometry.Offset(639.22f, 1062.17f), "7"),
                Triple("0", androidx.compose.ui.geometry.Offset(653.77f, 1062.04f), "8"),
                Triple("0", androidx.compose.ui.geometry.Offset(668.31f, 1061.90f), "4"),
                Triple("0", androidx.compose.ui.geometry.Offset(682.86f, 1061.76f), "5"),
                Triple("0", androidx.compose.ui.geometry.Offset(700.32f, 1061.60f), "9"),
            )
            val targets = requested.map { spec ->
                val match = allCharacters.asSequence()
                    .filter { it.text == spec.first && !it.isVertical && it.quadrilateral.size == 4 }
                    .map { region ->
                        val x = region.quadrilateral.map { it.x }.average().toFloat()
                        val y = region.quadrilateral.map { it.y }.average().toFloat()
                        region to kotlin.math.hypot(x - spec.second.x, y - spec.second.y)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "STRICT_TARGET_SELECTION_FAILED: text=${spec.first}; anchor=${spec.second}; " +
                        "distance=${match?.second}"
                }
                match.first
            }
            val replacements = requested.map { it.third }
            assertEquals(6, targets.map { it.id }.toSet().size)
            assertEquals("378459", replacements.joinToString(""))
            val selectedHints = toVisualHints(source, targets)
            val referenceHints = toVisualHints(
                source,
                allCharacters.filter { it.id !in targets.map { t -> t.id }.toSet() },
            )
            recognizer.release()
            recognizer = null

            forward = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            assertEquals(6, forward.sourceArchives.size)
            val gptAudit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue(
                "GPT six-target batch must use one component scan and one union repair: $gptAudit",
                gptAudit.contains("\"scan_count\": 1") &&
                    gptAudit.contains("\"repair_pass_count\": 1"),
            )
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = forward,
                replacements = replacements,
            )
            assertEquals(6, strictChecks.size)
            assertTrue(
                "All six generated digits must exactly match OCR",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )

            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.reversed(),
                referenceCharacters = referenceHints,
                replacements = replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate six-target comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            forwardOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue("The GPT 230000->378459 output must be order-independent", first.contentEquals(second))
            Log.i("PhotoEditorE2E", "REAL_RECEIPT_230000_TO_378459_GPT_STRICT_PASS " +
                strictChecks.joinToString(" | "))
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forward?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            reverse?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun realReceiptBatchUsesFittedSdfForBothMissingSevenTargets(): Unit = runBlocking {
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
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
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
            val allCharacters = buildOcrTextRegions(recognizer.recognize(source).results)
                .flatMap { it.characters }
            val anchors = listOf(
                "3" to androidx.compose.ui.geometry.Offset(766f, 1494f),
                "1" to androidx.compose.ui.geometry.Offset(794f, 1450.5f),
            )
            val targets = anchors.map { (text, anchor) ->
                val match = allCharacters.asSequence()
                    .filter { it.text == text && !it.isVertical && it.quadrilateral.size == 4 }
                    .map { character ->
                        val x = character.quadrilateral.map { it.x }.average().toFloat()
                        val y = character.quadrilateral.map { it.y }.average().toFloat()
                        character to kotlin.math.hypot(x - anchor.x, y - anchor.y)
                    }
                    .minByOrNull { it.second }
                check(match != null && match.second <= 18f) {
                    "STRICT_TARGET_SELECTION_FAILED: missing-seven source=$text; anchor=$anchor; " +
                        "distance=${match?.second}"
                }
                match.first
            }
            assertEquals("Both missing-seven targets must be distinct", 2, targets.map { it.id }.toSet().size)
            recognizer.release()
            recognizer = null

            val selectedHints = toVisualHints(source, targets)
            // No source 7 OCR hints are passed to the reference algorithm.
            // The fitted alphanumeric atlas must supply the missing output glyphs.
            val referencesWithoutSevens = toVisualHints(
                source,
                allCharacters.filter { it.text != "7" && it.id !in targets.map { t -> t.id }.toSet() },
            )
            val replacements = listOf("7", "7")

            forward = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referencesWithoutSevens,
                replacements = replacements,
            )
            assertEquals(2, forward.sourceArchives.size)
            val gptAudit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue(
                "Both missing-seven targets must use fitted alphanumeric SDF: $gptAudit",
                gptAudit.split("fitted_alphanumeric_font_library_sdf").size - 1 == 2,
            )
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = forward,
                replacements = replacements,
            )
            assertEquals(2, strictChecks.size)
            assertTrue(strictChecks.all { it.contains("严格字符核验 PASS") })

            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.reversed(),
                referenceCharacters = referencesWithoutSevens,
                replacements = replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate missing-seven comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            forwardOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue("GPT missing-seven output must not depend on target order", first.contentEquals(second))
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_TWO_MISSING_SEVENS_GPT_STRICT_PASS " +
                    strictChecks.joinToString(" | "),
            )
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forward?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            reverse?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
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
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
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
            val allCharacters = buildOcrTextRegions(recognizer.recognize(source).results)
                .flatMap { it.characters }
            val targets = allCharacters.asSequence()
                .filter { it.text == "0" && !it.isVertical && it.quadrilateral.size == 4 }
                .sortedWith(
                    compareBy<OcrCharacterRegion> { it.quadrilateral.map { p -> p.y }.average() }
                        .thenBy { it.quadrilateral.map { p -> p.x }.average() },
                )
                .distinctBy { it.id }
                .take(10)
                .toList()
            assertEquals("The source receipt must provide ten distinct zero glyphs", 10, targets.size)
            val replacements = "1234567890".map(Char::toString)
            val selectedHints = toVisualHints(source, targets)
            val referenceHints = toVisualHints(
                source,
                allCharacters.filter { it.id !in targets.map { t -> t.id }.toSet() },
            )
            recognizer.release()
            recognizer = null

            forward = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            assertEquals("GPT must archive ten source pixel components", 10, forward.sourceArchives.size)
            assertEquals("GPT must report ten render verification regions", 10, forward.verificationBounds.size)
            val audit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("Ten-target GPT must use one full-image scan", audit.contains("\"scan_count\": 1"))
            assertTrue("Ten-target GPT must use one union repair", audit.contains("\"repair_pass_count\": 1"))
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = forward,
                replacements = replacements,
            )
            assertEquals(10, strictChecks.size)
            assertTrue(
                "All ten generated digits must be recognized exactly",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )

            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.reversed(),
                referenceCharacters = referenceHints,
                replacements = replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate ten-target comparison image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            forwardOutput = compose(forward)
            reverseOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            forwardOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            reverseOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue(
                "Ten-target GPT output must be pixel-identical when selected order is reversed",
                first.contentEquals(second),
            )
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_TEN_TARGET_GPT_STRICT_PASS " + strictChecks.joinToString(" | "),
            )
        } finally {
            runCatching { recognizer?.release() }
            forward?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            reverse?.let { runCatching { it.bitmap.asAndroidBitmap().recycle() } }
            forward?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            reverse?.sourceArchives?.forEach { archive ->
                runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
            }
            forwardOutput?.takeIf { !it.isRecycled }?.recycle()
            reverseOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun realReceiptReplacesThirtyFiveOnesWithNinesAsOneStrictBatch(): Unit = runBlocking {
        fun assertGlobalPixelAudit(label: String, serializedAudit: String, expectedTargets: Int) {
            val prefix = "GPT 全局审计："
            check(serializedAudit.startsWith(prefix)) {
                "$label GPT audit prefix missing: $serializedAudit"
            }
            val root = JSONObject(serializedAudit.removePrefix(prefix))
            val audit = root.getJSONObject("final_pixel_audit")
            assertTrue("$label top-level audit must pass: $serializedAudit", root.getBoolean("pass"))
            assertTrue("$label pixel audit must pass: $serializedAudit", audit.getBoolean("pass"))
            assertEquals("$label must have no outside-mask changes", 0, audit.getInt("outside_allowed_pixels"))
            assertEquals("$label must not modify native donor pixels", 0, audit.getInt("donor_source_changed_pixels"))
            assertTrue("$label every target must change pixels", audit.getBoolean("all_targets_have_pixels"))
            assertEquals("$label must have no row-group merge conflicts", 0, audit.getInt("row_group_merge_conflicts"))
            val collisions = audit.getJSONArray("protected_glyph_collision")
            assertEquals("$label every target must have a protected-glyph collision audit", expectedTargets, collisions.length())
            for (index in 0 until collisions.length()) {
                assertEquals(
                    "$label protected glyph overlap at target $index",
                    0,
                    collisions.getJSONObject(index).getInt("overlap_pixels"),
                )
            }
        }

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
        var patch: PythonReferencePatch? = null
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
            val allRecognizedCharacters = buildOcrTextRegions(recognizer.recognize(source).results)
                .flatMap { it.characters }
                .filter { it.quadrilateral.size == 4 && !it.isVertical }
                .distinctBy { it.id }
            val allCharacters = allRecognizedCharacters.filter { it.text == "1" }
            val reportedFailureAnchor = androidx.compose.ui.geometry.Offset(546.0f, 725.5f)
            val failingTarget = allCharacters.minByOrNull { candidate ->
                val cx = candidate.quadrilateral.map { it.x }.average().toFloat()
                val cy = candidate.quadrilateral.map { it.y }.average().toFloat()
                kotlin.math.hypot(cx - reportedFailureAnchor.x, cy - reportedFailureAnchor.y)
            }
            check(failingTarget != null) {
                "REPORTED_ONE_ANCHOR_NOT_FOUND: found=${allCharacters.size}; expected near=$reportedFailureAnchor"
            }
            val failureDistance = kotlin.math.hypot(
                failingTarget.quadrilateral.map { it.x }.average().toFloat() - reportedFailureAnchor.x,
                failingTarget.quadrilateral.map { it.y }.average().toFloat() - reportedFailureAnchor.y,
            )
            check(failureDistance <= 3.0f) {
                "REPORTED_ONE_ANCHOR_MISMATCH: nearest=$failureDistance; target=$failingTarget"
            }
            check(allCharacters.size >= 35) {
                "REAL_RECEIPT_DOES_NOT_CONTAIN_35_OCR_ONES: found=${allCharacters.size}"
            }
            val targets = (listOf(failingTarget) + allCharacters
                .filter { it.id != failingTarget.id }
                .sortedBy { it.bounds.top * source.width + it.bounds.left }
                .take(34))
            assertEquals(35, targets.size)
            assertEquals("All 35 selected ones must map to unique OCR anchors", 35, targets.map { it.id }.toSet().size)
            val selectedIds = targets.mapTo(mutableSetOf()) { it.id }
            val selectedHints = toVisualHints(source, targets)
            val referenceHints = toVisualHints(
                source,
                allRecognizedCharacters.filter { it.id !in selectedIds },
            )
            recognizer.release()
            recognizer = null

            val sixTargets = targets.take(6)
            assertEquals(6, sixTargets.map { it.id }.toSet().size)
            val sixPatch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints.take(6),
                referenceCharacters = referenceHints + toVisualHints(
                    source,
                    targets.drop(6),
                ),
                replacements = List(6) { "9" },
            )
            try {
                assertEquals("All six selected ones must be archived", 6, sixPatch.sourceArchives.size)
                assertEquals("All six selected ones must be rendered", 6, sixPatch.verificationBounds.size)
                val sixAudit = sixPatch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                    ?: error("GPT_REFERENCE_6_TARGET_GLOBAL_AUDIT_MISSING")
                assertTrue("Six-target batch must use one full-image scan: $sixAudit", sixAudit.contains("\"scan_count\": 1"))
                assertGlobalPixelAudit("Six-target batch", sixAudit, 6)
                val sixStrictChecks = verifyRenderedReplacementCharacters(
                    context = appContext,
                    source = source,
                    patch = sixPatch,
                    replacements = List(6) { "9" },
                )
                assertEquals(6, sixStrictChecks.size)
                assertTrue(
                    "All six generated nines must pass exact PaddleOCR readback",
                    sixStrictChecks.all { it.contains("严格字符核验 PASS") },
                )
                val sixPreview = File(appContext.cacheDir, "receipt-6-ones-to-9.png")
                sixPreview.outputStream().buffered().use { output ->
                    check(sixPatch.bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                Log.i(
                    "PhotoEditorE2E",
                    "REAL_RECEIPT_6_ONES_TO_6_NINES_STRICT_PASS count=6; " +
                        sixStrictChecks.joinToString(" | ") + "; image=${sixPreview.absolutePath}",
                )
            } finally {
                runCatching { sixPatch.bitmap.asAndroidBitmap().recycle() }
                sixPatch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }

            val replacements = List(35) { "9" }
            patch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = replacements,
            )
            assertEquals("Every selected one needs a source-pixel archive", 35, patch.sourceArchives.size)
            assertEquals("Every selected one needs a rendered output region", 35, patch.verificationBounds.size)
            val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("35-target replacement must use one full-image component scan", audit.contains("\"scan_count\": 1"))
            assertGlobalPixelAudit("35-target batch", audit, 35)
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = patch,
                replacements = replacements,
            )
            assertEquals(35, strictChecks.size)
            assertTrue(
                "All 35 generated nines must pass exact PaddleOCR readback",
                strictChecks.all { it.contains("严格字符核验 PASS") },
            )
            val thirtyFivePreview = File(appContext.cacheDir, "receipt-35-ones-to-9.png")
            thirtyFivePreview.outputStream().buffered().use { output ->
                check(patch!!.bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            Log.i(
                "PhotoEditorE2E",
                "REAL_RECEIPT_35_ONES_TO_35_NINES_STRICT_PASS count=35; " +
                    strictChecks.joinToString(" | ") + "; image=${thirtyFivePreview.absolutePath}",
            )

            // Reproduce the user's exact 1 -> 8 stress case on the same immutable
            // receipt. This must use distinct document 8 samples when available;
            // unsupported targets may use the font synthesis fallback, but every
            // output still has to pass the same pixel audit and exact PaddleOCR
            // positional readback. A successful render call alone is not a pass.
            val thirtyFiveEightsPatch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = List(35) { "8" },
            )
            try {
                assertEquals("Every 1->8 target needs a source-pixel archive", 35, thirtyFiveEightsPatch.sourceArchives.size)
                assertEquals("Every 1->8 target needs a rendered output region", 35, thirtyFiveEightsPatch.verificationBounds.size)
                val eightsAudit = thirtyFiveEightsPatch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                    ?: error("GPT_REFERENCE_35_ONES_TO_EIGHTS_GLOBAL_AUDIT_MISSING")
                assertTrue("1->8 batch must use one full-image component scan", eightsAudit.contains("\"scan_count\": 1"))
                assertGlobalPixelAudit("35-target 1->8 batch", eightsAudit, 35)
                val eightsRoot = JSONObject(eightsAudit.removePrefix("GPT 全局审计："))
                val eightsRows = eightsRoot.getJSONArray("row_reports")
                assertTrue("All 35 1->8 targets must remain in one visual row", eightsRows.length() == 1)
                val eightsStrategy = eightsRows.getJSONObject(0).getJSONObject("batch_render_strategy")
                assertEquals(
                    "Enough real 8 samples must select native pixel copying for the whole batch",
                    "NATIVE_PIXEL_COPY",
                    eightsStrategy.getString("strategy"),
                )
                assertTrue("All 35 targets must have unique native 8 donors",
                    eightsStrategy.getBoolean("native_sample_allocation_complete"))
                assertEquals(35, eightsStrategy.getInt("required_target_count"))
                val eightsStrictChecks = verifyRenderedReplacementCharacters(
                    context = appContext,
                    source = source,
                    patch = thirtyFiveEightsPatch,
                    replacements = List(35) { "8" },
                )
                assertEquals("All 35 replacement positions need OCR readback", 35, eightsStrictChecks.size)
                assertTrue(
                    "All 35 generated eights must pass exact PaddleOCR readback",
                    eightsStrictChecks.all { it.contains("严格字符核验 PASS") },
                )
                val thirtyFiveEightsPreview = File(appContext.cacheDir, "receipt-35-ones-to-8.png")
                thirtyFiveEightsPreview.outputStream().buffered().use { output ->
                    check(thirtyFiveEightsPatch.bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                Log.i(
                    "PhotoEditorE2E",
                    "REAL_RECEIPT_35_ONES_TO_35_EIGHTS_STRICT_PASS count=35; " +
                        eightsStrictChecks.joinToString(" | ") + "; image=${thirtyFiveEightsPreview.absolutePath}",
                )
            } finally {
                runCatching { thirtyFiveEightsPatch.bitmap.asAndroidBitmap().recycle() }
                thirtyFiveEightsPatch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            // Missing-glyph synthesis regression: this real receipt row has
            // multiple 1/0/2/3 peers but contains no recognized 8. The target
            // 8 must therefore be drawn from the fitted font library; another
            // digit's document contour is not permitted as a substitute.
            val synthesisRowDigits = allRecognizedCharacters.filter { character ->
                character.text.length == 1 &&
                    character.text[0].isDigit() &&
                    character.quadrilateral.map { it.y }.average() in 818.0..858.0
            }
            assertTrue("REAL_RECEIPT_MISSING_GLYPH_TEST_ROW_NOT_FOUND", synthesisRowDigits.size >= 6)
            assertTrue("REAL_RECEIPT_MISSING_GLYPH_TEST_ROW_NEEDS_THREE_PEER_DIGITS",
                synthesisRowDigits.map { it.text }.distinct().size >= 3)
            assertFalse("MISSING_GLYPH_TEST_ROW_MUST_NOT_CONTAIN_8",
                synthesisRowDigits.any { it.text == "8" })
            val synthesisTargets = synthesisRowDigits.filter { it.text == "1" }
            assertTrue("REAL_RECEIPT_MISSING_GLYPH_TEST_ROW_NEEDS_MULTIPLE_ONES", synthesisTargets.size >= 2)
            val synthesisTargetIds = synthesisTargets.mapTo(mutableSetOf()) { it.id }
            val synthesisReferences = synthesisRowDigits.filter { it.id !in synthesisTargetIds }
            val synthesisReplacements = List(synthesisTargets.size) { "8" }
            val synthesisPatch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = toVisualHints(source, synthesisTargets),
                referenceCharacters = toVisualHints(source, synthesisReferences),
                replacements = synthesisReplacements,
            )
            try {
                assertEquals("Missing-glyph synthesis must archive every source target", synthesisTargets.size, synthesisPatch.sourceArchives.size)
                assertEquals("Missing-glyph synthesis must render every target", synthesisTargets.size, synthesisPatch.verificationBounds.size)
                val synthesisAudit = synthesisPatch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                    ?: error("GPT_REFERENCE_MISSING_GLYPH_SYNTHESIS_GLOBAL_AUDIT_MISSING")
                assertGlobalPixelAudit("Missing 8 font synthesis", synthesisAudit, synthesisTargets.size)
                val synthesisRoot = JSONObject(synthesisAudit.removePrefix("GPT 全局审计："))
                val synthesisRows = synthesisRoot.getJSONArray("row_reports")
                assertEquals("Missing-8 test uses one visual row", 1, synthesisRows.length())
                val synthesisStrategy = synthesisRows.getJSONObject(0).getJSONObject("batch_render_strategy")
                assertEquals(
                    "Insufficient 8 samples must switch the entire batch to font synthesis",
                    "FONT_LIBRARY_SYNTHESIS",
                    synthesisStrategy.getString("strategy"),
                )
                assertFalse("No native 8 sample allocation is permitted for absent glyph",
                    synthesisStrategy.getBoolean("native_sample_allocation_complete"))
                assertEquals("INSUFFICIENT_UNIQUE_STYLE_COMPATIBLE_NATIVE_SAMPLES",
                    synthesisStrategy.getString("synthesis_reason"))
                val synthesisReports = synthesisRoot.getJSONArray("targets")
                assertEquals(synthesisTargets.size, synthesisReports.length())
                for (index in 0 until synthesisReports.length()) {
                    val synthesisTargetReport = synthesisReports.getJSONObject(index)
                    assertEquals(
                        "Absent target glyph must use fitted font drawing, not a borrowed digit contour",
                        "fitted_font_library_sdf_row_style_v5",
                        synthesisTargetReport.getString("render_mode"),
                    )
                    val fontFit = synthesisTargetReport.getJSONObject("render_report")
                        .getJSONObject("shape_source").getJSONObject("font_fit")
                    assertTrue("Font fit must use at least six same-image peer glyphs",
                        fontFit.getInt("training_glyph_samples") >= 6)
                    assertTrue("Font fit must use at least three same-image digit types",
                        fontFit.getInt("training_char_types") >= 3)
                    assertFalse("Target glyph pixels must not train or construct the requested font glyph",
                        fontFit.getBoolean("native_target_pixels_used_for_font_selection_or_generation"))
                    assertTrue("Font fit must record fitted row slant angle",
                        fontFit.has("fitted_slant_angle_degrees"))
                }
                val synthesisStrict = verifyRenderedReplacementCharacters(
                    context = appContext,
                    source = source,
                    patch = synthesisPatch,
                    replacements = synthesisReplacements,
                )
                assertEquals(synthesisTargets.size, synthesisStrict.size)
                assertTrue("Every font-synthesized 8 must pass exact positional PaddleOCR readback",
                    synthesisStrict.all { it.contains("严格字符核验 PASS") })
                val synthesisPreview = File(appContext.cacheDir, "receipt-font-synth-1-to-8.png")
                synthesisPreview.outputStream().buffered().use { output ->
                    check(synthesisPatch.bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                Log.i(
                    "PhotoEditorE2E",
                    "REAL_RECEIPT_MISSING_8_FONT_SYNTHESIS_STRICT_PASS count=${synthesisTargets.size}; row_digits=" +
                        synthesisRowDigits.joinToString("") { it.text } + "; " +
                        synthesisStrict.joinToString(" | ") + "; image=${synthesisPreview.absolutePath}",
                )
            } finally {
                runCatching { synthesisPatch.bitmap.asAndroidBitmap().recycle() }
                synthesisPatch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
        } finally {
            runCatching { recognizer?.release() }
            patch?.let { result ->
                runCatching { result.bitmap.asAndroidBitmap().recycle() }
                result.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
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
        val reports = StringBuilder()
        try {
            fixtureNames.forEach { fixtureName ->
                val source = testContext.assets.open("regression/" + fixtureName).use { input ->
                    BitmapFactory.decodeStream(input)
                        ?: error("Could not decode receipt fixture: $fixtureName")
                }
                var patch: PythonReferencePatch? = null
                var output: Bitmap? = null
                try {
                    val ocrResult = recognizer.recognize(source)
                    val detectionHeight = ocrResult.detInputShape.getOrNull(2) ?: 0
                    val detectionWidth = ocrResult.detInputShape.getOrNull(3) ?: 0
                    val detectionPixels = detectionHeight.toLong() * detectionWidth.toLong()
                    assertTrue(
                        "$fixtureName OCR detection tensor exceeded the bounded pixel budget: ${ocrResult.detInputShape}",
                        detectionPixels in 1L..3_145_728L,
                    )
                    // OCR detections outside the bitmap are not editable targets or donors.
                    // Keep the exact source bounds; never widen the pixel-anchor radius to hide them.
                    val allCharacters = buildOcrTextRegions(ocrResult.results)
                        .flatMap { it.characters }
                        .filter { character ->
                            if (character.quadrilateral.size != 4 || character.isVertical ||
                                character.text.length != 1
                            ) {
                                false
                            } else {
                                val centerX = character.quadrilateral.map { it.x }.average().toFloat()
                                val centerY = character.quadrilateral.map { it.y }.average().toFloat()
                                centerX.isFinite() && centerY.isFinite() &&
                                    centerX >= 0f && centerX < source.width &&
                                    centerY >= 0f && centerY < source.height &&
                                    character.bounds.left >= 0 && character.bounds.top >= 0 &&
                                    character.bounds.right <= source.width &&
                                    character.bounds.bottom <= source.height
                            }
                        }
                    val anchorProbePixels = IntArray(source.width * source.height)
                    source.getPixels(
                        anchorProbePixels, 0, source.width, 0, 0, source.width, source.height,
                    )
                    fun hasVisibleInkNear(anchor: androidx.compose.ui.geometry.Offset): Boolean {
                        val centerX = anchor.x.toInt()
                        val centerY = anchor.y.toInt()
                        val radius = 10
                        var inkPixels = 0
                        for (y in (centerY - radius).coerceAtLeast(0) until (centerY + radius + 1).coerceAtMost(source.height)) {
                            for (x in (centerX - radius).coerceAtLeast(0) until (centerX + radius + 1).coerceAtMost(source.width)) {
                                val pixel = anchorProbePixels[y * source.width + x]
                                val red = android.graphics.Color.red(pixel)
                                val green = android.graphics.Color.green(pixel)
                                val blue = android.graphics.Color.blue(pixel)
                                val luminance = (red * 299 + green * 587 + blue * 114) / 1000
                                if (luminance < 210) inkPixels++
                            }
                        }
                        return inkPixels >= 3
                    }
                    val digits = allCharacters.filter { character ->
                        character.text.single() in '0'..'9' &&
                            hasVisibleInkNear(
                                androidx.compose.ui.geometry.Offset(
                                    character.quadrilateral.map { it.x }.average().toFloat(),
                                    character.quadrilateral.map { it.y }.average().toFloat(),
                                ),
                            )
                    }.sortedWith(
                            compareBy<OcrCharacterRegion> { it.quadrilateral.map { p -> p.y }.average() }
                                .thenBy { it.quadrilateral.map { p -> p.x }.average() },
                        )
                    val selected = mutableListOf<OcrCharacterRegion>()
                    val selectedIdsForStress = mutableSetOf<Int>()
                    digits.forEach { candidate ->
                        if (selected.size >= 5 || !selectedIdsForStress.add(candidate.id)) {
                            return@forEach
                        }
                        // Exercise native same-row donors and document/font SDF fallback.
                        // Do not require a conveniently located donor from a different row.
                        selected += candidate
                    }
                    assertTrue(
                        "$fixtureName must provide at least three distinct target/donor digit pairs; " +
                            "characters=${digits.size}; eligible=${selected.size}; " +
                            "recognized=${allCharacters.joinToString(" ") { it.text }}",
                        selected.size >= 3,
                    )
                    val selectedIds = selected.mapTo(mutableSetOf()) { it.id }
                    val replacements = selected.map {
                        ((it.text.single().digitToInt() + 1) % 10).toString()
                    }
                    val selectedHints = toVisualHints(source, selected)
                    val referenceHints = toVisualHints(
                        source,
                        allCharacters.filter { it.id !in selectedIds },
                    )
                    patch = PythonReferenceReplacement.replaceWithGptReference(
                        context = appContext,
                        source = source,
                        selectedCharacters = selectedHints,
                        referenceCharacters = referenceHints,
                        replacements = replacements,
                    )
                    assertEquals("$fixtureName GPT source archive count mismatch", selected.size, patch.sourceArchives.size)
                    val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                        ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING: $fixtureName")
                    assertTrue("$fixtureName GPT segmentation did not run once", audit.contains("\"scan_count\": 1"))
                    assertTrue("$fixtureName GPT union repair did not run once", audit.contains("\"repair_pass_count\": 1"))
                    assertTrue(
                        "$fixtureName GPT pixel audit failed: $audit",
                        audit.contains("\"outside_allowed_mask_pixels\": 0") &&
                            audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                            audit.contains("\"donor_source_modified_pixels\": 0") &&
                            audit.contains("\"pass\": true"),
                    )
                    val strictChecks = verifyRenderedReplacementCharacters(
                        context = appContext,
                        source = source,
                        patch = patch,
                        replacements = replacements,
                    )
                    assertEquals("$fixtureName strict OCR count mismatch", selected.size, strictChecks.size)
                    assertTrue(
                        "$fixtureName generated characters did not exactly match requested output: " +
                            strictChecks.joinToString(" | "),
                        strictChecks.all { it.contains("严格字符核验 PASS") },
                    )

                    output = source.copy(Bitmap.Config.ARGB_8888, true)
                        ?: error("Could not allocate GPT output for $fixtureName")
                    val overlay = patch.bitmap.asAndroidBitmap()
                    try {
                        android.graphics.Canvas(output).drawBitmap(
                            overlay,
                            patch.offset.x.toFloat(),
                            patch.offset.y.toFloat(),
                            android.graphics.Paint().apply {
                                isFilterBitmap = false
                                isAntiAlias = false
                                isDither = false
                            },
                        )
                    } finally {
                        overlay.recycle()
                    }
                    persistBitmapToSharedPictures(appContext, "receipt-gpt-matrix-${fixtureName.substringBeforeLast('.')}.png", output)
                    reports.appendLine(
                        "$fixtureName: GPT STRICT PASS; image=${source.width}x${source.height}; " +
                            "targets=${selected.size}; changedPixels=${patch.changedPixels}",
                    )
                    strictChecks.forEach(reports::appendLine)
                    patch.reports.forEach(reports::appendLine)
                } finally {
                    patch?.let { value ->
                        runCatching { value.bitmap.asAndroidBitmap().recycle() }
                        value.sourceArchives.forEach { archive ->
                            runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                        }
                    }
                    output?.takeIf { !it.isRecycled }?.recycle()
                    source.recycle()
                }
            }
        } finally {
            runCatching { recognizer.release() }
        }
        persistTextToSharedDownloads(appContext, "receipt-gpt-matrix-report.txt", reports.toString())
        assertEquals("Both independent receipt photos must pass", 2, fixtureNames.size)
    }

    @Test
    fun oneHundredOriginalGlyphsUseOneScanOneRepairAndOrderIndependentMerge(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, allCharacters) = createSyntheticHundredDigitReceipt()
        val selected = allCharacters.filterIndexed { index, _ -> index % 11 != 10 }
        val donorLabels = allCharacters.filterIndexed { index, _ -> index % 11 == 10 }
        val replacements = selected.map {
            ((it.text.single().digitToInt() + 1) % 10).toString()
        }
        assertEquals("Synthetic stress fixture must select exactly 100 source components", 100, selected.size)
        assertEquals("Synthetic stress fixture must retain ten original donors", 10, donorLabels.size)
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
        var firstOutput: Bitmap? = null
        var secondOutput: Bitmap? = null
        try {
            val selectedHints = toVisualHints(source, selected)
            val donorHints = toVisualHints(source, donorLabels)
            forward = PythonReferenceReplacement.replaceWithGptReference(
                context, source, selectedHints, donorHints, replacements,
            )
            assertEquals(100, forward.sourceArchives.size)
            assertEquals(100, forward.verificationBounds.size)
            val audit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("100-target GPT stress must use one scan", audit.contains("\"scan_count\": 1"))
            assertTrue("100-target GPT stress must use one union repair", audit.contains("\"repair_pass_count\": 1"))
            assertTrue(
                "100-target GPT pixel audit must protect all non-target pixels and donor glyphs",
                audit.contains("\"outside_allowed_mask_pixels\": 0") &&
                    audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                    audit.contains("\"donor_source_modified_pixels\": 0") &&
                    audit.contains("\"pass\": true"),
            )
            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context, source, selectedHints.reversed(), donorHints, replacements.reversed(),
            )
            assertEquals(100, reverse.sourceArchives.size)
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate 100-target GPT output")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            firstOutput = compose(forward)
            secondOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            firstOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            secondOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue("100-target GPT output must be pixel-identical in reverse selection order", first.contentEquals(second))
            persistBitmapToSharedPictures(context, "receipt-synthetic-100-target-gpt-batch.png", firstOutput)
            Log.i("PhotoEditorE2E", "GPT_100_TARGET_STRESS_PASS targets=100; audit=$audit")
        } finally {
            listOf(forward, reverse).filterNotNull().forEach { patch ->
                runCatching { patch.bitmap.asAndroidBitmap().recycle() }
                patch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            firstOutput?.takeIf { !it.isRecycled }?.recycle()
            secondOutput?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

    @Test
    fun sameRowMissingSevenUsesFittedSdfAndIsOrderIndependent(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PythonReferenceReplacement.prepareRuntime(context)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(context))
        val (source, allCharacters) = createSyntheticHundredDigitReceipt()
        val firstRow = allCharacters.first().regionId
        val targets = allCharacters.filter { it.regionId == firstRow }.take(3)
        assertEquals("Same-row missing-seven fallback fixture must contain three targets", 3, targets.size)
        val replacements = listOf("7", "7", "7")
        val references = toVisualHints(
            source,
            allCharacters.filter { it.regionId == firstRow && it.text != "7" && it.id !in targets.map { t -> t.id }.toSet() }
                .plus(allCharacters.filter { it.regionId != firstRow && it.text != "7" }),
        )
        val selectedHints = toVisualHints(source, targets)
        var forward: PythonReferencePatch? = null
        var reverse: PythonReferencePatch? = null
        var firstOutput: Bitmap? = null
        var secondOutput: Bitmap? = null
        try {
            forward = PythonReferenceReplacement.replaceWithGptReference(
                context, source, selectedHints, references, replacements,
            )
            assertEquals(3, forward.sourceArchives.size)
            val audit = forward.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertEquals(
                "Every target must use the fitted SDF fallback when document 7 donors are withheld",
                3,
                audit.split("fitted_alphanumeric_font_library_sdf").size - 1,
            )
            assertTrue("Same-row GPT fallback should use one image scan", audit.contains("\"scan_count\": 1"))
            assertTrue("Same-row GPT fallback should use one shared repair", audit.contains("\"repair_pass_count\": 1"))
            assertTrue(
                "Same-row fitted-SDF fallback must protect neighbors and donor pixels",
                audit.contains("\"outside_allowed_mask_pixels\": 0") &&
                    audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0") &&
                    audit.contains("\"donor_source_modified_pixels\": 0") &&
                    audit.contains("\"pass\": true"),
            )
            reverse = PythonReferenceReplacement.replaceWithGptReference(
                context, source, selectedHints.reversed(), references, replacements.reversed(),
            )
            fun compose(patch: PythonReferencePatch): Bitmap {
                val output = source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Could not allocate same-row vector fallback image")
                val overlay = patch.bitmap.asAndroidBitmap()
                try {
                    android.graphics.Canvas(output).drawBitmap(
                        overlay,
                        patch.offset.x.toFloat(),
                        patch.offset.y.toFloat(),
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isAntiAlias = false
                            isDither = false
                        },
                    )
                } finally {
                    overlay.recycle()
                }
                return output
            }
            firstOutput = compose(forward)
            secondOutput = compose(reverse)
            val first = IntArray(source.width * source.height)
            val second = IntArray(source.width * source.height)
            firstOutput.getPixels(first, 0, source.width, 0, 0, source.width, source.height)
            secondOutput.getPixels(second, 0, source.width, 0, 0, source.width, source.height)
            assertTrue("Same-row GPT vector fallback must be order-independent", first.contentEquals(second))
            persistBitmapToSharedPictures(context, "receipt-synthetic-same-row-gpt-vector-fallback.png", firstOutput)
            Log.i("PhotoEditorE2E", "GPT_SAME_ROW_MISSING_SEVEN_PASS audit=$audit")
        } finally {
            listOf(forward, reverse).filterNotNull().forEach { patch ->
                runCatching { patch.bitmap.asAndroidBitmap().recycle() }
                patch.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            firstOutput?.takeIf { !it.isRecycled }?.recycle()
            secondOutput?.takeIf { !it.isRecycled }?.recycle()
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
                File(modelDirectory, name).outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        PythonReferenceReplacement.prepareRuntime(appContext)
        assertTrue("OpenCV native runtime did not load", OpenCVUtils.init(appContext))
        val source = testContext.assets.open("regression/receipt_monospace.png").use { input ->
            BitmapFactory.decodeStream(input) ?: error("Could not decode receipt regression fixture")
        }
        var recognizer: PaddleOCR? = null
        var patch: PythonReferencePatch? = null
        var output: Bitmap? = null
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
            val ocrRegions = buildOcrTextRegions(recognizer.recognize(source).results)
            val lines = groupOcrTextRegions(ocrRegions)
            val selectedLine = lines.firstOrNull { line ->
                line.regions.flatMap { it.characters }.any { it.text == "5" } &&
                    line.regions.flatMap { it.characters }.any { it.text == "6" }
            } ?: error(
                "STRICT_TARGET_SELECTION_FAILED: PaddleOCR did not locate a line containing both 5 and 6; " +
                    ocrRegions.joinToString(" | ") { it.text },
            )
            val lineCharacters = selectedLine.regions.flatMap { it.characters }.sortedBy { it.bounds.left }
            val target = lineCharacters.firstOrNull { it.text == "5" }
                ?: error("STRICT_TARGET_SELECTION_FAILED: no 5 glyph in the OCR line")
            assertTrue(
                "The same OCR line must contain a distinct original 6 donor",
                lineCharacters.any { it.text == "6" && it.id != target.id },
            )
            val allCharacters = ocrRegions.flatMap { it.characters }
            val selectedHints = toVisualHints(source, listOf(target))
            val referenceHints = toVisualHints(source, allCharacters.filter { it.id != target.id })
            recognizer.release()
            recognizer = null

            patch = PythonReferenceReplacement.replaceWithGptReference(
                context = appContext,
                source = source,
                selectedCharacters = selectedHints,
                referenceCharacters = referenceHints,
                replacements = listOf("6"),
            )
            assertEquals(1, patch.sourceArchives.size)
            assertNotNull("GPT must record a real source donor for 5->6", patch.sourceArchives.single().donorBounds)
            val audit = patch.reports.firstOrNull { it.startsWith("GPT 全局审计：") }
                ?: error("GPT_REFERENCE_GLOBAL_AUDIT_MISSING")
            assertTrue("Original donor glyph must remain bit-identical", audit.contains("\"donor_source_modified_pixels\": 0"))
            assertTrue("Unselected neighbors must be protected", audit.contains("\"unselected_neighbor_or_halo_modified_pixels\": 0"))
            val strictChecks = verifyRenderedReplacementCharacters(
                context = appContext,
                source = source,
                patch = patch,
                replacements = listOf("6"),
            )
            assertEquals(1, strictChecks.size)
            assertTrue(
                "The final rendered glyph must be exactly recognized as 6",
                strictChecks.single().contains("expected=6") && strictChecks.single().contains("actual=6"),
            )

            output = source.copy(Bitmap.Config.ARGB_8888, true)
                ?: error("Could not allocate strict 5-to-6 output")
            val overlay = patch.bitmap.asAndroidBitmap()
            try {
                android.graphics.Canvas(output).drawBitmap(
                    overlay,
                    patch.offset.x.toFloat(),
                    patch.offset.y.toFloat(),
                    android.graphics.Paint().apply {
                        isFilterBitmap = false
                        isAntiAlias = false
                        isDither = false
                    },
                )
            } finally {
                overlay.recycle()
            }
            persistBitmapToSharedPictures(appContext, "receipt-monospace-gpt-5-to-6.png", output)
            Log.i("PhotoEditorE2E", "RECEIPT_MONOSPACE_GPT_5_TO_6_STRICT_PASS " + strictChecks.single())
        } finally {
            runCatching { recognizer?.release() }
            patch?.let { value ->
                runCatching { value.bitmap.asAndroidBitmap().recycle() }
                value.sourceArchives.forEach { archive ->
                    runCatching { archive.originalCrop.asAndroidBitmap().recycle() }
                }
            }
            output?.takeIf { !it.isRecycled }?.recycle()
            source.recycle()
        }
    }

}
