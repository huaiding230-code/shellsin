/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
)

internal object PythonReferenceReplacement {
    private data class Candidate(
        val region: OcrCharacterRegion,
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

    private fun center(region: OcrCharacterRegion): Offset = Offset(
        region.quadrilateral.sumOf { it.x.toDouble() }.toFloat() / region.quadrilateral.size,
        region.quadrilateral.sumOf { it.y.toDouble() }.toFloat() / region.quadrilateral.size,
    )

    private fun advanceAxis(region: OcrCharacterRegion): Offset {
        val start = region.quadrilateral[0]
        val end = if (region.isVertical) region.quadrilateral[3] else region.quadrilateral[1]
        val dx = end.x - start.x
        val dy = end.y - start.y
        val length = hypot(dx, dy)
        require(length.isFinite() && length >= 1f) {
            "PYTHON_REFERENCE_INVALID_OCR_DIRECTION: character=${region.text}; id=${region.id}"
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
        target: OcrCharacterRegion,
        donor: OcrCharacterRegion,
        scan: PythonReferenceBatchScan,
    ): Boolean {
        val targetLabel = scan.componentLabelByOcrId[target.id] ?: return false
        val donorLabel = scan.componentLabelByOcrId[donor.id] ?: return false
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
        target: OcrCharacterRegion,
        replacement: String,
        references: List<OcrCharacterRegion>,
        selectedIds: Set<Int>,
        approvedSampleIds: Set<Int>?,
        batchScan: PythonReferenceBatchScan?,
    ): OcrCharacterRegion? {
        if (approvedSampleIds != null && approvedSampleIds.isEmpty()) return null
        val targetCenter = center(target)
        val axis = advanceAxis(target)
        val cross = Offset(-axis.y, axis.x)
        val sameRowTolerance = max(4f, target.bounds.height * 0.12f)
        val candidates = references.asSequence()
            .filter {
                it.id !in selectedIds && it.id != target.id && it.text == replacement &&
                    it.isVertical == target.isVertical && it.quadrilateral.size == 4
            }
            .map { candidate ->
                val point = center(candidate)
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
                approved && (
                    batchScan == null ||
                        nativeDonorFitsTargetWithoutNeighbourOverlap(target, candidate.region, batchScan)
                    )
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

    fun replace(
        context: Context,
        source: Bitmap,
        selectedCharacters: List<OcrCharacterRegion>,
        referenceCharacters: List<OcrCharacterRegion>,
        replacements: List<String>,
        approvedImageGlyphSampleIdsByTargetId: Map<Int, List<Int>>,
        crossRowImageGlyphSampleIdsByTargetId: Map<Int, List<Int>> = emptyMap(),
        batchScan: PythonReferenceBatchScan? = null,
    ): PythonReferencePatch {
        require(!source.isRecycled && selectedCharacters.isNotEmpty()) {
            "PYTHON_REFERENCE_INVALID_SOURCE"
        }
        require(selectedCharacters.size == replacements.size) {
            "PYTHON_REFERENCE_SELECTION_COUNT_MISMATCH"
        }
        val selectedIds = selectedCharacters.mapTo(mutableSetOf()) { it.id }
        require(selectedIds.size == selectedCharacters.size) {
            "PYTHON_REFERENCE_DUPLICATE_SELECTED_CHARACTER_ID"
        }

        val originalSourcePng = encodePng(source)
        if (batchScan != null) {
            require(
                batchScan.imageWidth == source.width &&
                    batchScan.imageHeight == source.height &&
                    batchScan.labels.size == source.width * source.height &&
                    batchScan.componentStats.size == batchScan.componentRows * 5 &&
                    batchScan.componentCenters.size == batchScan.componentRows * 2
            ) {
                "PYTHON_REFERENCE_CAPTURE_SCAN_IMAGE_SIZE_OR_ARRAY_MISMATCH"
            }
        }
        val precomputedLabelBytes = batchScan?.let { intArrayLittleEndianBytes(it.labels) } ?: ByteArray(0)
        val precomputedStatsBytes = batchScan?.let { intArrayLittleEndianBytes(it.componentStats) } ?: ByteArray(0)
        val precomputedCenterBytes = batchScan?.let { floatArrayLittleEndianBytes(it.componentCenters) } ?: ByteArray(0)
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

            val plannedDigitToDigit = selectedCharacters.indices.map { index ->
                val target = selectedCharacters[index]
                !target.isVertical && isSingleDigit(target.text) && isSingleDigit(replacements[index])
            }
            val plannedSamples = selectedCharacters.indices.map { index ->
                val target = selectedCharacters[index]
                val approvedIds = if (plannedDigitToDigit[index]) {
                    approvedImageGlyphSampleIdsByTargetId[target.id]?.toSet().orEmpty()
                } else {
                    null
                }
                chooseSample(
                    target,
                    replacements[index],
                    referenceCharacters,
                    selectedIds,
                    approvedIds,
                    batchScan,
                )
            }
            val plannedFontFallback = selectedCharacters.indices.map { index ->
                plannedDigitToDigit[index] && plannedSamples[index] == null
            }
            data class FontRowTarget(
                val index: Int,
                val projection: Float,
                val angle: Float,
                val height: Int,
                val centerX: Float,
            )
            val sortedFontRowTargets = selectedCharacters.indices
                .filter { plannedDigitToDigit[it] }
                .map { index ->
                    val target = selectedCharacters[index]
                    val quad = target.quadrilateral
                    val capturedGlyphLabel = batchScan?.componentLabelByOcrId?.get(target.id)
                    val capturedStatsOffset = capturedGlyphLabel?.times(5)
                    val capturedPixelHeight = capturedStatsOffset?.let {
                        batchScan?.componentStats?.get(it + 3)
                    }
                    val capturedPixelLeft = capturedStatsOffset?.let {
                        batchScan?.componentStats?.get(it)
                    }
                    val capturedPixelWidth = capturedStatsOffset?.let {
                        batchScan?.componentStats?.get(it + 2)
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
                            center(target).x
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
            fun fontModelCacheKey(target: OcrCharacterRegion, replacement: String, index: Int): String {
                val rowGroup = fontRowGroupByTargetIndex[index]
                    ?: error("PYTHON_REFERENCE_FONT_ROW_GROUP_MISSING: index=$index")
                val capturedLabel = batchScan?.componentLabelByOcrId?.get(target.id)
                val capturedOffset = capturedLabel?.times(5)
                val pixelWidth = capturedOffset?.let {
                    batchScan?.componentStats?.get(it + 2)
                } ?: target.bounds.width
                val pixelHeight = capturedOffset?.let {
                    batchScan?.componentStats?.get(it + 3)
                } ?: target.bounds.height
                return replacement + ":" +
                    pixelWidth + "x" + pixelHeight +
                    ":visualRow=" + rowGroup
            }
            val modelAnchorPoints = mutableMapOf<String, MutableList<androidx.compose.ui.geometry.Offset>>()
            selectedCharacters.indices.forEach { index ->
                if (plannedFontFallback[index]) {
                    val key = fontModelCacheKey(selectedCharacters[index], replacements[index], index)
                    modelAnchorPoints.getOrPut(key) { mutableListOf() }.add(center(selectedCharacters[index]))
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
                context.applicationContext.assets.open("font_library_v2.npz").use { input ->
                    input.readBytes().also { bytes ->
                        check(bytes.isNotEmpty()) { "PYTHON_REFERENCE_FONT_LIBRARY_EMPTY" }
                    }
                }
            } else {
                null
            }
            val fontObservationJson = if (needsFontFallback) {
                JSONArray().apply {
                    (referenceCharacters + selectedCharacters).distinctBy { it.id }.forEach { region ->
                        if (region.isVertical || !isSingleDigit(region.text) ||
                            region.quadrilateral.size != 4
                        ) return@forEach
                        val capturedLabel = batchScan?.componentLabelByOcrId?.get(region.id)
                        val capturedOffset = capturedLabel?.times(5)
                        val bounds = if (capturedOffset != null && batchScan != null) {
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
                        if (batchScan != null && capturedLabel == null) return@forEach
                        val observation = JSONObject()
                            .put("id", region.id)
                            .put("text", region.text)
                            .put("x", bounds.left)
                            .put("y", bounds.top)
                            .put("w", bounds.width)
                            .put("h", bounds.height)
                        if (batchScan != null && capturedLabel != null) {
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
            val excludedObservationIdsJson = JSONArray().apply {
                selectedIds.sorted().forEach { put(it) }
            }.toString()
            val fontFallbackModule = if (needsFontFallback) {
                Python.getInstance().getModule("receipt_digit_font_fallback").also {
                    fontFallbackPythonModule = it
                }
            } else {
                null
            }
            if (needsFontFallback && batchScan != null) {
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

            selectedCharacters.forEachIndexed { index, target ->
                val replacement = replacements[index]
                require(replacement.isNotBlank()) {
                    "PYTHON_REFERENCE_EMPTY_REPLACEMENT: target=${target.text}#${target.id}"
                }
                val digitToDigit = plannedDigitToDigit[index]
                val targetAnchor = center(target)
                val targetComponentLabel = batchScan?.componentLabelByOcrId?.get(target.id)
                require(batchScan == null || targetComponentLabel != null) {
                    "PYTHON_REFERENCE_CAPTURE_SCAN_MISSING_SELECTED_GLYPH_ID: " +
                        "target=" + target.text + "#" + target.id
                }
                val sample = plannedSamples[index]
                val redrawWithoutDonor = sample == null
                require(!redrawWithoutDonor || digitToDigit) {
                    "PYTHON_REFERENCE_NO_SAFE_NATIVE_DONOR_AND_NO_DIGIT_FONT_FALLBACK: " +
                        "target=${target.text}#${target.id}; replacement=$replacement"
                }

                var fontModelKey: Int? = null
                if (redrawWithoutDonor) {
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
                            if (batchScan == null) precomputedLabelBytes else ByteArray(0),
                            if (batchScan == null) precomputedStatsBytes else ByteArray(0),
                            if (batchScan == null) precomputedCenterBytes else ByteArray(0),
                            if (batchScan == null) batchScan?.componentRows ?: 0 else 0,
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

                val donorComponentLabel = sample?.let { batchScan?.componentLabelByOcrId?.get(it.id) }
                require(batchScan == null || sample == null || donorComponentLabel != null) {
                    "PYTHON_REFERENCE_CAPTURE_SCAN_MISSING_DONOR_GLYPH_ID: " +
                        "target=" + target.text + "#" + target.id +
                        "; donor=" + sample?.text + "#" + (sample?.id ?: -1)
                }
                val sampleAnchor = sample?.let(::center)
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
                        .put("force_redraw", redrawWithoutDonor)
                        .put("font_model_key", fontModelKey ?: JSONObject.NULL)
                        .put("target_component_label", targetComponentLabel ?: JSONObject.NULL)
                        .put("donor_component_label", donorComponentLabel ?: JSONObject.NULL),
                )
            }

            val result = module.callAttr(
                "replace_batch_from_bytes",
                originalSourcePng,
                requests.toString(),
                batchScan?.thresholdBlockSize ?: 25,
                11,
                2.0,
                precomputedLabelBytes,
                precomputedStatsBytes,
                precomputedCenterBytes,
                batchScan?.componentRows ?: 0,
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
            if (batchScan != null) {
                check(batchReport.optBoolean("segmentation_reused_from_capture", false)) {
                    "PYTHON_REFERENCE_BATCH_DID_NOT_REUSE_ARCHIVE_CAPTURE_SCAN: $batchReportJson"
                }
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
                require(parsedReports.length() == selectedCharacters.size) {
                    "PYTHON_REFERENCE_BATCH_REPORT_COUNT_MISMATCH: " +
                        "reports=${parsedReports.length()}; targets=${selectedCharacters.size}"
                }
                val reports = ArrayList<String>(parsedReports.length())
                for (index in 0 until parsedReports.length()) {
                    val reportJson = parsedReports.getString(index)
                    val report = JSONObject(reportJson)
                    val rowColor = report.optJSONObject("row_color_vote")
                        ?.optJSONArray("chosen_bgr")
                        ?: report.optJSONObject("row_color")?.optJSONArray("chosen_bgr")
                    val colorSummary = rowColor?.toString() ?: "按目标原有样式"
                    val target = selectedCharacters[index]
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
