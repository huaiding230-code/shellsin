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
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.ByteArrayOutputStream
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

    private fun chooseSample(
        target: OcrCharacterRegion,
        replacement: String,
        references: List<OcrCharacterRegion>,
        selectedIds: Set<Int>,
        approvedSampleIds: Set<Int>?,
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
                if (approvedSampleIds != null) {
                    candidate.region.id in approvedSampleIds
                } else {
                    candidate.crossDistance <= sameRowTolerance
                }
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
        val sourcePixels = IntArray(source.width * source.height)
        source.getPixels(sourcePixels, 0, source.width, 0, 0, source.width, source.height)
        val mergedPixels = sourcePixels.copyOf()
        val claimedChangePixels = BooleanArray(sourcePixels.size)
        val originalSourcePng = encodePng(source)
        var current = source.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw IllegalStateException("PYTHON_REFERENCE_SOURCE_COPY_FAILED")
        val reports = ArrayList<String>(selectedCharacters.size)

        try {
            prepareRuntime(context)
            val module = Python.getInstance().getModule("receipt_local_glyph_replacement")
            fun isSingleDigit(value: String): Boolean =
                value.codePointCount(0, value.length) == 1 &&
                    Character.isDigit(value.codePointAt(0))

            val digitOnlyBatch = selectedCharacters.size > 1 &&
                selectedCharacters.indices.all { index ->
                    !selectedCharacters[index].isVertical &&
                        isSingleDigit(selectedCharacters[index].text) &&
                        isSingleDigit(replacements[index])
                }
            val batchRowColors = if (digitOnlyBatch) {
                val anchors = JSONArray().apply {
                    selectedCharacters.forEach { target ->
                        val point = center(target)
                        put(JSONObject().put("x", point.x.toDouble()).put("y", point.y.toDouble()))
                    }
                }.toString()
                val colorsJson = module.callAttr(
                    "choose_batch_row_colors_from_bytes",
                    originalSourcePng,
                    anchors,
                    25,
                    11,
                    8.0,
                ).toString()
                JSONArray(colorsJson)
            } else {
                null
            }
            require(batchRowColors == null || batchRowColors.length() == selectedCharacters.size) {
                "PYTHON_REFERENCE_BATCH_ROW_COLOR_COUNT_MISMATCH"
            }
            val needsFontFallback = selectedCharacters.indices.any { index ->
                val target = selectedCharacters[index]
                val replacementText = replacements[index]
                val digitToDigit = !target.isVertical &&
                    isSingleDigit(target.text) && isSingleDigit(replacementText)
                if (!digitToDigit) {
                    false
                } else {
                    val approvedIds = approvedImageGlyphSampleIdsByTargetId[target.id]
                        ?.toSet().orEmpty()
                    chooseSample(
                        target,
                        replacementText,
                        referenceCharacters,
                        selectedIds,
                        approvedIds,
                    ) == null
                }
            }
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
                    referenceCharacters.forEach { region ->
                        if (region.isVertical || !isSingleDigit(region.text) ||
                            region.quadrilateral.size != 4
                        ) return@forEach
                        val bounds = region.bounds
                        if (bounds.width < 2 || bounds.height < 5) return@forEach
                        put(
                            JSONObject()
                                .put("id", region.id)
                                .put("text", region.text)
                                .put("x", bounds.left)
                                .put("y", bounds.top)
                                .put("w", bounds.width)
                                .put("h", bounds.height),
                        )
                    }
                }.toString()
            } else {
                "[]"
            }
            val excludedObservationIdsJson = JSONArray().apply {
                selectedIds.sorted().forEach { put(it) }
            }.toString()
            val fontFallbackModule = if (needsFontFallback) {
                Python.getInstance().getModule("receipt_digit_font_fallback")
            } else {
                null
            }
            val fontSourceBytes = if (needsFontFallback) encodePng(source) else null
            val fontModelCache = mutableMapOf<String, PyObject>()
            selectedCharacters.forEachIndexed { index, target ->
                val replacement = replacements[index]
                require(replacement.isNotBlank()) { "PYTHON_REFERENCE_EMPTY_REPLACEMENT" }
                val digitToDigit = !target.isVertical &&
                    isSingleDigit(target.text) && isSingleDigit(replacement)
                val approvedSampleIds = if (digitToDigit) {
                    approvedImageGlyphSampleIdsByTargetId[target.id]?.toSet().orEmpty()
                } else {
                    null
                }
                val targetAnchor = center(target)
                val sample = chooseSample(
                    target,
                    replacement,
                    referenceCharacters,
                    selectedIds,
                    approvedSampleIds,
                )
                val redrawWithoutDonor = sample == null
                require(!redrawWithoutDonor || digitToDigit) {
                    "PYTHON_REFERENCE_NO_SAFE_NATIVE_DONOR_AND_NO_DIGIT_FONT_FALLBACK: " +
                        "target=${target.text}#${target.id}; replacement=$replacement"
                }
                val fontModelData: PyObject? = if (redrawWithoutDonor) {
                    val fallbackModule = checkNotNull(fontFallbackModule) {
                        "PYTHON_REFERENCE_FONT_FALLBACK_MODULE_MISSING"
                    }
                    val libraryBytes = checkNotNull(fontLibraryBytes) {
                        "PYTHON_REFERENCE_FONT_LIBRARY_MISSING"
                    }
                    val sourceBytes = checkNotNull(fontSourceBytes) {
                        "PYTHON_REFERENCE_FONT_SOURCE_MISSING"
                    }
                    val fontModelCacheKey = replacement + ":" +
                        target.bounds.width + "x" + target.bounds.height
                    fontModelCache.getOrPut(fontModelCacheKey) {
                        fallbackModule.callAttr(
                            "build_digit_model_from_bytes",
                            sourceBytes,
                            libraryBytes,
                            fontObservationJson,
                            replacement,
                            excludedObservationIdsJson,
                            targetAnchor.x.toDouble(),
                            targetAnchor.y.toDouble(),
                        )
                    }
                } else {
                    null
                }
                val sampleAnchor = sample?.let(::center) ?: targetAnchor
                val allowCrossRowDonor = sample?.let {
                    crossRowImageGlyphSampleIdsByTargetId[target.id]?.contains(it.id) == true
                } ?: false
                val result = module.callAttr(
                    "replace_from_bytes",
                    originalSourcePng,
                    targetAnchor.x.toDouble(),
                    targetAnchor.y.toDouble(),
                    sampleAnchor.x.toDouble(),
                    sampleAnchor.y.toDouble(),
                    25,
                    11,
                    2.0,
                    allowCrossRowDonor,
                    replacement,
                    redrawWithoutDonor,
                    fontModelData,
                    batchRowColors?.getJSONObject(index)?.getJSONArray("color_bgr")?.toString(),
                )
                val outputBytes = result.callAttr("__getitem__", "output_png")
                    .toJava(ByteArray::class.java)
                val reportJson = result.callAttr("__getitem__", "report_json").toString()
                val next = BitmapFactory.decodeByteArray(outputBytes, 0, outputBytes.size)
                    ?: throw IllegalStateException(
                        "PYTHON_REFERENCE_OUTPUT_DECODE_FAILED: ${target.text}->${replacement}"
                    )
                try {
                    require(next.width == source.width && next.height == source.height) {
                        "PYTHON_REFERENCE_OUTPUT_SIZE_MISMATCH: ${next.width}x${next.height}; " +
                            "expected=${source.width}x${source.height}"
                    }
                    val nextPixels = IntArray(source.width * source.height)
                    next.getPixels(nextPixels, 0, source.width, 0, 0, source.width, source.height)
                    var targetChangedPixels = 0
                    for (pixelIndex in sourcePixels.indices) {
                        if (nextPixels[pixelIndex] == sourcePixels[pixelIndex]) continue
                        if (claimedChangePixels[pixelIndex]) {
                            check(mergedPixels[pixelIndex] == nextPixels[pixelIndex]) {
                                "PYTHON_REFERENCE_MULTI_TARGET_PIXEL_CONFLICT: " +
                                    "target=${target.text}#${target.id}; pixelIndex=$pixelIndex"
                            }
                        } else {
                            claimedChangePixels[pixelIndex] = true
                            mergedPixels[pixelIndex] = nextPixels[pixelIndex]
                        }
                        targetChangedPixels++
                    }
                    check(targetChangedPixels > 0) {
                        "PYTHON_REFERENCE_TARGET_PATCH_CHANGED_NO_PIXELS: " +
                            "target=${target.text}#${target.id}; replacement=$replacement"
                    }
                } finally {
                    if (!next.isRecycled) next.recycle()
                }
                val approvedSampleSummary = approvedSampleIds
                    ?.sorted()
                    ?.joinToString(",")
                    ?: "非数字OCR同行候选"
                val renderMode = if (redrawWithoutDonor) "文档字形 SDF / 多字体库拟合重绘" else "真实像素供体复制"
                val sharedColorSummary = batchRowColors?.getJSONObject(index)
                    ?.getJSONArray("color_bgr")?.toString()
                    ?: "单字原有同行投票"
                reports += "替换 ${target.text}->${replacement}；绘制方式=$renderMode；目标锚点=(${targetAnchor.x},${targetAnchor.y})；" +
                    "样本锚点=(${sampleAnchor.x},${sampleAnchor.y})；像素扫描批准样本ID=$approvedSampleSummary；跨行供体=$allowCrossRowDonor；" +
                    "批量同行统一颜色=$sharedColorSummary；Python报告=$reportJson"
            }

            current.setPixels(mergedPixels, 0, source.width, 0, 0, source.width, source.height)
            val outputPixels = IntArray(source.width * source.height)
            current.getPixels(outputPixels, 0, current.width, 0, 0, current.width, current.height)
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

            val patchWidth = right - left
            val patchHeight = bottom - top
            val patchPixels = IntArray(patchWidth * patchHeight)
            for (y in 0 until patchHeight) {
                for (x in 0 until patchWidth) {
                    val sourceIndex = (top + y) * source.width + left + x
                    patchPixels[y * patchWidth + x] =
                        if (sourcePixels[sourceIndex] != outputPixels[sourceIndex]) outputPixels[sourceIndex]
                        else android.graphics.Color.TRANSPARENT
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
            if (!current.isRecycled) current.recycle()
        }
    }
}
