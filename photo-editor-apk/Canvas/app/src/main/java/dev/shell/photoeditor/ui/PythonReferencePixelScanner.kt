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
import kotlin.math.roundToInt

/**
 * Kotlin port of receipt_local_glyph_replacement.py's source-pixel scanner.
 *
 * The foreground mask and component pixels are produced once from the original
 * full-resolution image. OCR quadrilaterals are anchors only: they never define
 * a glyph crop or manufacture a character mask.
 */
internal data class PythonReferenceBatchScan(
    val thresholdBlockSize: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val labels: IntArray,
    val componentStats: IntArray,
    val componentCenters: FloatArray,
    val componentRows: Int,
    val componentLabelByOcrId: Map<Int, Int>,
)

internal data class PythonReferencePixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val batchScan: PythonReferenceBatchScan,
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

private data class PythonReferenceAnchorMatch(
    val component: PythonReferenceComponent,
    val distance: Float,
    val seedPixel: Int,
)

/**
 * OCR character geometry is only a search cell for disconnected original ink
 * islands. The resulting glyph bounds and mask are always rebuilt from source
 * pixels; the OCR quadrilateral is never used as a crop or a painted shape.
 */
private data class PythonReferenceOcrCell(
    val label: OcrCharacterRegion,
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val minAdvance: Float,
    val maxAdvance: Float,
    val minCross: Float,
    val maxCross: Float,
) {
    fun normalizedDistance(component: PythonReferenceComponent): Float? {
        val center = Offset(component.centerX, component.centerY)
        val along = center.x * advanceAxis.x + center.y * advanceAxis.y
        val across = center.x * crossAxis.x + center.y * crossAxis.y
        val centerAlong = (minAdvance + maxAdvance) * 0.5f
        val centerAcross = (minCross + maxCross) * 0.5f
        val halfAlong = max(1f, (maxAdvance - minAdvance) * 0.5f)
        val halfAcross = max(1f, (maxCross - minCross) * 0.5f)
        val deltaAlong = along - centerAlong
        val deltaAcross = across - centerAcross
        val paddingAlong = (halfAlong * 0.04f).coerceIn(1f, 2f)
        val paddingAcross = (halfAcross * 0.04f).coerceIn(1f, 2f)
        if (abs(deltaAlong) > halfAlong + paddingAlong ||
            abs(deltaAcross) > halfAcross + paddingAcross
        ) return null
        return hypot(deltaAlong / halfAlong, deltaAcross / halfAcross)
    }
}

private data class PythonReferenceQueueNode(
    val cost: Int,
    val owner: Int,
    val localIndex: Int,
)

private fun pythonNearestInkPixel(
    component: PythonReferenceComponent,
    anchor: Offset,
    imageWidth: Int,
    radius: Float,
): Pair<Float, Int>? {
    val leftGap = max(0f, component.left - anchor.x)
    val rightGap = max(0f, anchor.x - (component.left + component.width))
    val topGap = max(0f, component.top - anchor.y)
    val bottomGap = max(0f, anchor.y - (component.top + component.height))
    if (hypot(max(leftGap, rightGap), max(topGap, bottomGap)) > radius) return null

    var nearestDistance = Float.POSITIVE_INFINITY
    var nearestPixel = -1
    component.sourceIndices.forEach { index ->
        val x = index % imageWidth + 0.5f
        val y = index / imageWidth + 0.5f
        val distance = hypot(x - anchor.x, y - anchor.y)
        if (distance < nearestDistance) {
            nearestDistance = distance
            nearestPixel = index
        }
    }
    return if (nearestDistance <= radius) nearestDistance to nearestPixel else null
}

private fun pythonComponentFromPixels(
    label: Int,
    sourceIndices: IntArray,
    imageWidth: Int,
): PythonReferenceComponent? {
    if (sourceIndices.size < 3) return null
    var left = imageWidth
    var top = Int.MAX_VALUE
    var right = -1
    var bottom = -1
    var centerX = 0.0
    var centerY = 0.0
    sourceIndices.forEach { index ->
        val x = index % imageWidth
        val y = index / imageWidth
        left = min(left, x)
        top = min(top, y)
        right = max(right, x + 1)
        bottom = max(bottom, y + 1)
        centerX += x + 0.5
        centerY += y + 0.5
    }
    val componentWidth = right - left
    val componentHeight = bottom - top
    if (componentWidth < 2 || componentHeight < 3) return null
    return PythonReferenceComponent(
        label = label,
        left = left,
        top = top,
        width = componentWidth,
        height = componentHeight,
        area = sourceIndices.size,
        centerX = (centerX / sourceIndices.size).toFloat(),
        centerY = (centerY / sourceIndices.size).toFloat(),
        sourceIndices = sourceIndices,
    )
}

/**
 * Split a touching component only when multiple independent OCR anchors resolve
 * to distinct source pixels in that component. Every output pixel is original ink.
 */
private fun pythonSplitConnectedComponentByAnchors(
    component: PythonReferenceComponent,
    anchors: List<OcrCharacterRegion>,
    imageWidth: Int,
): List<Pair<OcrCharacterRegion, PythonReferenceComponent>>? {
    if (anchors.size < 2) return null
    val seeds = anchors.map { anchorLabel ->
        val anchor = pythonAnchorCenter(anchorLabel.quadrilateral)
        val labelHeight = (
            anchorLabel.quadrilateral.maxOf { it.y } -
                anchorLabel.quadrilateral.minOf { it.y }
        ).coerceAtLeast(1f)
        val radius = max(8f, min(18f, labelHeight * 0.45f))
        pythonNearestInkPixel(component, anchor, imageWidth, radius)?.second ?: return null
    }
    if (seeds.distinct().size != seeds.size) return null
    for (first in anchors.indices) {
        for (second in first + 1 until anchors.size) {
            val a = pythonAnchorCenter(anchors[first].quadrilateral)
            val b = pythonAnchorCenter(anchors[second].quadrilateral)
            if (hypot(a.x - b.x, a.y - b.y) < 3f) return null
        }
    }

    val localIndexByGlobal = HashMap<Int, Int>(component.sourceIndices.size * 2)
    component.sourceIndices.forEachIndexed { localIndex, globalIndex ->
        localIndexByGlobal[globalIndex] = localIndex
    }
    val distances = IntArray(component.sourceIndices.size) { Int.MAX_VALUE }
    val owners = IntArray(component.sourceIndices.size) { -1 }
    val queue = java.util.PriorityQueue<PythonReferenceQueueNode>(
        compareBy<PythonReferenceQueueNode> { it.cost }
            .thenBy { it.owner }
            .thenBy { it.localIndex },
    )
    seeds.forEachIndexed { owner, globalSeed ->
        val localSeed = localIndexByGlobal[globalSeed] ?: return null
        distances[localSeed] = 0
        owners[localSeed] = owner
        queue.add(PythonReferenceQueueNode(0, owner, localSeed))
    }

    while (queue.isNotEmpty()) {
        val current = queue.remove()
        if (current.cost != distances[current.localIndex] ||
            current.owner != owners[current.localIndex]
        ) continue
        val globalIndex = component.sourceIndices[current.localIndex]
        val x = globalIndex % imageWidth
        val y = globalIndex / imageWidth
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx
                val ny = y + dy
                if (nx < component.left || nx >= component.left + component.width ||
                    ny < component.top || ny >= component.top + component.height
                ) continue
                val neighborLocal = localIndexByGlobal[ny * imageWidth + nx] ?: continue
                val nextCost = current.cost + if (dx == 0 || dy == 0) 10 else 14
                val oldCost = distances[neighborLocal]
                val oldOwner = owners[neighborLocal]
                if (nextCost < oldCost ||
                    (nextCost == oldCost && (oldOwner < 0 || current.owner < oldOwner))
                ) {
                    distances[neighborLocal] = nextCost
                    owners[neighborLocal] = current.owner
                    queue.add(PythonReferenceQueueNode(nextCost, current.owner, neighborLocal))
                }
            }
        }
    }

    val partitions = Array(anchors.size) { ArrayList<Int>() }
    component.sourceIndices.forEachIndexed { localIndex, globalIndex ->
        val owner = owners[localIndex]
        if (owner >= 0) partitions[owner] += globalIndex
    }
    if (partitions.any { it.isEmpty() }) return null
    val split = partitions.mapIndexed { owner, pixels ->
        val piece = pythonComponentFromPixels(
            label = component.label * 1000 + owner + 1,
            sourceIndices = pixels.toIntArray(),
            imageWidth = imageWidth,
        ) ?: return null
        anchors[owner] to piece
    }
    if (split.sumOf { it.second.area } != component.area) return null
    return split
}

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
        val missingLabels = mutableSetOf<Int>()
        val ambiguousLabels = mutableSetOf<Int>()
        val provisionalMatches = LinkedHashMap<Int, PythonReferenceAnchorMatch>()
        val matchDiagnostics = ArrayList<String>()

        // Use the nearest original ink pixel instead of the component centroid.
        // The OCR quadrilateral supplies only its center; its edges never crop ink.
        for (ocr in validLabels) {
            val anchor = pythonAnchorCenter(ocr.quadrilateral)
            val labelHeight = (
                ocr.quadrilateral.maxOf { it.y } - ocr.quadrilateral.minOf { it.y }
            ).coerceAtLeast(1f)
            val anchorRadius = max(8f, min(18f, labelHeight * 0.45f))
            val candidates = components.mapNotNull { component ->
                val nearest = pythonNearestInkPixel(component, anchor, width, anchorRadius)
                    ?: return@mapNotNull null
                PythonReferenceAnchorMatch(component, nearest.first, nearest.second)
            }.sortedWith(
                compareBy<PythonReferenceAnchorMatch> { it.distance }
                    .thenByDescending { it.component.area },
            )

            val best = candidates.firstOrNull()
            if (best == null) {
                missingLabels += ocr.id
                continue
            }
            val second = candidates.getOrNull(1)
            if (second != null &&
                second.distance - best.distance < 0.25f &&
                second.component.area >= best.component.area * 0.67f &&
                best.component.area >= second.component.area * 0.67f
            ) {
                ambiguousLabels += ocr.id
                continue
            }
            provisionalMatches[ocr.id] = best
        }

        // If multiple OCR centers land in one CC, partition only that CC's
        // original foreground pixels by multi-source geodesic distance.
        val labelsByRawComponent = provisionalMatches.entries
            .groupBy { it.value.component.label }
        val glyphComponents = ArrayList<PythonReferenceComponent>(components.size)
        val matchedByComponent = LinkedHashMap<Int, OcrCharacterRegion>()
        var touchingComponentsSplit = 0
        components.forEach { component ->
            val matches = labelsByRawComponent[component.label].orEmpty()
            when {
                matches.isEmpty() -> glyphComponents += component
                matches.size == 1 -> {
                    glyphComponents += component
                    matchedByComponent[component.label] =
                        validLabels.first { it.id == matches.single().key }
                }
                else -> {
                    val anchorLabels = matches.map { entry ->
                        validLabels.first { it.id == entry.key }
                    }.sortedBy {
                        pythonProjection(pythonAnchorCenter(it.quadrilateral), pythonAdvanceAxis(it))
                    }
                    val split = pythonSplitConnectedComponentByAnchors(
                        component = component,
                        anchors = anchorLabels,
                        imageWidth = width,
                    )
                    if (split == null) {
                        matches.forEach { entry -> ambiguousLabels += entry.key }
                        glyphComponents += component
                    } else {
                        touchingComponentsSplit++
                        split.forEach { (label, piece) ->
                            glyphComponents += piece
                            matchedByComponent[piece.label] = label
                        }
                    }
                }
            }
        }

        // Merge only small, immediately adjacent unclaimed components into a
        // matched glyph (e.g. detached dots). OCR-owned components remain separate.
        fun boxGap(first: PythonReferenceComponent, second: PythonReferenceComponent): Float {
            val dx = max(
                0,
                max(first.left - (second.left + second.width), second.left - (first.left + first.width)),
            )
            val dy = max(
                0,
                max(first.top - (second.top + second.height), second.top - (first.top + first.height)),
            )
            return hypot(dx.toFloat(), dy.toFloat())
        }
        val claimedRawLabels = provisionalMatches.values.mapTo(mutableSetOf()) { it.component.label }
        val absorbedSatellites = mutableSetOf<Int>()
        val satelliteLabels = components.filter { it.label !in claimedRawLabels }
        satelliteLabels.forEach { fragment ->
            val owners = matchedByComponent.keys.mapNotNull { glyphLabel ->
                val primary = glyphComponents.firstOrNull { it.label == glyphLabel } ?: return@mapNotNull null
                val allowedArea = max(6, (primary.area * 0.30f).roundToInt())
                if (fragment.area > allowedArea || boxGap(primary, fragment) > 4.5f) {
                    null
                } else {
                    Triple(glyphLabel, primary, boxGap(primary, fragment))
                }
            }.sortedBy { it.third }
            val bestOwner = owners.firstOrNull()
            val secondOwner = owners.getOrNull(1)
            if (bestOwner != null &&
                (secondOwner == null || secondOwner.third - bestOwner.third >= 1f)
            ) {
                val merged = pythonComponentFromPixels(
                    label = bestOwner.first,
                    sourceIndices = (bestOwner.second.sourceIndices + fragment.sourceIndices)
                        .distinct()
                        .toIntArray(),
                    imageWidth = width,
                )
                if (merged != null) {
                    val index = glyphComponents.indexOfFirst { it.label == bestOwner.first }
                    if (index >= 0) {
                        glyphComponents[index] = merged
                        absorbedSatellites += fragment.label
                    }
                }
            }
        }
        if (absorbedSatellites.isNotEmpty()) {
            glyphComponents.removeAll { it.label in absorbedSatellites }
        }

        // Dot-matrix and worn thermal printing can produce a single character
        // from many similarly sized, disconnected ink islands. A nearest-CC-only
        // anchor is insufficient there: gather original components inside the
        // OCR character's local search cell, assign every island to at most one
        // label, and consolidate only when the source-pixel union spans a
        // meaningful part of that character cell. The OCR box is never used as
        // the final glyph boundary.
        val ocrCells = validLabels.mapNotNull { label ->
            val advanceAxis = pythonAdvanceAxis(label)
            val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
            val along = label.quadrilateral.map { pythonProjection(it, advanceAxis) }
            val across = label.quadrilateral.map { pythonProjection(it, crossAxis) }
            val minAdvance = along.minOrNull() ?: return@mapNotNull null
            val maxAdvance = along.maxOrNull() ?: return@mapNotNull null
            val minCross = across.minOrNull() ?: return@mapNotNull null
            val maxCross = across.maxOrNull() ?: return@mapNotNull null
            if (maxAdvance - minAdvance < 2f || maxCross - minCross < 2f) {
                return@mapNotNull null
            }
            PythonReferenceOcrCell(
                label = label,
                advanceAxis = advanceAxis,
                crossAxis = crossAxis,
                minAdvance = minAdvance,
                maxAdvance = maxAdvance,
                minCross = minCross,
                maxCross = maxCross,
            )
        }
        val fragmentsByOcrId = LinkedHashMap<Int, MutableList<PythonReferenceComponent>>()
        components.forEach { fragment ->
            if (fragment.label in claimedRawLabels || fragment.label in absorbedSatellites) {
                return@forEach
            }
            val owners = ocrCells.mapNotNull { cell ->
                cell.normalizedDistance(fragment)?.let { distance -> cell to distance }
            }.sortedWith(
                compareBy<Pair<PythonReferenceOcrCell, Float>> { it.second }
                    .thenBy { it.first.label.id },
            )
            val best = owners.firstOrNull() ?: return@forEach
            val second = owners.getOrNull(1)
            // Do not force an island into either character when OCR search cells
            // overlap and their original-pixel distances are effectively tied.
            if (second != null && second.second - best.second < 0.08f) {
                return@forEach
            }
            fragmentsByOcrId.getOrPut(best.first.label.id) { ArrayList() } += fragment
        }

        var nextSyntheticComponentLabel =
            (glyphComponents.maxOfOrNull { it.label } ?: componentCount) + 1
        var consolidatedOcrCells = 0
        var consolidatedSourceComponents = 0
        ocrCells.forEach { cell ->
            val ocrId = cell.label.id
            val primaryLabels = matchedByComponent.entries
                .filter { it.value.id == ocrId }
                .map { it.key }
                .toSet()
            val primaryComponents = glyphComponents.filter { it.label in primaryLabels }
            val detachedComponents = fragmentsByOcrId[ocrId].orEmpty()
            if (detachedComponents.isEmpty()) return@forEach

            // An ambiguous anchor is recoverable only from multiple real source
            // fragments. A uniquely anchored glyph is consolidated only when
            // detached ink contributes at least 25% of its primary component area.
            if (primaryComponents.isEmpty()) {
                if (ocrId !in ambiguousLabels || detachedComponents.size < 2) {
                    return@forEach
                }
            } else {
                val primaryArea = primaryComponents.sumOf { it.area }
                val detachedArea = detachedComponents.sumOf { it.area }
                if (detachedArea < max(6, (primaryArea * 0.25f).roundToInt())) {
                    return@forEach
                }
            }

            val groupComponents = (primaryComponents + detachedComponents)
                .distinctBy { it.label }
            if (groupComponents.size < 2) return@forEach
            val pixelCount = groupComponents.sumOf { it.sourceIndices.size }
            if (pixelCount < 6) return@forEach
            val sourcePixels = IntArray(pixelCount)
            var sourceOffset = 0
            groupComponents.forEach { component ->
                component.sourceIndices.copyInto(
                    destination = sourcePixels,
                    destinationOffset = sourceOffset,
                )
                sourceOffset += component.sourceIndices.size
            }
            val merged = pythonComponentFromPixels(
                label = nextSyntheticComponentLabel,
                sourceIndices = sourcePixels,
                imageWidth = width,
            ) ?: return@forEach

            val boundsAlong = listOf(
                Offset(merged.left.toFloat(), merged.top.toFloat()),
                Offset((merged.left + merged.width).toFloat(), merged.top.toFloat()),
                Offset((merged.left + merged.width).toFloat(), (merged.top + merged.height).toFloat()),
                Offset(merged.left.toFloat(), (merged.top + merged.height).toFloat()),
            ).map { pythonProjection(it, cell.advanceAxis) }
            val boundsAcross = listOf(
                Offset(merged.left.toFloat(), merged.top.toFloat()),
                Offset((merged.left + merged.width).toFloat(), merged.top.toFloat()),
                Offset((merged.left + merged.width).toFloat(), (merged.top + merged.height).toFloat()),
                Offset(merged.left.toFloat(), (merged.top + merged.height).toFloat()),
            ).map { pythonProjection(it, cell.crossAxis) }
            val cellAdvanceSpan = cell.maxAdvance - cell.minAdvance
            val cellCrossSpan = cell.maxCross - cell.minCross
            val glyphAdvanceSpan = (boundsAlong.maxOrNull() ?: 0f) -
                (boundsAlong.minOrNull() ?: 0f)
            val glyphCrossSpan = (boundsAcross.maxOrNull() ?: 0f) -
                (boundsAcross.minOrNull() ?: 0f)
            if (glyphAdvanceSpan < cellAdvanceSpan * 0.30f ||
                glyphCrossSpan < cellCrossSpan * 0.30f
            ) {
                return@forEach
            }

            val consumedLabels = groupComponents.mapTo(mutableSetOf()) { it.label }
            glyphComponents.removeAll { it.label in consumedLabels }
            consumedLabels.forEach { matchedByComponent.remove(it) }
            glyphComponents += merged
            matchedByComponent[merged.label] = cell.label
            ambiguousLabels.remove(ocrId)
            missingLabels.remove(ocrId)
            nextSyntheticComponentLabel++
            consolidatedOcrCells++
            consolidatedSourceComponents += groupComponents.size
            diagnostics += "原图分离墨迹合并：" + cell.label.text + "#" + ocrId +
                "；合并原始像素组件=" + groupComponents.size +
                "；墨迹像素=" + merged.area +
                "；真实像素边界=(" + merged.left + "," + merged.top + "," +
                merged.width + "," + merged.height + ")。"
        }
        if (consolidatedOcrCells > 0) {
            diagnostics += "点阵/断裂字形归组：OCR 字符单元=" + consolidatedOcrCells +
                "；合并原图连通域=" + consolidatedSourceComponents +
                "；未缩放、未插值、未生成新墨迹像素。"
        }

        validLabels.asSequence()
            .filter { it.id in diagnosticOcrIds }
            .forEach { ocr ->
                val entry = matchedByComponent.entries.firstOrNull { it.value.id == ocr.id }
                when {
                    entry == null && ocr.id in missingLabels -> {
                        matchDiagnostics += "所选 OCR " + ocr.text + "#" + ocr.id +
                            "：自适应像素锚点范围内未命中真实连通域。"
                    }
                    entry == null && ocr.id in ambiguousLabels -> {
                        matchDiagnostics += "所选 OCR " + ocr.text + "#" + ocr.id +
                            "：像素锚点歧义或粘连组件无法可靠拆分，已拒绝关联。"
                    }
                    entry != null -> {
                        val component = glyphComponents.first { it.label == entry.key }
                        val anchor = pythonAnchorCenter(ocr.quadrilateral)
                        val labelHeight = (
                            ocr.quadrilateral.maxOf { it.y } - ocr.quadrilateral.minOf { it.y }
                        ).coerceAtLeast(1f)
                        val distance = pythonNearestInkPixel(
                            component,
                            anchor,
                            width,
                            max(8f, min(18f, labelHeight * 0.45f)),
                        )?.first ?: Float.NaN
                        matchDiagnostics += "所选 OCR " + ocr.text + "#" + ocr.id +
                            " -> 像素字素#" + component.label +
                            "；bbox=(" + component.left + "," + component.top + "," +
                            component.width + "," + component.height + ")；面积=" +
                            component.area + "；锚点最近墨迹距离=" + distance + "。"
                    }
                }
            }
        diagnostics += matchDiagnostics
        diagnostics += "像素锚点关联：有效 OCR 标签=" + validLabels.size +
            "；唯一关联=" + matchedByComponent.size +
            "；未命中=" + missingLabels.size +
            "；歧义=" + ambiguousLabels.size +
            "；粘连组件测地拆分=" + touchingComponentsSplit +
            "；断开小笔画归并=" + absorbedSatellites.size + "。"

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

        val drafts = glyphComponents.map { component ->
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
        // Selected-anchor audit: expose how the pixel scanner grouped the target's
        // actual source component and which OCR-labelled pixels share that visual row.
        diagnosticOcrIds.forEach { targetOcrId ->
            val targetDraft = drafts.firstOrNull { it.matchedLabel?.id == targetOcrId }
            if (targetDraft == null) {
                diagnostics += "视觉扫描目标未绑定像素行：OCR id=$targetOcrId；请结合锚点关联阶段检查未命中/歧义。"
            } else {
                val targetLabel = checkNotNull(targetDraft.matchedLabel)
                val line = lines.firstOrNull { it.id == targetDraft.lineId }
                val rowDrafts = drafts.filter { it.lineId == targetDraft.lineId }
                    .sortedBy { it.inkStart }
                val labelledMembers = rowDrafts.mapNotNull { draft ->
                    draft.matchedLabel?.let { label ->
                        label.text + "#" + label.id + "@(" +
                            draft.component.left + "," + draft.component.top + "," +
                            draft.component.width + "," + draft.component.height + ")"
                    }
                }
                val rowPreview = labelledMembers.take(100).joinToString(" ")
                diagnostics += "视觉扫描目标行：目标=" + targetLabel.text + "#" + targetLabel.id +
                    "；像素行ID=" + targetDraft.lineId +
                    "；组件bbox=(" + targetDraft.component.left + "," +
                    targetDraft.component.top + "," + targetDraft.component.width + "," +
                    targetDraft.component.height + ")" +
                    "；行基线投影=" + (line?.baseline?.toString() ?: "不可用") +
                    "；行角度=" + (line?.angle?.let { (it * 180f / Math.PI.toFloat()).toString() } ?: "不可用") +
                    "°；同行真实像素组件=" + rowDrafts.size +
                    "；其中OCR已贴标签=" + labelledMembers.size +
                    "；未贴标签组件=" + (rowDrafts.size - labelledMembers.size) + "。"
                diagnostics += "视觉扫描同行OCR/像素字素序列：$rowPreview" +
                    if (labelledMembers.size > 100) " ……（仅显示前100个）" else ""
            }
        }
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.ORIENTATION_AND_LINES,
            if (rowCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "真实像素字素 bbox 与 OCR 四边形方向；仅使用原始像素",
            "方向/基线分组=$rowCount",
            "按同方向、真实基线距离 4px 分组；字符边界保持 CC 原始 bbox",
        )
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CHARACTER_SEGMENTATION,
            if (glyphs.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "8 邻域连通组件；断开小笔画按邻近关系归并；粘连字按多源测地距离拆分",
            "真实像素字符格=${glyphs.size}；墨迹像素=${glyphs.sumOf { it.cell.sourceInkPixelIndices.size }}",
        )
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.OCR_ASSOCIATION,
            if (labelsByGlyphIndex.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "OCR 四边形中心只作像素锚点；自适应半径 8–18px；粘连组件按原始像素测地拆分",
            "唯一 OCR/像素字素关联=${labelsByGlyphIndex.size}/${validLabels.size}",
            "未命中=${missingLabels.size}；歧义/重复=${ambiguousLabels.size}",
        )
        diagnostics += "真实像素扫描汇总：连通域=$componentCount；字素格=${glyphs.size}；OCR 关联=${labelsByGlyphIndex.size}；行/列=$rowCount；粘连组件测地拆分=$touchingComponentsSplit；断开小笔画归并=${absorbedSatellites.size}；无 OCR 框裁切、无合成墨迹像素。"

        // Rebuild the reusable label image from the final segmented glyph
        // cells, including touching-glyph splits and detached-stroke merges.
        // Thus capture, donor selection, target lookup and batch painting all
        // address the same pixel-glyph IDs, not the earlier raw CC labels.
        // Preserve every excluded tiny source component as a protected label.
        // It is not a donor or OCR glyph, but the batch cleanup mask must never
        // silently erase a small punctuation mark or detached neighboring stroke.
        val eligibleRawComponentLabels = components.mapTo(mutableSetOf()) { it.label }
        val protectedSmallComponents = ArrayList<IntArray>()
        val protectedStatValues = IntArray(5)
        for (rawLabel in 1 until stats.rows()) {
            if (rawLabel in eligibleRawComponentLabels) continue
            check(stats.get(rawLabel, 0, protectedStatValues) >= 5) {
                "PYTHON_SCAN_PROTECTED_COMPONENT_STATS_READ_FAILED: label=$rawLabel"
            }
            val left = protectedStatValues[Imgproc.CC_STAT_LEFT]
            val top = protectedStatValues[Imgproc.CC_STAT_TOP]
            val componentWidth = protectedStatValues[Imgproc.CC_STAT_WIDTH]
            val componentHeight = protectedStatValues[Imgproc.CC_STAT_HEIGHT]
            val area = protectedStatValues[Imgproc.CC_STAT_AREA]
            if (area <= 0 || componentWidth <= 0 || componentHeight <= 0) continue
            val sourceIndices = IntArray(area)
            var copied = 0
            for (y in top until top + componentHeight) {
                val rowOffset = y * width
                for (x in left until left + componentWidth) {
                    val sourceIndex = rowOffset + x
                    if (labelPixels[sourceIndex] == rawLabel) {
                        if (copied < sourceIndices.size) sourceIndices[copied++] = sourceIndex
                    }
                }
            }
            check(copied == area) {
                "PYTHON_SCAN_PROTECTED_COMPONENT_PIXEL_COUNT_MISMATCH: " +
                    "label=$rawLabel; stats=$area; copied=$copied"
            }
            protectedSmallComponents += sourceIndices
        }

        val finalComponentRows = glyphs.size + protectedSmallComponents.size + 1
        val finalLabels = IntArray(pixelCountLong.toInt())
        val finalStats = IntArray(finalComponentRows * 5)
        val finalCenters = FloatArray(finalComponentRows * 2)
        fun assignFinalComponent(
            componentLabel: Int,
            indices: IntArray,
            sourceName: String,
            ignorePixelsAlreadyOwnedByMergedGlyphs: Boolean = false,
        ) {
            check(indices.isNotEmpty()) {
                "PYTHON_SCAN_FINAL_COMPONENT_HAS_NO_SOURCE_PIXELS: $sourceName"
            }
            indices.forEach { sourceIndex ->
                check(sourceIndex in finalLabels.indices) {
                    "PYTHON_SCAN_FINAL_COMPONENT_PIXEL_OUT_OF_RANGE: $sourceName index=$sourceIndex"
                }
            }
            // A tiny raw CC may already have been merged into a larger glyph
            // as a detached dot/stroke. Preserve only the pixels that remain
            // unattached; never assign the same source pixel to two labels.
            val effectiveIndices = if (ignorePixelsAlreadyOwnedByMergedGlyphs) {
                indices.filter { finalLabels[it] == 0 }.toIntArray()
            } else {
                indices
            }
            if (effectiveIndices.isEmpty()) return
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            var sumX = 0.0
            var sumY = 0.0
            effectiveIndices.forEach { sourceIndex ->
                check(finalLabels[sourceIndex] == 0) {
                    "PYTHON_SCAN_FINAL_COMPONENT_PIXEL_OWNED_TWICE: $sourceName index=$sourceIndex"
                }
                finalLabels[sourceIndex] = componentLabel
                val x = sourceIndex % width
                val y = sourceIndex / width
                left = min(left, x)
                top = min(top, y)
                right = max(right, x + 1)
                bottom = max(bottom, y + 1)
                sumX += x + 0.5
                sumY += y + 0.5
            }
            val offset = componentLabel * 5
            finalStats[offset] = left
            finalStats[offset + 1] = top
            finalStats[offset + 2] = right - left
            finalStats[offset + 3] = bottom - top
            finalStats[offset + 4] = effectiveIndices.size
            finalCenters[componentLabel * 2] = (sumX / effectiveIndices.size).toFloat()
            finalCenters[componentLabel * 2 + 1] = (sumY / effectiveIndices.size).toFloat()
        }
        glyphs.forEachIndexed { glyphIndex, glyph ->
            assignFinalComponent(
                componentLabel = glyphIndex + 1,
                indices = glyph.cell.sourceInkPixelIndices,
                sourceName = "glyph=$glyphIndex",
            )
        }
        protectedSmallComponents.forEachIndexed { protectedIndex, indices ->
            assignFinalComponent(
                componentLabel = glyphs.size + protectedIndex + 1,
                indices = indices,
                sourceName = "protected-small=$protectedIndex",
                ignorePixelsAlreadyOwnedByMergedGlyphs = true,
            )
        }
        val componentLabelByOcrId = labelsByGlyphIndex.entries.associate { (glyphIndex, ocr) ->
            ocr.id to (glyphIndex + 1)
        }
        val retainedBatchScan = PythonReferenceBatchScan(
            thresholdBlockSize = blockSize,
            imageWidth = width,
            imageHeight = height,
            labels = finalLabels,
            componentStats = finalStats,
            componentCenters = finalCenters,
            componentRows = finalComponentRows,
            componentLabelByOcrId = componentLabelByOcrId,
        )

        return PythonReferencePixelScan(
            glyphs = glyphs,
            batchScan = retainedBatchScan,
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
