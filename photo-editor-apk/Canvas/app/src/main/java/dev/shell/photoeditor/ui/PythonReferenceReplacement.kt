/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.shell.photoeditor.models.GptSourceGlyphArchive
import dev.shell.photoeditor.models.FontGptGlyphGenerator
import dev.shell.photoeditor.ext.EraserPatch
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ext.LocalMaskedTeleaInpainting
import kotlinx.coroutines.CancellationException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import org.json.JSONArray
import org.json.JSONObject

internal data class PythonReferencePatch(
    val bitmap: ImageBitmap,
    val offset: IntOffset,
    val reports: List<String>,
    val changedPixels: Int,
    val verificationBounds: List<IntRect> = emptyList(),
    val sourceArchives: List<GptSourceGlyphArchive> = emptyList(),
    val engineRoute: String = "gpt_reference_pixel",
)

internal fun isMicroCalibrationPhaseTwoSatisfied(
    isWatermarkRoute: Boolean,
    initialMax: Double,
    finalMax: Double,
    phaseTwoAttempts: Int,
    adjustmentCount: Int,
    phaseTwoComplete: Boolean,
): Boolean {
    if (!isWatermarkRoute) {
        return finalMax < 0.01 || phaseTwoAttempts == 3
    }

    // A target already below the strict threshold at input needs no phase-two
    // work. The Python report marks that path NOT_REQUIRED_ALREADY_STRICT and
    // leaves phase_2_complete=false because no refinement loop was entered.
    // Do not mistake that valid zero-attempt state for an incomplete retry.
    val strictPassWithoutRefinement = initialMax < 0.01 && finalMax < 0.01 &&
        phaseTwoAttempts == 0 && adjustmentCount == 0
    val strictPassAfterThreeTrials = phaseTwoAttempts == 3 &&
        adjustmentCount == 3 && phaseTwoComplete
    return strictPassWithoutRefinement || strictPassAfterThreeTrials
}

internal fun isRecoverableWatermarkSurfaceFailure(message: String): Boolean {
    if (!message.contains("ANDROID_WATERMARK_ROUTE_FAILED")) return false
    return message.contains("WATERMARK_STYLE_NOT_CONFIDENT") ||
        message.contains("WATERMARK_SURFACE_REPAIR_NO_NATURAL_LOCAL_EXEMPLAR")
}

private fun throwableChainMessage(failure: Throwable): String {
    val messages = mutableListOf<String>()
    val seen = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<Throwable, Boolean>()
    )
    var current: Throwable? = failure
    while (current != null && seen.add(current)) {
        val message = current.message?.takeIf { it.isNotBlank() }
        if (message != null) messages += current.javaClass.simpleName + ": " + message
        current = current.cause
    }
    return messages.joinToString(" | ").ifBlank { failure.javaClass.name }
}

internal object PythonReferenceReplacement {
    private data class ExtractedFontBundle(val directory: File?, val pathsJson: String)

    private fun extractFontBundle(context: Context, bytes: ByteArray): ExtractedFontBundle {
        if (bytes.isEmpty()) return ExtractedFontBundle(null, "{}")
        val root = File(context.cacheDir, "gpt-style-fonts-${System.nanoTime()}")
        check(root.mkdirs() || root.isDirectory) { "GPT_STYLE_FONT_CACHE_CREATE_FAILED" }
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val target = File(root, entry.name)
                    val rootPath = root.canonicalPath + File.separator
                    check(target.canonicalPath.startsWith(rootPath) || target.canonicalPath == root.canonicalPath) {
                        "GPT_STYLE_FONT_BUNDLE_PATH_TRAVERSAL"
                    }
                    if (entry.isDirectory) {
                        check(target.mkdirs() || target.isDirectory) { "GPT_STYLE_FONT_DIRECTORY_CREATE_FAILED" }
                    } else {
                        check(target.parentFile?.mkdirs() == true || target.parentFile?.isDirectory == true) {
                            "GPT_STYLE_FONT_PARENT_CREATE_FAILED"
                        }
                        target.outputStream().buffered().use { output -> zip.copyTo(output) }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            val sourceMap = JSONObject(File(root, "font_paths.json").readText(Charsets.UTF_8))
            val absoluteMap = JSONObject()
            val keys = sourceMap.keys()
            while (keys.hasNext()) {
                val character = keys.next()
                val relativePaths = sourceMap.getJSONArray(character)
                val absolutePaths = JSONArray()
                for (index in 0 until relativePaths.length()) {
                    val fontFile = File(root, relativePaths.getString(index))
                    check(fontFile.isFile && fontFile.length() > 0L) {
                        "GPT_STYLE_FONT_FILE_MISSING: ${relativePaths.getString(index)}"
                    }
                    absolutePaths.put(fontFile.absolutePath)
                }
                check(absolutePaths.length() > 0) { "GPT_STYLE_FONT_OPTIONS_EMPTY: $character" }
                absoluteMap.put(character, absolutePaths)
            }
            return ExtractedFontBundle(root, absoluteMap.toString())
        } catch (failure: Throwable) {
            root.deleteRecursively()
            throw failure
        }
    }

    private data class Candidate(
        val region: ReplacementPixelCharacter,
        val alongDistance: Float,
        val crossDistance: Float,
    )

    private fun intArrayLittleEndianBytes(values: IntArray): ByteArray =
        ByteBuffer.allocate(values.size * Int.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { asIntBuffer().put(values) }
            .array()

    private fun floatArrayLittleEndianBytes(values: FloatArray): ByteArray =
        ByteBuffer.allocate(values.size * Float.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { asFloatBuffer().put(values) }
            .array()

    /** Return the captured source-ink centroid; never render from OCR coordinates. */
    private fun pixelAnchor(region: ReplacementPixelCharacter, scan: PythonReferenceBatchScan): Offset {
        val label = scan.componentLabelByHintId[region.id]
            ?: error("PYTHON_REFERENCE_PIXEL_LABEL_MISSING: " + region.text + "#" + region.id)
        val offset = label * 2
        require(offset + 1 < scan.componentCenters.size) {
            "PYTHON_REFERENCE_PIXEL_CENTROID_MISSING: " + region.text + "#" + region.id
        }
        return Offset(scan.componentCenters[offset], scan.componentCenters[offset + 1])
    }

    private fun advanceAxis(region: ReplacementPixelCharacter): Offset {
        val start = region.quadrilateral[0]
        val end = if (region.isVertical) region.quadrilateral[3] else region.quadrilateral[1]
        val dx = end.x - start.x
        val dy = end.y - start.y
        val length = hypot(dx, dy)
        require(length.isFinite() && length >= 1f) {
            "PYTHON_REFERENCE_INVALID_PIXEL_GLYPH_DIRECTION: character=${region.text}; id=${region.id}"
        }
        return Offset(dx / length, dy / length)
    }

    /**
     * Reject a native donor before rendering when its antialias support would
     * land on another original glyph at the target position. The donor alpha
     * support is the donor's original component dilated by one source pixel,
     * matching recover_source_alpha() in the Python renderer.
     */
    private fun nativeDonorFitsTargetWithoutNeighbourOverlap(
        target: ReplacementPixelCharacter,
        donor: ReplacementPixelCharacter,
        scan: PythonReferenceBatchScan,
    ): Boolean {
        val targetLabel = scan.componentLabelByHintId[target.id] ?: return false
        val donorLabel = scan.componentLabelByHintId[donor.id] ?: return false
        val targetOffset = targetLabel * 5
        val donorOffset = donorLabel * 5
        if (targetOffset + 4 >= scan.componentStats.size ||
            donorOffset + 4 >= scan.componentStats.size
        ) return false

        val tx = scan.componentStats[targetOffset]
        val ty = scan.componentStats[targetOffset + 1]
        val tw = scan.componentStats[targetOffset + 2]
        val th = scan.componentStats[targetOffset + 3]
        val dx = scan.componentStats[donorOffset]
        val dy = scan.componentStats[donorOffset + 1]
        val dw = scan.componentStats[donorOffset + 2]
        val dh = scan.componentStats[donorOffset + 3]
        if (tw <= 0 || th <= 0 || dw <= 0 || dh <= 0) return false

        val donorLeft = (dx - 1).coerceAtLeast(0)
        val donorTop = (dy - 1).coerceAtLeast(0)
        val donorRight = (dx + dw + 1).coerceAtMost(scan.imageWidth)
        val donorBottom = (dy + dh + 1).coerceAtMost(scan.imageHeight)
        val targetLeft = (tx - 1).coerceAtLeast(0)
        val targetTop = (ty - 1).coerceAtLeast(0)
        val supportWidth = donorRight - donorLeft
        val supportHeight = donorBottom - donorTop
        if (supportWidth <= 0 || supportHeight <= 0 ||
            targetLeft + supportWidth > scan.imageWidth ||
            targetTop + supportHeight > scan.imageHeight
        ) return false

        for (localY in 0 until supportHeight) {
            val sourceY = donorTop + localY
            val destinationY = targetTop + localY
            for (localX in 0 until supportWidth) {
                val sourceX = donorLeft + localX
                var donorSupport = false
                for (neighbourY in (sourceY - 1).coerceAtLeast(dy)..(sourceY + 1).coerceAtMost(dy + dh - 1)) {
                    for (neighbourX in (sourceX - 1).coerceAtLeast(dx)..(sourceX + 1).coerceAtMost(dx + dw - 1)) {
                        if (scan.labels[neighbourY * scan.imageWidth + neighbourX] == donorLabel) {
                            donorSupport = true
                            break
                        }
                    }
                    if (donorSupport) break
                }
                if (!donorSupport) continue

                val destinationX = targetLeft + localX
                val destinationLabel = scan.labels[destinationY * scan.imageWidth + destinationX]
                if (destinationLabel > 0 && destinationLabel != targetLabel) return false
            }
        }
        return true
    }

    private fun chooseSample(
        target: ReplacementPixelCharacter,
        replacement: String,
        references: List<ReplacementPixelCharacter>,
        selectedIds: Set<Int>,
        approvedSampleIds: Set<Int>?,
        batchScan: PythonReferenceBatchScan,
    ): ReplacementPixelCharacter? {
        if (approvedSampleIds != null && approvedSampleIds.isEmpty()) return null
        val targetCenter = pixelAnchor(target, batchScan)
        val axis = advanceAxis(target)
        val cross = Offset(-axis.y, axis.x)
        val sameRowTolerance = max(4f, target.bounds.height * 0.12f)
        val candidates = references.asSequence()
            .filter {
                it.id !in selectedIds && it.id != target.id && it.text == replacement &&
                    it.isVertical == target.isVertical && it.quadrilateral.size == 4
            }
            .map { candidate ->
                val point = pixelAnchor(candidate, batchScan)
                val dx = point.x - targetCenter.x
                val dy = point.y - targetCenter.y
                Candidate(
                    region = candidate,
                    alongDistance = dx * axis.x + dy * axis.y,
                    crossDistance = abs(dx * cross.x + dy * cross.y),
                )
            }
            .filter { candidate ->
                val approved = if (approvedSampleIds != null) {
                    candidate.region.id in approvedSampleIds
                } else {
                    candidate.crossDistance <= sameRowTolerance
                }
                approved && nativeDonorFitsTargetWithoutNeighbourOverlap(target, candidate.region, batchScan)
            }
            .sortedWith(
                compareBy<Candidate> { if (it.alongDistance >= 0f) 0 else 1 }
                    .thenBy { abs(it.alongDistance) }
                    .thenBy { it.crossDistance },
            )
            .toList()

        return candidates.firstOrNull()?.region
    }

    private fun ensurePythonStarted(context: Context) {
        synchronized(PythonReferenceReplacement::class.java) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        }
    }

    /**
     * Load Chaquopy's libc++ runtime before any OpenCV AAR native library is loaded.
     * The OpenCV AAR bundles an older libc++_shared.so which lacks symbols required
     * by the Chaquopy cv2 wheel if it wins the process-wide SONAME load.
     */
    fun prepareRuntime(context: Context) {
        ensurePythonStarted(context)
        // Import cv2 now so Chaquopy's libc++_shared is loaded before OpenCV AAR JNI.
        Python.getInstance().getModule("cv2")
    }

    private fun encodePng(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                "PYTHON_REFERENCE_INPUT_ENCODE_FAILED"
            }
            output.toByteArray()
        }

    private fun mergeFontPathsJson(
        existingJson: String,
        generatedPaths: Map<String, List<String>>,
    ): String {
        if (generatedPaths.isEmpty()) return existingJson
        val merged = JSONObject(existingJson)
        for ((character, generated) in generatedPaths) {
            val output = JSONArray()
            val seen = linkedSetOf<String>()
            (generated + List(merged.optJSONArray(character)?.length() ?: 0) { index ->
                merged.getJSONArray(character).getString(index)
            }).forEach { candidate ->
                if (candidate.isNotBlank() && seen.add(candidate)) output.put(candidate)
            }
            merged.put(character, output)
        }
        return merged.toString()
    }

    /**
     * Complete GPT reference engine entry point.
     *
     * OCR supplies only semantic labels and approximate centers. GPT Python owns
     * the real segmentation, component mapping, donor selection, row geometry,
     * alpha recovery, repair mask, rendering, overlay merge and pixel audit.
     * No Kotlin PixelTextScanner geometry or legacy batch renderer is consulted.
     */
    suspend fun replaceWithGptReference(
        context: Context,
        source: Bitmap,
        selectedCharacters: List<VisualCharacterHint>,
        referenceCharacters: List<VisualCharacterHint>,
        replacements: List<String>,
    ): PythonReferencePatch {
        require(!source.isRecycled && selectedCharacters.isNotEmpty()) {
            "GPT_REFERENCE_INVALID_SOURCE"
        }
        require(selectedCharacters.size == replacements.size) {
            "GPT_REFERENCE_SELECTION_COUNT_MISMATCH"
        }
        selectedCharacters.forEachIndexed { index, hint ->
            require(singleGrapheme(hint.text) != null) {
                "GPT_REFERENCE_SOURCE_NOT_SINGLE_GRAPHEME: ${hint.text}#${hint.id}"
            }
            require(singleGrapheme(replacements[index]) == replacements[index]) {
                "GPT_REFERENCE_REPLACEMENT_NOT_SINGLE_GRAPHEME: ${replacements[index]}"
            }
        }

        val selectedIds = selectedCharacters.mapTo(mutableSetOf()) { it.id }
        val requests = JSONArray().apply {
            selectedCharacters.forEachIndexed { index, target ->
                val anchorX = target.normalizedCenterX * source.width
                val anchorY = target.normalizedCenterY * source.height
                put(
                    JSONObject()
                        .put("name", "target_${index + 1}_${target.text}_${target.id}")
                        .put("hint_id", target.id.toString())
                        .put("source", checkNotNull(singleGrapheme(target.text)))
                        .put("target_anchor_xy", JSONArray().put(anchorX.toDouble()).put(anchorY.toDouble()))
                        .put("anchor_radius", target.anchorSearchRadiusPx.toDouble())
                        .put("replacement", replacements[index])
                        .put("mode", "native")
                        .put("draw_fallback", true)
                        .put("allow_cross_row_donor", true),
                )
            }
        }
        val semanticHints = (referenceCharacters + selectedCharacters)
            .distinctBy { it.id }
            .mapNotNull { hint ->
                val grapheme = singleGrapheme(hint.text) ?: return@mapNotNull null
                val codePoint = grapheme.codePointAt(0)
                if (codePoint > 0x7F || !Character.isLetterOrDigit(codePoint)) {
                    return@mapNotNull null
                }
                val semanticHint = JSONObject()
                    .put("id", hint.id)
                    .put("text", grapheme)
                    .put(
                        "anchor_xy",
                        JSONArray()
                            .put((hint.normalizedCenterX * source.width).toDouble())
                            .put((hint.normalizedCenterY * source.height).toDouble()),
                    )
                    .put("confidence", hint.confidence.toDouble())
                    .put("selected", hint.id in selectedIds)
                    .put("anchor_radius", hint.anchorSearchRadiusPx.toDouble())
                hint.ocrBoxXYWH?.let { box ->
                    semanticHint.put(
                        "ocr_box_xywh",
                        JSONArray().apply { box.forEach { coordinate -> put(coordinate.toDouble()) } },
                    )
                }
                semanticHint
            }
        val ocrHintsJson = JSONArray().apply {
            semanticHints.forEach(::put)
        }.toString()

        prepareRuntime(context)
        val module = Python.getInstance().getModule("gpt_android_reference_adapter")
        // These compact assets are loaded only during an explicit edit transaction.
        // The engine source is the exact locally tested 0.4.4 implementation.
        val fontBundleBytes = if (replacements.any { value ->
            singleGrapheme(value)?.let { it.length == 1 && it[0].code < 128 && it[0].isLetterOrDigit() } == true
        }) {
            context.applicationContext.assets.open("gpt_style_fonts_v044_subset.zip").use { input ->
                input.readBytes().also { bytes ->
                    check(bytes.isNotEmpty()) { "GPT_STYLE_FONT_BUNDLE_EMPTY" }
                }
            }
        } else {
            ByteArray(0)
        }
        val extractedFontBundle = extractFontBundle(context, fontBundleBytes)
        val fontGptGeneration = FontGptGlyphGenerator.generate(
            context = context.applicationContext,
            source = source,
            selected = selectedCharacters,
            references = referenceCharacters,
            replacements = replacements,
        )
        val fontPathsJson = mergeFontPathsJson(
            existingJson = extractedFontBundle.pathsJson,
            generatedPaths = fontGptGeneration.fontPathsByCharacter,
        )
        val engineSourceXz = context.applicationContext.assets
            .open("gpt_style_redraw_engine.py.xz").use { input ->
                input.readBytes().also { bytes ->
                    check(bytes.size > 1000) { "GPT_STYLE_ENGINE_ASSET_EMPTY" }
                }
            }
        val adapterSourceXz = context.applicationContext.assets
            .open("gpt_android_reference_adapter.py.xz").use { input ->
                input.readBytes().also { bytes ->
                    check(bytes.size > 1000) { "GPT_STYLE_ADAPTER_ASSET_EMPTY" }
                }
            }
        val result = try {
            module.callAttr(
                "replace_batch_from_android_bytes",
                encodePng(source),
                requests.toString(),
                ocrHintsJson,
                25,
                11,
                2.0,
                fontPathsJson,
                engineSourceXz,
                adapterSourceXz,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val failureDetails = throwableChainMessage(failure)
            if (!isRecoverableWatermarkSurfaceFailure(failureDetails)) throw failure
            return replaceWithLocalPixelArchiveFallback(
                context = context,
                source = source,
                selectedCharacters = selectedCharacters,
                referenceCharacters = referenceCharacters,
                replacements = replacements,
                watermarkFailureDetails = failureDetails,
            )
        } finally {
            extractedFontBundle.directory?.deleteRecursively()
            fontGptGeneration.temporaryDirectory?.deleteRecursively()
        }
        val outputBytes = result.callAttr("__getitem__", "output_png")
            .toJava(ByteArray::class.java)
        val reportJson = result.callAttr("__getitem__", "report_json").toString()
        val targetGeometryJson = result.callAttr("__getitem__", "target_geometry_json").toString()
        val report = JSONObject(reportJson)
        val segmentation = report.optJSONObject("segmentation")
            ?: error("GPT_REFERENCE_REPORT_SEGMENTATION_MISSING")
        val repair = report.optJSONObject("background_repair")
            ?: error("GPT_REFERENCE_REPORT_BACKGROUND_REPAIR_MISSING")
        val audit = report.optJSONObject("final_pixel_audit")
            ?: error("GPT_REFERENCE_REPORT_PIXEL_AUDIT_MISSING")
        check(audit.optBoolean("pass", false)) {
            "GPT_REFERENCE_PIXEL_AUDIT_FAILED: $reportJson"
        }
        check(segmentation.optInt("scan_count", 0) == 1) {
            "GPT_REFERENCE_MUST_USE_ONE_FULL_IMAGE_SCAN: $reportJson"
        }
        val visualRowCount = report.optInt("visual_row_count", 0)
        val targetCount = report.optInt("target_count", 0)
        val repairPassCount = repair.optInt("repair_pass_count", 0)
        check(visualRowCount > 0 && targetCount == selectedCharacters.size &&
            repairPassCount == targetCount
        ) {
            "GPT_REFERENCE_REPAIR_PASS_COUNT_MUST_MATCH_TARGETS: " +
                "rows=$visualRowCount; targets=$targetCount; repairs=$repairPassCount; $reportJson"
        }
        val microTargets = report.optJSONArray("targets")
            ?: error("GPT_REFERENCE_MICRO_CALIBRATION_TARGETS_MISSING")
        check(microTargets.length() == selectedCharacters.size) {
            "GPT_REFERENCE_MICRO_CALIBRATION_TARGET_COUNT_MISMATCH: $reportJson"
        }
        for (index in 0 until microTargets.length()) {
            val targetReport = microTargets.getJSONObject(index)
            val calibration = targetReport.optJSONObject("micro_calibration")
                ?: error("GPT_REFERENCE_MICRO_CALIBRATION_MISSING: target=$index")
            val initial = calibration.optJSONObject("initial_errors")
                ?: error("GPT_REFERENCE_MICRO_INITIAL_ERRORS_MISSING: target=$index")
            val final = calibration.optJSONObject("final_errors")
                ?: error("GPT_REFERENCE_MICRO_FINAL_ERRORS_MISSING: target=$index")
            val coverageComparable = calibration.optBoolean("coverage_stroke_comparable", true)
            val isWatermarkRoute = report.optJSONObject("adapter_route")
                ?.optBoolean("selected", false) == true
            val metricKeys = if (isWatermarkRoute) {
                mutableListOf("binary_stroke", "edge_profile_mae", "baseline_error_px", "center_error_px")
            } else {
                mutableListOf("binary_stroke")
            }
            if (coverageComparable) metricKeys += "coverage_stroke"
            val initialMax = metricKeys.maxOf { initial.optDouble(it, Double.POSITIVE_INFINITY) }
            val finalMax = metricKeys.maxOf { final.optDouble(it, Double.POSITIVE_INFINITY) }
            val attempts = calibration.optJSONArray("adjustments")
                ?: error("GPT_REFERENCE_MICRO_ADJUSTMENT_LOG_MISSING: target=$index")
            val phaseTwoAttempts = calibration.optInt("phase_2_attempts", attempts.length())
            val phaseTwoComplete = calibration.optBoolean("phase_2_complete", false)
            val phaseTwoSatisfied = isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = isWatermarkRoute,
                initialMax = initialMax,
                finalMax = finalMax,
                phaseTwoAttempts = phaseTwoAttempts,
                adjustmentCount = attempts.length(),
                phaseTwoComplete = phaseTwoComplete,
            )
            check(initialMax < 0.1 && finalMax < 0.1 && attempts.length() <= 3 &&
                phaseTwoSatisfied
            ) {
                "GPT_REFERENCE_MICRO_CALIBRATION_THRESHOLD_FAILED: target=$index; " +
                    "initial=$initialMax; final=$finalMax; attempts=${attempts.length()}; $reportJson"
            }
        }

        val output = BitmapFactory.decodeByteArray(outputBytes, 0, outputBytes.size)
            ?: error("GPT_REFERENCE_OUTPUT_DECODE_FAILED")
        try {
            require(output.width == source.width && output.height == source.height) {
                "GPT_REFERENCE_OUTPUT_DIMENSIONS_MISMATCH: actual=${output.width}x${output.height}; " +
                    "expected=${source.width}x${source.height}"
            }
            val sourcePixels = IntArray(source.width * source.height)
            val outputPixels = IntArray(source.width * source.height)
            source.getPixels(sourcePixels, 0, source.width, 0, 0, source.width, source.height)
            output.getPixels(outputPixels, 0, output.width, 0, 0, output.width, output.height)
            var left = source.width
            var top = source.height
            var right = -1
            var bottom = -1
            var changedPixels = 0
            for (index in sourcePixels.indices) {
                if (sourcePixels[index] == outputPixels[index]) continue
                val x = index % source.width
                val y = index / source.width
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
                changedPixels++
            }
            require(changedPixels > 0 && right > left && bottom > top) {
                "GPT_REFERENCE_NO_OUTPUT_PIXELS_CHANGED"
            }

            val archiveJson = JSONArray(targetGeometryJson)
            require(archiveJson.length() == selectedCharacters.size) {
                "GPT_REFERENCE_TARGET_ARCHIVE_COUNT_MISMATCH: " +
                    "archives=${archiveJson.length()}; targets=${selectedCharacters.size}"
            }
            val verificationBounds = ArrayList<IntRect>(archiveJson.length())
            val sourceArchives = ArrayList<GptSourceGlyphArchive>(archiveJson.length())
            val archiveReports = ArrayList<String>(archiveJson.length())
            for (index in 0 until archiveJson.length()) {
                val item = archiveJson.getJSONObject(index)
                val sourceBox = item.getJSONArray("target_bbox_xywh")
                val sx = sourceBox.getInt(0)
                val sy = sourceBox.getInt(1)
                val sw = sourceBox.getInt(2)
                val sh = sourceBox.getInt(3)
                require(sx >= 0 && sy >= 0 && sw > 0 && sh > 0 &&
                    sx + sw <= source.width && sy + sh <= source.height
                ) {
                    "GPT_REFERENCE_SOURCE_COMPONENT_BOUNDS_INVALID: target=$index; box=$sourceBox"
                }
                val renderedBox = item.getJSONArray("rendered_bbox_xywh")
                val rx = renderedBox.getInt(0)
                val ry = renderedBox.getInt(1)
                val rw = renderedBox.getInt(2)
                val rh = renderedBox.getInt(3)
                require(rx >= 0 && ry >= 0 && rw > 0 && rh > 0 &&
                    rx + rw <= source.width && ry + rh <= source.height
                ) {
                    "GPT_REFERENCE_RENDERED_BOUNDS_INVALID: target=$index; box=$renderedBox"
                }
                verificationBounds += IntRect(rx, ry, rx + rw, ry + rh)

                val componentMask = Base64.decode(
                    item.getString("source_component_mask_base64"),
                    Base64.DEFAULT,
                )
                require(componentMask.size == sw * sh) {
                    "GPT_REFERENCE_SOURCE_COMPONENT_MASK_SIZE_MISMATCH: target=$index"
                }
                val edgeAlpha = Base64.decode(
                    item.getString("source_edge_alpha_base64"),
                    Base64.DEFAULT,
                )
                val alphaReport = item.getJSONObject("source_alpha_report")
                val alphaCrop = alphaReport.getJSONArray("crop_xyxy")
                val ax = alphaCrop.getInt(0)
                val ay = alphaCrop.getInt(1)
                val aw = alphaCrop.getInt(2) - ax
                val ah = alphaCrop.getInt(3) - ay
                require(aw > 0 && ah > 0 && edgeAlpha.size == aw * ah) {
                    "GPT_REFERENCE_SOURCE_EDGE_ALPHA_SIZE_MISMATCH: target=$index; " +
                        "expected=${aw * ah}; actual=${edgeAlpha.size}"
                }
                val originalCrop = Bitmap.createBitmap(source, sx, sy, sw, sh)
                val donorBox = item.optJSONArray("donor_bbox_xywh")
                val donorBounds = if (donorBox == null || donorBox.length() < 4) {
                    null
                } else {
                    val dx = donorBox.getInt(0)
                    val dy = donorBox.getInt(1)
                    val dw = donorBox.getInt(2)
                    val dh = donorBox.getInt(3)
                    IntRect(dx, dy, dx + dw, dy + dh)
                }
                sourceArchives += GptSourceGlyphArchive(
                    originalText = selectedCharacters[index].text,
                    replacementText = replacements[index],
                    componentLabel = item.getInt("target_component_label"),
                    componentArea = item.getInt("target_area"),
                    sourceBounds = IntRect(sx, sy, sx + sw, sy + sh),
                    renderedBounds = IntRect(rx, ry, rx + rw, ry + rh),
                    donorBounds = donorBounds,
                    originalCrop = originalCrop.asImageBitmap(),
                    sourceComponentMask = componentMask,
                    sourceEdgeAlphaBounds = IntRect(ax, ay, ax + aw, ay + ah),
                    sourceEdgeAlpha = edgeAlpha,
                    sourceAlphaReport = alphaReport.toString(),
                )
                archiveReports +=
                    "GPT 源字档案：${selectedCharacters[index].text}#${selectedCharacters[index].id}；" +
                    "pixelComponent=${item.getInt("target_component_label")}；" +
                    "source=${sx},${sy},${sw},${sh}；rendered=${rx},${ry},${rw},${rh}；" +
                    "donor=${donorBounds ?: "GPT vector fallback"}"
            }

            val patchWidth = right - left
            val patchHeight = bottom - top
            val patchPixels = IntArray(patchWidth * patchHeight)
            for (y in 0 until patchHeight) {
                for (x in 0 until patchWidth) {
                    val sourceIndex = (top + y) * source.width + left + x
                    patchPixels[y * patchWidth + x] =
                        if (sourcePixels[sourceIndex] != outputPixels[sourceIndex]) {
                            outputPixels[sourceIndex]
                        } else {
                            android.graphics.Color.TRANSPARENT
                        }
                }
            }
            val patch = Bitmap.createBitmap(patchWidth, patchHeight, Bitmap.Config.ARGB_8888)
            patch.setPixels(patchPixels, 0, patchWidth, 0, 0, patchWidth, patchHeight)
            return PythonReferencePatch(
                bitmap = patch.asImageBitmap(),
                offset = IntOffset(left, top),
                reports = fontGptGeneration.reports + listOf(
                    "执行引擎：GPT 原始视觉像素参考算法（Python/NumPy/OpenCV）",
                    "前景分割：灰度 Adaptive Gaussian；blockSize=25；C=11；THRESH_BINARY_INV；8 邻域。",
                    "像素流程：一次全图连通域扫描；每个视觉行一次 union Telea 背景修复；原生供体优先，缺字按同图字形/字体风格拟合重绘；冲突按原目标中心分配。",
                    "GPT 全局审计：$reportJson",
                ) + archiveReports,
                changedPixels = changedPixels,
                verificationBounds = verificationBounds,
                sourceArchives = sourceArchives,
            )
        } finally {
            output.recycle()
        }
    }

    /**
     * A narrowly-scoped recovery for the two camera-watermark background gates.
     * It rescans the untouched source into pixel-derived snapshots, repairs only
     * those snapshot masks, and then runs the existing glyph and pixel audits.
     */
    private suspend fun replaceWithLocalPixelArchiveFallback(
        context: Context,
        source: Bitmap,
        selectedCharacters: List<VisualCharacterHint>,
        referenceCharacters: List<VisualCharacterHint>,
        replacements: List<String>,
        watermarkFailureDetails: String,
    ): PythonReferencePatch {
        require(selectedCharacters.isNotEmpty() && selectedCharacters.size == replacements.size) {
            "WATERMARK_LOCAL_FALLBACK_SELECTION_INVALID"
        }
        val image = source.asImageBitmap()
        val capture = captureTextCharacterSnapshots(
            image = image,
            characters = selectedCharacters,
            referenceCharacters = referenceCharacters,
            replacements = replacements,
        )
        require(capture.snapshots.size == selectedCharacters.size) {
            "WATERMARK_LOCAL_FALLBACK_PIXEL_SNAPSHOT_COUNT_MISMATCH: " +
                "snapshots=\${capture.snapshots.size}; targets=\${selectedCharacters.size}"
        }
        val assessment = LocalMaskedTeleaInpainting.assess(image, capture.snapshots)
        val backgroundPatch = if (assessment.useTelea) {
            LocalMaskedTeleaInpainting.erase(image, capture.snapshots)
        } else {
            val rectangles = capture.snapshots.map { snapshot ->
                val bounds = snapshot.bounds
                require(
                    bounds.left >= 0 && bounds.top >= 0 &&
                        bounds.right > bounds.left && bounds.bottom > bounds.top &&
                        bounds.right <= source.width && bounds.bottom <= source.height
                ) {
                    "WATERMARK_GARNET_PIXEL_REPAIR_BOUNDS_INVALID: $bounds"
                }
                bounds
            }
            val engine = GaRNetInpaintingEngine.create(context.applicationContext)
            try {
                engine.eraseRectangles(image, rectangles)
            } finally {
                engine.close()
            }
        }

        val repairMode = if (assessment.useTelea) "local_masked_telea" else "garnet_scene_text"
        val rendered = renderTextReplacementPatch(
            repaired = backgroundPatch,
            snapshots = capture.snapshots,
            replacements = replacements,
            captureDiagnostics = capture.diagnostics + assessment.diagnostics + listOf(
                "GPT 相机水印原路径因背景门禁停止：$watermarkFailureDetails",
                "局部恢复策略：$repairMode；输入区域来自独立原图像素扫描的 TextCharacterSnapshot.bounds，不使用 OCR 框。",
                "字形绘制：继续使用原始像素档案、同行真实样本优先和现有矢量候选；不进行整图重绘。",
            ),
        )
        val report = rendered.report
        check(
            report.characterCount == selectedCharacters.size &&
                report.verifiedArchiveFields == report.expectedArchiveFields &&
                report.issues.isEmpty()
        ) {
            "WATERMARK_LOCAL_FALLBACK_RENDER_AUDIT_FAILED: " + report.toDisplayText()
        }

        val patchBitmap = rendered.bitmap.asAndroidBitmap()
        require(
            backgroundPatch.offset.x >= 0 && backgroundPatch.offset.y >= 0 &&
                backgroundPatch.offset.x + patchBitmap.width <= source.width &&
                backgroundPatch.offset.y + patchBitmap.height <= source.height
        ) {
            "WATERMARK_LOCAL_FALLBACK_PATCH_BOUNDS_INVALID: " +
                "offset=\${backgroundPatch.offset}; size=\${patchBitmap.width}x\${patchBitmap.height}; " +
                "source=\${source.width}x\${source.height}"
        }
        val sourceRow = IntArray(patchBitmap.width)
        val patchRow = IntArray(patchBitmap.width)
        var changedPixels = 0
        for (y in 0 until patchBitmap.height) {
            source.getPixels(
                sourceRow, 0, patchBitmap.width,
                backgroundPatch.offset.x, backgroundPatch.offset.y + y,
                patchBitmap.width, 1,
            )
            patchBitmap.getPixels(patchRow, 0, patchBitmap.width, 0, y, patchBitmap.width, 1)
            for (x in sourceRow.indices) {
                if (sourceRow[x] != patchRow[x]) changedPixels++
            }
        }
        check(changedPixels > 0) { "WATERMARK_LOCAL_FALLBACK_NO_PIXELS_CHANGED" }

        return PythonReferencePatch(
            bitmap = rendered.bitmap,
            offset = backgroundPatch.offset,
            reports = listOf(
                "执行引擎：GPT 背景门禁失败后的局部像素档案兜底。",
                "背景恢复：$repairMode；只对像素扫描得到的目标修复区域进行模型/掩码修复。",
                "原始 GPT 失败原因：$watermarkFailureDetails",
                "局部恢复与字形渲染验收：档案字段完整；最终字形与像素审计 PASS。",
                report.toDisplayText(),
            ),
            changedPixels = changedPixels,
            verificationBounds = capture.snapshots.map { it.bounds },
            sourceArchives = emptyList(),
            engineRoute = "local_pixel_archive_$repairMode",
        )
    }

    fun replace(
        context: Context,
        source: Bitmap,
        selectedCharacters: List<ReplacementPixelCharacter>,
        referenceCharacters: List<ReplacementPixelCharacter>,
        replacements: List<String>,
        approvedImageGlyphSampleIdsByTargetId: Map<Int, List<Int>>,
        crossRowImageGlyphSampleIdsByTargetId: Map<Int, List<Int>> = emptyMap(),
        batchScan: PythonReferenceBatchScan,
    ): PythonReferencePatch {
        require(!source.isRecycled && selectedCharacters.isNotEmpty()) {
            "PYTHON_REFERENCE_INVALID_SOURCE"
        }
        require(selectedCharacters.size == replacements.size) {
            "PYTHON_REFERENCE_SELECTION_COUNT_MISMATCH"
        }
        require(
            batchScan.imageWidth == source.width &&
                batchScan.imageHeight == source.height &&
                batchScan.labels.size == source.width * source.height &&
                batchScan.componentStats.size == batchScan.componentRows * 5 &&
                batchScan.componentCenters.size == batchScan.componentRows * 2
        ) {
            "PYTHON_REFERENCE_CAPTURE_SCAN_IMAGE_SIZE_OR_ARRAY_MISMATCH"
        }
        val effectiveSelectedCharacters = selectedCharacters.map { selected ->
            batchScan.pixelCharactersByHintId[selected.id]
                ?: error(
                    "PYTHON_REFERENCE_PIXEL_GEOMETRY_MISSING_SELECTED_ID: " +
                        selected.text + "#" + selected.id
                )
        }
        val effectiveReferenceCharacters = referenceCharacters.mapNotNull { reference ->
            batchScan.pixelCharactersByHintId[reference.id]
        }
        val selectedIds = effectiveSelectedCharacters.mapTo(mutableSetOf()) { it.id }
        require(selectedIds.size == effectiveSelectedCharacters.size) {
            "PYTHON_REFERENCE_DUPLICATE_SELECTED_CHARACTER_ID"
        }

        val originalSourcePng = encodePng(source)
        val precomputedLabelBytes = intArrayLittleEndianBytes(batchScan.labels)
        val precomputedStatsBytes = intArrayLittleEndianBytes(batchScan.componentStats)
        val precomputedCenterBytes = floatArrayLittleEndianBytes(batchScan.componentCenters)
        val sourcePixels = IntArray(source.width * source.height)
        source.getPixels(sourcePixels, 0, source.width, 0, 0, source.width, source.height)
        val registeredFontModelIds = linkedSetOf<Int>()
        var pythonModule: PyObject? = null
        var fontFallbackPythonModule: PyObject? = null
        var fontFallbackScanKey: Int? = null

        try {
            prepareRuntime(context)
            val module = Python.getInstance().getModule("receipt_local_glyph_replacement")
            pythonModule = module

            fun isSingleDigit(value: String): Boolean =
                value.codePointCount(0, value.length) == 1 &&
                    Character.isDigit(value.codePointAt(0))

            fun isSingleAsciiAlphanumeric(value: String): Boolean =
                value.length == 1 && value[0].code < 128 && value[0].isLetterOrDigit()

            val plannedDigitToDigit = effectiveSelectedCharacters.indices.map { index ->
                val target = effectiveSelectedCharacters[index]
                !target.isVertical && isSingleDigit(target.text) && isSingleDigit(replacements[index])
            }
            val plannedSamples = effectiveSelectedCharacters.indices.map { index ->
                val target = effectiveSelectedCharacters[index]
                val approvedIds = if (plannedDigitToDigit[index]) {
                    approvedImageGlyphSampleIdsByTargetId[target.id]?.toSet().orEmpty()
                } else {
                    null
                }
                chooseSample(
                    target,
                    replacements[index],
                    effectiveReferenceCharacters,
                    selectedIds,
                    approvedIds,
                    batchScan,
                )
            }
            // A missing native seven follows the GPT visual path renderer.
            // Other missing digits continue to use the fitted font-library SDF.
            val plannedVectorFallback = effectiveSelectedCharacters.indices.map { index ->
                plannedDigitToDigit[index] &&
                    replacements[index] == "7" &&
                    plannedSamples[index] == null
            }
            val plannedFontFallback = effectiveSelectedCharacters.indices.map { index ->
                plannedDigitToDigit[index] &&
                    plannedSamples[index] == null &&
                    !plannedVectorFallback[index]
            }
            data class FontRowTarget(
                val index: Int,
                val projection: Float,
                val angle: Float,
                val height: Int,
                val centerX: Float,
            )
            val sortedFontRowTargets = effectiveSelectedCharacters.indices
                .filter { plannedDigitToDigit[it] }
                .map { index ->
                    val target = effectiveSelectedCharacters[index]
                    val quad = target.quadrilateral
                    val capturedGlyphLabel = batchScan.componentLabelByHintId[target.id]
                    val capturedStatsOffset = capturedGlyphLabel?.times(5)
                    val capturedPixelHeight = capturedStatsOffset?.let {
                        batchScan.componentStats.getOrNull(it + 3)
                    }
                    val capturedPixelLeft = capturedStatsOffset?.let {
                        batchScan.componentStats.getOrNull(it)
                    }
                    val capturedPixelWidth = capturedStatsOffset?.let {
                        batchScan.componentStats.getOrNull(it + 2)
                    }
                    val baselinePoint = if (quad.size == 4) {
                        Offset(
                            (quad[2].x + quad[3].x) * 0.5f,
                            (quad[2].y + quad[3].y) * 0.5f,
                        )
                    } else {
                        Offset(target.bounds.center.x.toFloat(), target.bounds.bottom.toFloat())
                    }
                    val axisDx = if (quad.size == 4) quad[1].x - quad[0].x else 1f
                    val axisDy = if (quad.size == 4) quad[1].y - quad[0].y else 0f
                    val angle = Math.toDegrees(kotlin.math.atan2(axisDy.toDouble(), axisDx.toDouble())).toFloat()
                    val length = hypot(axisDx, axisDy).coerceAtLeast(1f)
                    val normalX = -axisDy / length
                    val normalY = axisDx / length
                    FontRowTarget(
                        index = index,
                        projection = baselinePoint.x * normalX + baselinePoint.y * normalY,
                        angle = angle,
                        height = capturedPixelHeight ?: target.bounds.height,
                        centerX = if (capturedPixelLeft != null && capturedPixelWidth != null) {
                            capturedPixelLeft + capturedPixelWidth * 0.5f
                        } else {
                            pixelAnchor(target, batchScan).x
                        },
                    )
                }
                .sortedWith(
                    compareBy<FontRowTarget> { it.projection }
                        .thenBy { it.height }
                        .thenBy { it.centerX },
                )
            fun median(values: List<Float>): Float {
                val sorted = values.sorted()
                val middle = sorted.size / 2
                return if (sorted.size % 2 == 0) {
                    (sorted[middle - 1] + sorted[middle]) * 0.5f
                } else {
                    sorted[middle]
                }
            }
            val fontRowGroups = mutableListOf<MutableList<FontRowTarget>>()
            sortedFontRowTargets.forEach { target ->
                val matchingGroup = fontRowGroups.firstOrNull { group ->
                    val medianProjection = median(group.map { it.projection })
                    val medianAngle = median(group.map { it.angle })
                    val medianHeight = median(group.map { it.height.toFloat() })
                    kotlin.math.abs(target.projection - medianProjection) <= 3f &&
                        kotlin.math.abs(target.angle - medianAngle) <= 2f &&
                        kotlin.math.abs(target.height - medianHeight) <= 2
                }
                if (matchingGroup == null) {
                    fontRowGroups += mutableListOf(target)
                } else {
                    matchingGroup += target
                }
            }
            val fontRowGroupByTargetIndex = buildMap<Int, Int> {
                fontRowGroups.forEachIndexed { groupIndex, group ->
                    group.forEach { put(it.index, groupIndex) }
                }
            }
            fun fontModelCacheKey(target: ReplacementPixelCharacter, replacement: String, index: Int): String {
                val rowGroup = fontRowGroupByTargetIndex[index]
                    ?: error("PYTHON_REFERENCE_FONT_ROW_GROUP_MISSING: index=$index")
                val capturedLabel = batchScan.componentLabelByHintId[target.id]
                val capturedOffset = capturedLabel?.times(5)
                val pixelWidth = capturedOffset?.let {
                    batchScan.componentStats.getOrNull(it + 2)
                } ?: target.bounds.width
                val pixelHeight = capturedOffset?.let {
                    batchScan.componentStats.getOrNull(it + 3)
                } ?: target.bounds.height
                return replacement + ":" +
                    pixelWidth + "x" + pixelHeight +
                    ":visualRow=" + rowGroup
            }
            val modelAnchorPoints = mutableMapOf<String, MutableList<androidx.compose.ui.geometry.Offset>>()
            effectiveSelectedCharacters.indices.forEach { index ->
                if (plannedFontFallback[index]) {
                    val key = fontModelCacheKey(effectiveSelectedCharacters[index], replacements[index], index)
                    modelAnchorPoints.getOrPut(key) { mutableListOf() }.add(pixelAnchor(effectiveSelectedCharacters[index], batchScan))
                }
            }
            val fontModelAnchorByCacheKey = modelAnchorPoints.mapValues { (_, points) ->
                val ordered = points.sortedWith(
                    compareBy<androidx.compose.ui.geometry.Offset> { it.x }.thenBy { it.y },
                )
                val sumX = ordered.sumOf { it.x.toDouble() }
                val sumY = ordered.sumOf { it.y.toDouble() }
                androidx.compose.ui.geometry.Offset(
                    (sumX / ordered.size).toFloat(),
                    (sumY / ordered.size).toFloat(),
                )
            }
            val needsFontFallback = plannedFontFallback.any { it }

            val fontLibraryBytes = if (needsFontFallback) {
                context.applicationContext.assets.open("font_library_v3.npz").use { input ->
                    input.readBytes().also { bytes ->
                        check(bytes.isNotEmpty()) { "PYTHON_REFERENCE_FONT_LIBRARY_EMPTY" }
                    }
                }
            } else {
                null
            }
            val fontObservationJson = if (needsFontFallback) {
                JSONArray().apply {
                    (effectiveReferenceCharacters + effectiveSelectedCharacters).distinctBy { it.id }.forEach { region ->
                        if (region.isVertical || !isSingleAsciiAlphanumeric(region.text) ||
                            region.quadrilateral.size != 4
                        ) return@forEach
                        val capturedLabel = batchScan.componentLabelByHintId[region.id]
                        val capturedOffset = capturedLabel?.times(5)
                        val bounds = if (capturedOffset != null) {
                            IntRect(
                                batchScan.componentStats[capturedOffset],
                                batchScan.componentStats[capturedOffset + 1],
                                batchScan.componentStats[capturedOffset] +
                                    batchScan.componentStats[capturedOffset + 2],
                                batchScan.componentStats[capturedOffset + 1] +
                                    batchScan.componentStats[capturedOffset + 3],
                            )
                        } else {
                            region.bounds
                        }
                        // Selected targets still need their captured component metadata,
                        // even when their small bounds are unsuitable as font samples.
                        if ((bounds.width < 2 || bounds.height < 5) && region.id !in selectedIds) {
                            return@forEach
                        }
                        if (capturedLabel == null) return@forEach
                        val observation = JSONObject()
                            .put("id", region.id)
                            .put("text", region.text)
                            .put("x", bounds.left)
                            .put("y", bounds.top)
                            .put("w", bounds.width)
                            .put("h", bounds.height)
                        if (capturedLabel != null) {
                            observation
                                .put("pixel_label", capturedLabel)
                                .put("image_width", batchScan.imageWidth)
                                .put("image_height", batchScan.imageHeight)
                        }
                        put(observation)
                    }
                }.toString()
            } else {
                "[]"
            }
            // The font fitter excludes the replacement character itself and
            // the target-1 path excludes source 7. A selected source digit such
            // as 9 may still contribute style measurements; it is never copied.
            val excludedObservationIdsJson = "[]"
            val fontFallbackModule = if (needsFontFallback) {
                Python.getInstance().getModule("receipt_digit_font_fallback").also {
                    fontFallbackPythonModule = it
                }
            } else {
                null
            }
            if (needsFontFallback) {
                fontFallbackScanKey = checkNotNull(fontFallbackModule).callAttr(
                    "register_capture_scan",
                    precomputedLabelBytes,
                    precomputedStatsBytes,
                    precomputedCenterBytes,
                    batchScan.componentRows,
                    batchScan.imageWidth,
                    batchScan.imageHeight,
                ).toInt()
            }
            val fontSourceBytes = if (needsFontFallback) originalSourcePng else null
            val fontModelCache = mutableMapOf<String, Int>()
            val requests = JSONArray()

            effectiveSelectedCharacters.forEachIndexed { index, target ->
                val replacement = replacements[index]
                require(replacement.isNotBlank()) {
                    "PYTHON_REFERENCE_EMPTY_REPLACEMENT: target=${target.text}#${target.id}"
                }
                val digitToDigit = plannedDigitToDigit[index]
                val targetAnchor = pixelAnchor(target, batchScan)
                val targetComponentLabel = batchScan.componentLabelByHintId[target.id]
                require(targetComponentLabel != null) {
                    "PYTHON_REFERENCE_CAPTURE_SCAN_MISSING_SELECTED_GLYPH_ID: " +
                        "target=" + target.text + "#" + target.id
                }
                val sample = plannedSamples[index]
                val redrawWithoutDonor = sample == null
                val vectorPathFallback = plannedVectorFallback[index]
                require(!redrawWithoutDonor || digitToDigit) {
                    "PYTHON_REFERENCE_NO_SAFE_NATIVE_DONOR_AND_NO_DIGIT_REDRAW_PATH: " +
                        "target=${target.text}#${target.id}; replacement=$replacement"
                }

                var fontModelKey: Int? = null
                if (redrawWithoutDonor && !vectorPathFallback) {
                    val fallbackModule = checkNotNull(fontFallbackModule) {
                        "PYTHON_REFERENCE_FONT_FALLBACK_MODULE_MISSING"
                    }
                    val libraryBytes = checkNotNull(fontLibraryBytes) {
                        "PYTHON_REFERENCE_FONT_LIBRARY_MISSING"
                    }
                    val sourceBytes = checkNotNull(fontSourceBytes) {
                        "PYTHON_REFERENCE_FONT_SOURCE_MISSING"
                    }
                    val fontModelCacheKey = fontModelCacheKey(target, replacement, index)
                    val canonicalModelAnchor = fontModelAnchorByCacheKey[fontModelCacheKey] ?: targetAnchor
                    fontModelKey = fontModelCache.getOrPut(fontModelCacheKey) {
                        val modelData = fallbackModule.callAttr(
                            "build_digit_model_from_bytes",
                            if (fontFallbackScanKey != null) ByteArray(0) else sourceBytes,
                            libraryBytes,
                            fontObservationJson,
                            replacement,
                            excludedObservationIdsJson,
                            canonicalModelAnchor.x.toDouble(),
                            canonicalModelAnchor.y.toDouble(),
                            ByteArray(0),
                            ByteArray(0),
                            ByteArray(0),
                            0,
                            targetComponentLabel ?: -1,
                            fontFallbackScanKey ?: -1,
                        )
                        val registered = module.callAttr(
                            "register_batch_font_model",
                            modelData,
                        ).toInt()
                        registeredFontModelIds += registered
                        registered
                    }
                }

                val donorComponentLabel = sample?.let { batchScan.componentLabelByHintId[it.id] }
                require(sample == null || donorComponentLabel != null) {
                    "PYTHON_REFERENCE_CAPTURE_SCAN_MISSING_DONOR_GLYPH_ID: " +
                        "target=" + target.text + "#" + target.id +
                        "; donor=" + sample?.text + "#" + (sample?.id ?: -1)
                }
                val sampleAnchor = sample?.let { pixelAnchor(it, batchScan) }
                val allowCrossRowDonor = sample?.let {
                    crossRowImageGlyphSampleIdsByTargetId[target.id]?.contains(it.id) == true
                } ?: false
                val quadrilateral = JSONArray().apply {
                    target.quadrilateral.forEach { point ->
                        put(JSONArray().put(point.x.toDouble()).put(point.y.toDouble()))
                    }
                }
                requests.put(
                    JSONObject()
                        .put("target_anchor", JSONArray()
                            .put(targetAnchor.x.toDouble())
                            .put(targetAnchor.y.toDouble()))
                        .put("quadrilateral", quadrilateral)
                        .put("is_vertical", target.isVertical)
                        .put("is_digit_target", digitToDigit)
                        .put(
                            "donor_anchor",
                            if (sampleAnchor == null) {
                                JSONObject.NULL
                            } else {
                                JSONArray()
                                    .put(sampleAnchor.x.toDouble())
                                    .put(sampleAnchor.y.toDouble())
                            },
                        )
                        .put("allow_cross_row_donor", allowCrossRowDonor)
                        .put("replacement_text", replacement)
                        .put("force_redraw", redrawWithoutDonor && !vectorPathFallback)
                        .put(
                            "render_mode",
                            if (vectorPathFallback) "gpt_vector_7" else JSONObject.NULL,
                        )
                        .put("font_model_key", fontModelKey ?: JSONObject.NULL)
                        .put("target_component_label", targetComponentLabel ?: JSONObject.NULL)
                        .put("donor_component_label", donorComponentLabel ?: JSONObject.NULL),
                )
            }

            val result = module.callAttr(
                "replace_batch_from_bytes",
                originalSourcePng,
                requests.toString(),
                batchScan.thresholdBlockSize,
                11,
                2.0,
                precomputedLabelBytes,
                precomputedStatsBytes,
                precomputedCenterBytes,
                batchScan.componentRows,
            )
            val outputBytes = result.callAttr("__getitem__", "output_png")
                .toJava(ByteArray::class.java)
            val reportsJson = result.callAttr("__getitem__", "reports_json").toString()
            val batchReportJson = result.callAttr("__getitem__", "batch_report_json").toString()
            val batchReport = JSONObject(batchReportJson)
            check(batchReport.optBoolean("pass", false)) {
                "PYTHON_REFERENCE_BATCH_FINAL_AUDIT_FAILED: $batchReportJson"
            }
            check(batchReport.optInt("full_image_segmentation_passes", 0) == 1) {
                "PYTHON_REFERENCE_BATCH_DID_NOT_USE_SINGLE_FULL_IMAGE_SCAN: $batchReportJson"
            }
            check(batchReport.optInt("additional_full_image_segmentation_passes", -1) == 0) {
                "PYTHON_REFERENCE_BATCH_REPEATED_FULL_IMAGE_SCAN: $batchReportJson"
            }
            check(batchReport.optBoolean("segmentation_reused_from_capture", false)) {
                "PYTHON_REFERENCE_BATCH_DID_NOT_REUSE_PIXEL_ONLY_CAPTURE_SCAN: $batchReportJson"
            }
            check(batchReport.optInt("union_background_repair_passes", 0) == 1) {
                "PYTHON_REFERENCE_BATCH_DID_NOT_USE_SINGLE_UNION_REPAIR: $batchReportJson"
            }

            val output = BitmapFactory.decodeByteArray(outputBytes, 0, outputBytes.size)
                ?: throw IllegalStateException("PYTHON_REFERENCE_BATCH_OUTPUT_DECODE_FAILED")
            try {
                require(output.width == source.width && output.height == source.height) {
                    "PYTHON_REFERENCE_BATCH_OUTPUT_SIZE_MISMATCH: " +
                        "${output.width}x${output.height}; expected=${source.width}x${source.height}"
                }
                val outputPixels = IntArray(source.width * source.height)
                output.getPixels(outputPixels, 0, source.width, 0, 0, source.width, source.height)
                var left = source.width
                var top = source.height
                var right = -1
                var bottom = -1
                var changedPixels = 0
                for (index in sourcePixels.indices) {
                    if (sourcePixels[index] == outputPixels[index]) continue
                    val x = index % source.width
                    val y = index / source.width
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = max(right, x + 1)
                    bottom = max(bottom, y + 1)
                    changedPixels++
                }
                require(changedPixels > 0 && right > left && bottom > top) {
                    "PYTHON_REFERENCE_NO_PIXELS_CHANGED"
                }

                val parsedReports = JSONArray(reportsJson)
                require(parsedReports.length() == effectiveSelectedCharacters.size) {
                    "PYTHON_REFERENCE_BATCH_REPORT_COUNT_MISMATCH: " +
                        "reports=${parsedReports.length()}; targets=${effectiveSelectedCharacters.size}"
                }
                val reports = ArrayList<String>(parsedReports.length())
                for (index in 0 until parsedReports.length()) {
                    val reportJson = parsedReports.getString(index)
                    val report = JSONObject(reportJson)
                    val rowColor = report.optJSONObject("row_color_vote")
                        ?.optJSONArray("chosen_bgr")
                        ?: report.optJSONObject("row_color")?.optJSONArray("chosen_bgr")
                    val colorSummary = rowColor?.toString() ?: "按目标原有样式"
                    val target = effectiveSelectedCharacters[index]
                    reports += "替换 ${target.text}->${replacements[index]}；" +
                        "批量同行统一颜色=$colorSummary；Python报告=$reportJson"
                }
                if (reports.isNotEmpty()) {
                    reports[0] = "批量总审计=$batchReportJson；" + reports[0]
                }

                val patchWidth = right - left
                val patchHeight = bottom - top
                val patchPixels = IntArray(patchWidth * patchHeight)
                for (y in 0 until patchHeight) {
                    for (x in 0 until patchWidth) {
                        val sourceIndex = (top + y) * source.width + left + x
                        patchPixels[y * patchWidth + x] =
                            if (sourcePixels[sourceIndex] != outputPixels[sourceIndex]) {
                                outputPixels[sourceIndex]
                            } else {
                                android.graphics.Color.TRANSPARENT
                            }
                    }
                }
                val patch = Bitmap.createBitmap(patchWidth, patchHeight, Bitmap.Config.ARGB_8888)
                patch.setPixels(patchPixels, 0, patchWidth, 0, 0, patchWidth, patchHeight)
                return PythonReferencePatch(
                    bitmap = patch.asImageBitmap(),
                    offset = IntOffset(left, top),
                    reports = reports,
                    changedPixels = changedPixels,
                )
            } finally {
                output.recycle()
            }
        } finally {
            fontFallbackScanKey?.let { scanKey ->
                runCatching {
                    fontFallbackPythonModule?.callAttr("release_capture_scan", scanKey)
                }
            }
            if (registeredFontModelIds.isNotEmpty()) {
                runCatching {
                    pythonModule?.callAttr(
                        "release_batch_font_models",
                        JSONArray().apply {
                            registeredFontModelIds.forEach { put(it) }
                        }.toString(),
                    )
                }
            }
        }
    }
}
