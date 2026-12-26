/*
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Kotlin port of receipt_local_glyph_replacement.py's source-pixel scanner.
 *
 * The foreground mask and component pixels are produced once from the original
 * full-resolution image. OCR quadrilaterals are anchors only: they never define
 * a glyph crop or manufacture a character mask.
 */
internal data class PythonReferencePixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val labelsByGlyphIndex: Map<Int, OcrCharacterRegion>,
    val componentCount: Int,
    val validLabelCount: Int,
    val matchedLabelCount: Int,
    val ambiguousLabelCount: Int,
    val lineCount: Int,
)

private data class PythonReferenceComponent(
    val label: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val area: Int,
    val centerX: Float,
    val centerY: Float,
    val sourceIndices: IntArray,
)

private data class PythonReferenceLine(
    val id: Int,
    val vertical: Boolean,
    val angle: Float,
    var baseline: Float,
    var samples: Int,
)

private data class PythonReferenceGlyphDraft(
    val component: PythonReferenceComponent,
    val cell: GlyphSampleCell,
    val matchedLabel: OcrCharacterRegion?,
    val inkStart: Float,
    val inkEnd: Float,
    val centerCross: Float,
    val baselineCross: Float,
    val angle: Float,
    val isVertical: Boolean,
    var lineId: Int = -1,
)

private fun pythonAnchorCenter(points: List<Offset>): Offset = Offset(
    points.sumOf { it.x.toDouble() }.toFloat() / points.size,
    points.sumOf { it.y.toDouble() }.toFloat() / points.size,
)

private fun pythonAdvanceAxis(label: OcrCharacterRegion?): Offset {
    if (label == null || label.quadrilateral.size != 4) return Offset(1f, 0f)
    val points = label.quadrilateral
    val start = points[0]
    val end = if (label.isVertical) points[3] else points[1]
    val dx = end.x - start.x
    val dy = end.y - start.y
    val length = hypot(dx, dy)
    if (!length.isFinite() || length < 1f) {
        return if (label.isVertical) Offset(0f, 1f) else Offset(1f, 0f)
    }
    return Offset(dx / length, dy / length)
}

private fun pythonProjection(point: Offset, axis: Offset): Float =
    point.x * axis.x + point.y * axis.y

private fun pythonAngleDistance(first: Float, second: Float): Float {
    var difference = abs(first - second) % (Math.PI.toFloat() * 2f)
    if (difference > Math.PI) difference = Math.PI.toFloat() * 2f - difference
    return min(difference, abs(Math.PI.toFloat() - difference))
}

/**
 * Performs the Python reference's full-image Adaptive Gaussian threshold and
 * 8-connected component labelling. OCR labels only provide approximate anchors.
 */
internal fun scanPythonReferenceGlyphs(
    source: Bitmap,
    ocrCharacters: List<OcrCharacterRegion>,
    diagnostics: MutableList<String>,
    diagnosticOcrIds: Set<Int> = emptySet(),
): PythonReferencePixelScan {
    val width = source.width
    val height = source.height
    val pixelCountLong = width.toLong() * height
    require(width >= 3 && height >= 3 && pixelCountLong in 1..Int.MAX_VALUE.toLong()) {
        "PYTHON_SCAN_INVALID_IMAGE_SIZE: ${width}x${height}"
    }

    try {
        System.loadLibrary("opencv_java4")
    } catch (failure: Throwable) {
        throw IllegalStateException(
            "PYTHON_SCAN_OPENCV_LOAD_FAILED: ${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    }

    val rgba = Mat()
    val gray = Mat()
    val foreground = Mat()
    val labels = Mat()
    val stats = Mat()
    val centroids = Mat()

    try {
        Utils.bitmapToMat(source, rgba)
        when (rgba.channels()) {
            4 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            3 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY)
            else -> error("PYTHON_SCAN_UNSUPPORTED_CHANNELS: ${rgba.channels()}")
        }

        // Python reference defaults: adaptiveThreshold(blockSize=25, C=11).
        // Smaller images use the largest legal odd block without changing the
        // reference parameters for normal-sized photographs.
        val blockSize = if (min(width, height) >= 25) {
            25
        } else {
            (min(width, height) - 1).coerceAtLeast(3)
        }
        check(blockSize >= 3 && blockSize % 2 == 1) {
            "PYTHON_SCAN_INVALID_ADAPTIVE_BLOCK: $blockSize"
        }
        Imgproc.adaptiveThreshold(
            gray,
            foreground,
            255.0,
            Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
            Imgproc.THRESH_BINARY_INV,
            blockSize,
            11.0,
        )
        val foregroundPixels = org.opencv.core.Core.countNonZero(foreground)
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.IMAGE_ANALYSIS,
            TextReplacementStageState.PASS,
            "原图 ${width}x${height}px；RGBA 转灰度",
            "全分辨率灰度图 ${width}x${height}px",
        )
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.FOREGROUND_EXTRACTION,
            if (foregroundPixels > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "Adaptive Gaussian；blockSize=$blockSize；C=11；THRESH_BINARY_INV",
            "前景像素 $foregroundPixels/$pixelCountLong",
        )
        diagnostics += "Python 参考前景提取：整图 Adaptive Gaussian；blockSize=$blockSize；C=11；前景像素=$foregroundPixels。"
        check(foregroundPixels > 0) { "PYTHON_SCAN_EMPTY_FOREGROUND" }

        Imgproc.connectedComponentsWithStats(
            foreground,
            labels,
            stats,
            centroids,
            8,
            CvType.CV_32S,
        )
        val componentCount = (stats.rows() - 1).coerceAtLeast(0)
        val labelPixels = IntArray(pixelCountLong.toInt())
        check(labels.get(0, 0, labelPixels) > 0) {
            "PYTHON_SCAN_COMPONENT_LABEL_READ_FAILED"
        }

        val components = ArrayList<PythonReferenceComponent>(componentCount)
        val statValues = IntArray(5)
        val centerValues = DoubleArray(2)
        var rejectedSmallComponents = 0
        var rejectedStats = 0
        for (componentLabel in 1 until stats.rows()) {
            if (stats.get(componentLabel, 0, statValues) <= 0) {
                rejectedStats++
                continue
            }
            val left = statValues[Imgproc.CC_STAT_LEFT]
            val top = statValues[Imgproc.CC_STAT_TOP]
            val componentWidth = statValues[Imgproc.CC_STAT_WIDTH]
            val componentHeight = statValues[Imgproc.CC_STAT_HEIGHT]
            val area = statValues[Imgproc.CC_STAT_AREA]
            // Same eligibility rule as component_near() in the Python reference.
            if (area < 3 || componentWidth < 2 || componentHeight < 3) {
                rejectedSmallComponents++
                continue
            }
            if (centroids.get(componentLabel, 0, centerValues) < 2 ||
                !centerValues[0].isFinite() || !centerValues[1].isFinite()
            ) {
                rejectedStats++
                continue
            }

            val sourceIndices = IntArray(area)
            var copied = 0
            for (y in top until top + componentHeight) {
                val rowOffset = y * width
                for (x in left until left + componentWidth) {
                    val index = rowOffset + x
                    if (labelPixels[index] == componentLabel) {
                        if (copied < sourceIndices.size) sourceIndices[copied++] = index
                    }
                }
            }
            if (copied != area) {
                throw IllegalStateException(
                    "PYTHON_SCAN_COMPONENT_PIXEL_COUNT_MISMATCH: label=$componentLabel; stats=$area; copied=$copied",
                )
            }
            components += PythonReferenceComponent(
                label = componentLabel,
                left = left,
                top = top,
                width = componentWidth,
                height = componentHeight,
                area = area,
                centerX = centerValues[0].toFloat(),
                centerY = centerValues[1].toFloat(),
                sourceIndices = sourceIndices,
            )
        }
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CONNECTED_COMPONENTS,
            if (components.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "Adaptive Gaussian 原始掩码；8 邻域 connectedComponentsWithStats",
            "原始连通域=$componentCount；满足字形最小条件=${components.size}",
            "小组件排除=$rejectedSmallComponents；统计读取异常=$rejectedStats",
        )
        diagnostics += "Python 参考连通域：8 邻域=$componentCount；可定位组件=${components.size}；小组件排除=$rejectedSmallComponents。"
        check(components.isNotEmpty()) { "PYTHON_SCAN_NO_ELIGIBLE_COMPONENTS" }

        val validLabels = ocrCharacters.filter {
            it.quadrilateral.size == 4 && it.text.isNotBlank()
        }.distinctBy { it.id }
        val provisionalMatches = LinkedHashMap<Int, PythonReferenceComponent>()
        val ambiguousLabels = mutableSetOf<Int>()
        val missingLabels = mutableSetOf<Int>()
        val matchDiagnostics = ArrayList<String>()

        for (ocr in validLabels) {
            val anchor = pythonAnchorCenter(ocr.quadrilateral)
            val labelHeight = (
                ocr.quadrilateral.maxOf { it.y } - ocr.quadrilateral.minOf { it.y }
            ).coerceAtLeast(1f)
            // Exact Python reference default: anchor_radius=8.0px.
            val anchorRadius = 8f
            val candidates = components.mapNotNull { component ->
                val distance = hypot(component.centerX - anchor.x, component.centerY - anchor.y)
                if (distance <= anchorRadius) component to distance else null
            }.sortedBy { it.second }

            val best = candidates.firstOrNull()
            if (best == null) {
                missingLabels += ocr.id
                continue
            }
            val second = candidates.getOrNull(1)
            if (second != null && second.second - best.second < 0.25f) {
                ambiguousLabels += ocr.id
                continue
            }
            provisionalMatches[ocr.id] = best.first
        }

        // A connected component can belong to only one OCR grapheme. If two OCR
        // anchors resolve to the same component, neither label may claim the full glyph.
        val duplicateComponentLabels = provisionalMatches.entries
            .groupBy { it.value.label }
            .values
            .filter { it.size > 1 }
            .flatten()
            .mapTo(mutableSetOf()) { it.key }
        duplicateComponentLabels.forEach { id ->
            provisionalMatches.remove(id)
            ambiguousLabels += id
        }
        val matchedByComponent = provisionalMatches.entries.associate {
            entry -> entry.value.label to validLabels.first { label -> label.id == entry.key }
        }
        // Keep only the selected character's association details. Logging every
        // matched OCR component creates hundreds of lines without helping diagnose
        // a one-character replacement.
        validLabels.asSequence()
            .filter { it.id in diagnosticOcrIds }
            .forEach { ocr ->
                val component = provisionalMatches[ocr.id]
                when {
                    ocr.id in missingLabels -> {
                        matchDiagnostics += "所选 OCR ${ocr.text}#${ocr.id}：8px 锚点半径内未命中真实连通域。"
                    }
                    ocr.id in ambiguousLabels -> {
                        matchDiagnostics += "所选 OCR ${ocr.text}#${ocr.id}：锚点歧义或连通域重复归属，已拒绝关联。"
                    }
                    component != null -> {
                        val anchor = pythonAnchorCenter(ocr.quadrilateral)
                        val distance = hypot(component.centerX - anchor.x, component.centerY - anchor.y)
                        matchDiagnostics += "所选 OCR ${ocr.text}#${ocr.id} -> CC#${component.label}；bbox=(${component.left},${component.top},${component.width},${component.height})；面积=${component.area}；中心=(${component.centerX},${component.centerY})；锚点距离=$distance。"
                    }
                }
            }
        diagnostics += matchDiagnostics
        diagnostics += "Python 锚点关联：有效 OCR 标签=${validLabels.size}；直接匹配=${provisionalMatches.size}；未命中=${missingLabels.size}；歧义/重复=${ambiguousLabels.size}。"

        val lineDirections = validLabels.associate { it.id to pythonAdvanceAxis(it) }
        fun orientationFor(component: PythonReferenceComponent): OcrCharacterRegion? {
            val direct = matchedByComponent[component.label]
            if (direct != null) return direct
            return validLabels.asSequence()
                .map { label ->
                    val anchor = pythonAnchorCenter(label.quadrilateral)
                    label to hypot(component.centerX - anchor.x, component.centerY - anchor.y)
                }
                .filter { (label, distance) ->
                    val labelHeight = (
                        label.quadrilateral.maxOf { it.y } - label.quadrilateral.minOf { it.y }
                    ).coerceAtLeast(1f)
                    distance <= max(16f, labelHeight * 1.5f)
                }
                .minByOrNull { it.second }
                ?.first
        }

        val drafts = components.map { component ->
            val orientationLabel = orientationFor(component)
            val advanceAxis = orientationLabel?.let { lineDirections[it.id] } ?: Offset(1f, 0f)
            val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
            val isVertical = orientationLabel?.isVertical == true

            val coreCorners = listOf(
                Offset(component.left.toFloat(), component.top.toFloat()),
                Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                Offset((component.left + component.width).toFloat(), (component.top + component.height).toFloat()),
                Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
            )
            val paddedLeft = (component.left - 1).coerceAtLeast(0)
            val paddedTop = (component.top - 1).coerceAtLeast(0)
            val paddedRight = (component.left + component.width + 1).coerceAtMost(width)
            val paddedBottom = (component.top + component.height + 1).coerceAtMost(height)
            val paddedCorners = listOf(
                Offset(paddedLeft.toFloat(), paddedTop.toFloat()),
                Offset(paddedRight.toFloat(), paddedTop.toFloat()),
                Offset(paddedRight.toFloat(), paddedBottom.toFloat()),
                Offset(paddedLeft.toFloat(), paddedBottom.toFloat()),
            )
            val coreAlong = coreCorners.map { pythonProjection(it, advanceAxis) }
            val coreCross = coreCorners.map { pythonProjection(it, crossAxis) }
            val paddedAlong = paddedCorners.map { pythonProjection(it, advanceAxis) }
            val paddedCross = paddedCorners.map { pythonProjection(it, crossAxis) }

            val cell = GlyphSampleCell(
                cropBounds = IntRect(paddedLeft, paddedTop, paddedRight, paddedBottom),
                advanceAxis = advanceAxis,
                crossAxis = crossAxis,
                minAdvance = paddedAlong.minOrNull() ?: coreAlong.minOrNull()!!,
                maxAdvance = paddedAlong.maxOrNull() ?: coreAlong.maxOrNull()!!,
                minCross = paddedCross.minOrNull() ?: coreCross.minOrNull()!!,
                maxCross = paddedCross.maxOrNull() ?: coreCross.maxOrNull()!!,
                isVertical = isVertical,
                sourceInkPixelIndices = component.sourceIndices,
            )
            val centerCross = pythonProjection(
                Offset(component.centerX, component.centerY),
                crossAxis,
            )
            PythonReferenceGlyphDraft(
                component = component,
                cell = cell,
                matchedLabel = matchedByComponent[component.label],
                inkStart = coreAlong.minOrNull()!!,
                inkEnd = coreAlong.maxOrNull()!!,
                centerCross = centerCross,
                baselineCross = coreCross.maxOrNull()!!,
                angle = atan2(advanceAxis.y, advanceAxis.x),
                isVertical = isVertical,
            )
        }

        // Row grouping is used only for same-row references and color voting.
        // It never adjusts component bounds or changes source pixel ownership.
        val lines = ArrayList<PythonReferenceLine>()
        drafts.sortedBy { it.baselineCross }.forEach { draft ->
            val match = lines
                .filter { line ->
                    line.vertical == draft.isVertical &&
                        pythonAngleDistance(line.angle, draft.angle) <= Math.toRadians(5.0).toFloat() &&
                        abs(line.baseline - draft.baselineCross) <= 4f
                }
                .minByOrNull { abs(it.baseline - draft.baselineCross) }
            if (match == null) {
                val id = lines.size
                lines += PythonReferenceLine(
                    id = id,
                    vertical = draft.isVertical,
                    angle = draft.angle,
                    baseline = draft.baselineCross,
                    samples = 1,
                )
                draft.lineId = id
            } else {
                draft.lineId = match.id
                match.baseline = (match.baseline * match.samples + draft.baselineCross) /
                    (match.samples + 1)
                match.samples++
            }
        }

        val orderedDrafts = drafts.sortedWith(
            compareBy<PythonReferenceGlyphDraft> { it.lineId }
                .thenBy { it.inkStart }
                .thenBy { it.component.label },
        )
        val glyphs = orderedDrafts.map { draft ->
            ScannedImageGlyph(
                cell = draft.cell,
                lineId = draft.lineId,
                inkStart = draft.inkStart,
                inkEnd = draft.inkEnd,
            )
        }
        val labelsByGlyphIndex = LinkedHashMap<Int, OcrCharacterRegion>()
        orderedDrafts.forEachIndexed { index, draft ->
            draft.matchedLabel?.let { labelsByGlyphIndex[index] = it }
        }
        val rowCount = lines.size
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.ORIENTATION_AND_LINES,
            if (rowCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "连通域真实 bbox 与 OCR 四边形方向；不使用投影切字",
            "方向/基线分组=$rowCount",
            "按同方向、真实基线距离 4px 分组；字符边界保持 CC 原始 bbox",
        )
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CHARACTER_SEGMENTATION,
            if (glyphs.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "8 邻域连通组件；每个组件独立成字；不执行谷值拆分或间距扩框",
            "真实像素字符格=${glyphs.size}；墨迹像素=${glyphs.sumOf { it.cell.sourceInkPixelIndices.size }}",
        )
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.OCR_ASSOCIATION,
            if (labelsByGlyphIndex.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "OCR 四边形中心作为锚点；严格使用 Python 参考半径=8.0px",
            "唯一 OCR/连通域关联=${labelsByGlyphIndex.size}/${validLabels.size}",
            "未命中=${missingLabels.size}；歧义/重复=${ambiguousLabels.size}",
        )
        diagnostics += "Python 参考扫描汇总：连通域=$componentCount；字符格=${glyphs.size}；OCR 关联=${labelsByGlyphIndex.size}；行/列=$rowCount；谷值拆分=0；间距扩框=0。"

        return PythonReferencePixelScan(
            glyphs = glyphs,
            labelsByGlyphIndex = labelsByGlyphIndex,
            componentCount = componentCount,
            validLabelCount = validLabels.size,
            matchedLabelCount = labelsByGlyphIndex.size,
            ambiguousLabelCount = ambiguousLabels.size,
            lineCount = rowCount,
        )
    } catch (failure: Throwable) {
        diagnostics += "Python 参考视觉扫描失败：${failure.javaClass.simpleName}: ${failure.message ?: "无异常详情"}。"
        throw IllegalStateException(
            "PYTHON_REFERENCE_PIXEL_SCAN_FAILED: ${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    } finally {
        rgba.release()
        gray.release()
        foreground.release()
        labels.release()
        stats.release()
        centroids.release()
    }
}
