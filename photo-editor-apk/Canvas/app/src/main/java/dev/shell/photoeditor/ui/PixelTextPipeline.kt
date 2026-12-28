/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class PixelSemanticAssociationResult(
    val glyphs: List<ScannedImageGlyph>,
    val labelsByGlyphIndex: Map<Int, VisualCharacterHint>,
    val ambiguousCharacterLabels: Int,
    val splitMergedPixelRuns: Int = 0,
    val recoveredCharacterLabels: Int = 0,
)

private data class PixelHintCandidate(
    val hint: VisualCharacterHint,
    val glyphIndex: Int,
    val distance: Float,
    val tolerance: Float,
    val anchorInsideCell: Boolean,
)

/**
 * Attach visual semantic hints to completed pixel glyphs. The model's normalized
 * center is only a search anchor. It never supplies or modifies a glyph boundary.
 */
internal fun associateVisualHintsWithPixelGlyphs(
    glyphs: List<ScannedImageGlyph>,
    hints: List<VisualCharacterHint>,
    sourceWidth: Int,
    sourceHeight: Int,
    diagnostics: MutableList<String>,
    diagnosticHintIds: Set<Int> = emptySet(),
): PixelSemanticAssociationResult {
    val validHints = hints.filter {
        it.text.isNotBlank() &&
            singleGrapheme(it.text) != null &&
            it.normalizedCenterX in 0f..1f &&
            it.normalizedCenterY in 0f..1f
    }.distinctBy { it.id }

    // Pixel-cell centers are cached once per glyph. Ink centroids are not used:
    // asymmetric strokes (for example 1, 7 and punctuation) can sit far away from
    // the character cell's visual center and incorrectly pull labels toward neighbors.
    data class PixelGlyphAnchor(
        val glyphIndex: Int,
        val center: Offset,
        val tolerance: Float,
        val advanceAxis: Offset,
        val crossAxis: Offset,
        val minAdvance: Float,
        val maxAdvance: Float,
        val minCross: Float,
        val maxCross: Float,
    )
    val glyphAnchors = glyphs.mapIndexedNotNull { glyphIndex, glyph ->
        val cell = glyph.cell
        val inkBounds = cell.sourceInkBounds(sourceWidth, sourceHeight)
            ?: return@mapIndexedNotNull null
        if (cell.sourceInkPixelIndices.size < 3 ||
            inkBounds.width < 2 || inkBounds.height < 3
        ) return@mapIndexedNotNull null

        val spanAlong = (cell.maxAdvance - cell.minAdvance).coerceAtLeast(1f)
        val spanCross = (cell.maxCross - cell.minCross).coerceAtLeast(1f)
        PixelGlyphAnchor(
            glyphIndex = glyphIndex,
            center = pixelCellCenter(cell),
            tolerance = max(14f, max(spanAlong, spanCross) * 1.35f),
            advanceAxis = cell.advanceAxis,
            crossAxis = cell.crossAxis,
            minAdvance = cell.minAdvance,
            maxAdvance = cell.maxAdvance,
            minCross = cell.minCross,
            maxCross = cell.maxCross,
        )
    }

    // Spatial buckets avoid repeatedly walking every glyph's source pixels for every OCR
    // label. The OCR center is only a lookup anchor; pixel segmentation stays untouched.
    val bucketSize = 64f
    fun bucketKey(x: Int, y: Int): Long =
        (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)
    val glyphsByBucket = HashMap<Long, MutableList<PixelGlyphAnchor>>()
    glyphAnchors.forEach { anchor ->
        val bucketX = kotlin.math.floor(anchor.center.x / bucketSize).toInt()
        val bucketY = kotlin.math.floor(anchor.center.y / bucketSize).toInt()
        glyphsByBucket.getOrPut(bucketKey(bucketX, bucketY)) { mutableListOf() } += anchor
    }
    val maximumTolerance = glyphAnchors.maxOfOrNull { it.tolerance } ?: 14f
    val bucketRadius = kotlin.math.ceil(maximumTolerance / bucketSize).toInt() + 1

    val candidatesByHint = validHints.associate { hint ->
        val anchor = Offset(
            hint.normalizedCenterX * sourceWidth,
            hint.normalizedCenterY * sourceHeight,
        )
        val centerBucketX = kotlin.math.floor(anchor.x / bucketSize).toInt()
        val centerBucketY = kotlin.math.floor(anchor.y / bucketSize).toInt()
        val nearbyGlyphs = ArrayList<PixelGlyphAnchor>()
        for (bucketY in (centerBucketY - bucketRadius)..(centerBucketY + bucketRadius)) {
            for (bucketX in (centerBucketX - bucketRadius)..(centerBucketX + bucketRadius)) {
                glyphsByBucket[bucketKey(bucketX, bucketY)]?.let(nearbyGlyphs::addAll)
            }
        }
        val candidates = nearbyGlyphs.mapNotNull { glyphAnchor ->
            val distance = hypot(
                glyphAnchor.center.x - anchor.x,
                glyphAnchor.center.y - anchor.y,
            )
            val anchorAlong =
                anchor.x * glyphAnchor.advanceAxis.x + anchor.y * glyphAnchor.advanceAxis.y
            val anchorCross =
                anchor.x * glyphAnchor.crossAxis.x + anchor.y * glyphAnchor.crossAxis.y
            val anchorInsideCell =
                anchorAlong >= glyphAnchor.minAdvance - 0.5f &&
                    anchorAlong <= glyphAnchor.maxAdvance + 0.5f &&
                    anchorCross >= glyphAnchor.minCross - 0.5f &&
                    anchorCross <= glyphAnchor.maxCross + 0.5f
            if (anchorInsideCell || distance <= glyphAnchor.tolerance) {
                PixelHintCandidate(
                    hint = hint,
                    glyphIndex = glyphAnchor.glyphIndex,
                    distance = distance,
                    tolerance = glyphAnchor.tolerance,
                    anchorInsideCell = anchorInsideCell,
                )
            } else null
        }.sortedWith(
            compareByDescending<PixelHintCandidate> { it.anchorInsideCell }
                .thenBy { it.distance }
                .thenByDescending { it.hint.confidence }
                .thenBy { it.glyphIndex },
        )
        hint.id to candidates
    }

    val noCandidateHintCount = candidatesByHint.values.count { it.isEmpty() }
    val ambiguousNearestHintIds = mutableSetOf<Int>()

    val jointAssignments = LinkedHashMap<Int, VisualCharacterHint>()
    val jointlyHandledHintIds = mutableSetOf<Int>()
    val jointlyReservedGlyphIndices = mutableSetOf<Int>()
    val selectedHints = validHints.filter { it.id in diagnosticHintIds }

    // OCR can place two neighbouring character centres almost on top of each other.
    // Group the selected anchors by their OCR visual row, then align the whole
    // ordered sequence against the pixel-derived cells on one scanner row.
    val selectedByContext = selectedHints.groupBy { it.context.trim() }
    selectedByContext.values.forEach { contextHints ->
        if (contextHints.size < 2) return@forEach
        val spanX = contextHints.maxOf { it.normalizedCenterX } -
            contextHints.minOf { it.normalizedCenterX }
        val spanY = contextHints.maxOf { it.normalizedCenterY } -
            contextHints.minOf { it.normalizedCenterY }
        val horizontal = spanX >= spanY
        val crossCoordinate: (VisualCharacterHint) -> Float =
            if (horizontal) ({ it.normalizedCenterY }) else ({ it.normalizedCenterX })
        val alongCoordinate: (VisualCharacterHint) -> Float =
            if (horizontal) ({ it.normalizedCenterX }) else ({ it.normalizedCenterY })
        val rowClusters = mutableListOf<MutableList<VisualCharacterHint>>()
        contextHints.sortedBy(crossCoordinate).forEach { hint ->
            val rowIndex = rowClusters.mapIndexedNotNull { index, row ->
                val center = row.map(crossCoordinate).average().toFloat()
                val delta = kotlin.math.abs(crossCoordinate(hint) - center)
                if (delta <= 0.014f) index to delta else null
            }.minByOrNull { it.second }?.first
            if (rowIndex == null) rowClusters += mutableListOf(hint)
            else rowClusters[rowIndex] += hint
        }

        rowClusters.filter { it.size >= 2 }.forEach { rowHints ->
            jointlyHandledHintIds += rowHints.map { it.id }
            val possibleLines = rowHints.map { hint ->
                candidatesByHint[hint.id].orEmpty().map { glyphs[it.glyphIndex].lineId }.toSet()
            }.reduceOrNull { common, next -> common intersect next }.orEmpty()
            if (possibleLines.isEmpty()) {
                diagnostics += "选中字串联合像素映射失败：同一 OCR 行没有覆盖全部目标的公共像素行。"
                return@forEach
            }

            data class OrderedPath(
                val cost: Double,
                val candidates: List<PixelHintCandidate>,
            )
            var bestPath: OrderedPath? = null
            possibleLines.sorted().forEach { lineId ->
                val lineGlyphs = glyphs.indices.filter { glyphs[it].lineId == lineId }
                val directionGlyph = lineGlyphs.firstOrNull()?.let { glyphs[it] }
                    ?: return@forEach
                val axis = directionGlyph.cell.advanceAxis
                val orderedHints = rowHints.sortedWith(
                    compareBy<VisualCharacterHint> {
                        (it.normalizedCenterX * sourceWidth) * axis.x +
                            (it.normalizedCenterY * sourceHeight) * axis.y
                    }.thenBy { it.id },
                )
                var paths = candidatesByHint[orderedHints.first().id].orEmpty()
                    .filter { glyphs[it.glyphIndex].lineId == lineId }
                    .map { candidate ->
                        OrderedPath(
                            cost = candidate.distance.toDouble() /
                                candidate.tolerance.coerceAtLeast(1f).toDouble() +
                                if (candidate.anchorInsideCell) 0.0 else 0.15,
                            candidates = listOf(candidate),
                        )
                    }
                for (hintIndex in 1 until orderedHints.size) {
                    val nextCandidates = candidatesByHint[orderedHints[hintIndex].id].orEmpty()
                        .filter { glyphs[it.glyphIndex].lineId == lineId }
                    val nextPaths = nextCandidates.mapNotNull { candidate ->
                        val currentGlyph = glyphs[candidate.glyphIndex]
                        paths.asSequence().filter { path ->
                            val previousGlyph = glyphs[path.candidates.last().glyphIndex]
                            previousGlyph.inkEnd <= currentGlyph.inkStart + 0.25f
                        }.minByOrNull { it.cost }?.let { previous ->
                            OrderedPath(
                                cost = previous.cost +
                                    candidate.distance.toDouble() /
                                        candidate.tolerance.coerceAtLeast(1f).toDouble() +
                                    if (candidate.anchorInsideCell) 0.0 else 0.15,
                                candidates = previous.candidates + candidate,
                            )
                        }
                    }
                    paths = nextPaths
                    if (paths.isEmpty()) break
                }
                val linePath = paths.minByOrNull { it.cost }
                if (linePath != null && (bestPath == null || linePath.cost < bestPath!!.cost)) {
                    bestPath = linePath
                }
            }

            val resolvedPath = bestPath?.takeIf { it.candidates.size == rowHints.size }
            if (resolvedPath == null) {
                diagnostics += "选中字串联合像素映射失败：无法按原文字顺序分配互不重叠的真实像素字格；停止替换。"
            } else {
                val orderedHints = rowHints.sortedWith(
                    compareBy<VisualCharacterHint> { hint ->
                        val first = glyphs[resolvedPath.candidates.first().glyphIndex].cell.advanceAxis
                        hint.normalizedCenterX * sourceWidth * first.x +
                            hint.normalizedCenterY * sourceHeight * first.y
                    }.thenBy { it.id },
                )
                resolvedPath.candidates.forEachIndexed { index, candidate ->
                    val hint = orderedHints[index]
                    jointAssignments[candidate.glyphIndex] = hint
                    jointlyReservedGlyphIndices += candidate.glyphIndex
                    diagnostics += "选中字串联合映射成功：${hint.text}#${hint.id} -> pixelGlyph#${candidate.glyphIndex}；按同行阅读顺序联合消解锚点冲突。"
                }
            }
        }
    }
    fun ambiguityMargin(candidate: PixelHintCandidate): Float =
        max(1f, min(candidate.tolerance * 0.08f, 2f))

    // First pass: each semantic anchor proposes only its clearly nearest pixel cell.
    // The near-tie threshold is deliberately smaller than the former 2–5 px gate;
    // tiny differences between the nearest and second-nearest cells are common on
    // photographed receipts and should not discard otherwise valid semantic anchors.
    val proposed = candidatesByHint.values.mapNotNull { candidates ->
        val hint = candidates.firstOrNull()?.hint ?: return@mapNotNull null
        if (hint.id in jointlyHandledHintIds) return@mapNotNull null
        val best = candidates.firstOrNull() ?: return@mapNotNull null
        val second = candidates.getOrNull(1)
        val oneContainingCell = candidates.count { it.anchorInsideCell } == 1
        if (second != null &&
            !oneContainingCell &&
            second.distance - best.distance < ambiguityMargin(best)
        ) {
            ambiguousNearestHintIds += best.hint.id
            null
        } else {
            best
        }
    }
    val byGlyph = proposed.filter { it.glyphIndex !in jointlyReservedGlyphIndices }
        .groupBy { it.glyphIndex }
    val assignments = LinkedHashMap<Int, VisualCharacterHint>()
    assignments.putAll(jointAssignments)
    val ambiguousCollisionHintIds = mutableSetOf<Int>()
    var collisionGlyphCount = 0

    // Second pass: resolve collisions globally so one pixel cell can own at most one
    // semantic label. A near-equal collision is rejected instead of guessing.
    byGlyph.toSortedMap().forEach { (glyphIndex, candidates) ->
        val ordered = candidates.sortedWith(
            compareByDescending<PixelHintCandidate> { it.hint.id in diagnosticHintIds }
                .thenByDescending { it.anchorInsideCell }
                .thenBy { it.distance }
                .thenByDescending { it.hint.confidence }
                .thenBy { it.hint.id },
        )
        val best = ordered.first()
        val second = ordered.getOrNull(1)
        val bothAreSelectedTargets = second != null &&
            best.hint.id in diagnosticHintIds &&
            second.hint.id in diagnosticHintIds
        val neitherIsSelectedTarget = second != null &&
            best.hint.id !in diagnosticHintIds &&
            second.hint.id !in diagnosticHintIds
        if (second != null &&
            (bothAreSelectedTargets || neitherIsSelectedTarget) &&
            second.distance - best.distance < ambiguityMargin(best)
        ) {
            collisionGlyphCount++
            candidates.forEach { ambiguousCollisionHintIds += it.hint.id }
            candidates.forEach { candidate ->
                if (candidate.hint.id in diagnosticHintIds) {
                    diagnostics += "视觉锚点冲突：多个语义标签以近似距离落到同一像素字格，均未绑定。"
                }
            }
            return@forEach
        }
        assignments[glyphIndex] = best.hint
    }

    diagnosticHintIds.forEach { id ->
        val hint = validHints.firstOrNull { it.id == id } ?: return@forEach
        val assigned = assignments.entries.firstOrNull { it.value.id == id }
        if (assigned != null) {
            diagnostics += "视觉目标映射成功：" + hint.text + "#" + id +
                " -> pixelGlyph#" + assigned.key + "；字形边界由像素扫描生成。"
        } else {
            val preview = candidatesByHint[id].orEmpty().take(3).joinToString(" | ") {
                "glyph#" + it.glyphIndex + " distance=" +
                    java.lang.String.format(java.util.Locale.ROOT, "%.2f", it.distance) +
                    "/" + java.lang.String.format(java.util.Locale.ROOT, "%.2f", it.tolerance)
            }
            val reason = when {
                candidatesByHint[id].isNullOrEmpty() -> "没有候选像素字格"
                id in ambiguousNearestHintIds -> "最近像素字格之间距离接近"
                id in ambiguousCollisionHintIds -> "与其它语义标签争用同一像素字格"
                else -> "候选像素字格被更明确的语义标签占用"
            }
            diagnostics += "视觉目标未能唯一对应像素字格：" + hint.text + "#" + id +
                "；原因=" + reason + "；最近候选=" + preview +
                "；拒绝使用模型坐标作为字形边界。"
        }
    }

    val ambiguous = validHints.size - assignments.size
    diagnostics += "语义锚点一对一映射：有效锚点=" + validHints.size +
        "；像素字格锚点=" + glyphAnchors.size +
        "；无候选=" + noCandidateHintCount +
        "；锚点近似等距=" + ambiguousNearestHintIds.size +
        "；字格争用冲突=" + collisionGlyphCount +
        "；唯一映射=" + assignments.size +
        "；未映射/歧义=" + ambiguous +
        "；独立像素字格=" + glyphs.size +
        "；空间桶尺寸=" + bucketSize.toInt() + "px" +
        "；模型坐标仅作为中心点搜索锚点。"

    return PixelSemanticAssociationResult(
        glyphs = glyphs,
        labelsByGlyphIndex = assignments,
        ambiguousCharacterLabels = ambiguous,
    )
}

/** PixelTextScanner runs over the untouched image before any visual hint is attached. */
internal fun scanPixelTextAndAssociateVisualHints(
    source: Bitmap,
    visualHints: List<VisualCharacterHint>,
    diagnostics: MutableList<String>,
    diagnosticHintIds: Set<Int> = emptySet(),
): PythonReferencePixelScan {
    val pixelCount = source.width.toLong() * source.height
    require(pixelCount in 1..Int.MAX_VALUE.toLong()) {
        "PIXEL_TEXT_BATCH_SCAN_IMAGE_SIZE_INVALID"
    }
    val labels = IntArray(pixelCount.toInt())
    val protectedStats = IntArray(5)
    val protectedCenter = FloatArray(2)
    val pixelGlyphs = scanWholeImageForGlyphs(
        source = source,
        diagnostics = diagnostics,
        pixelLabelImageOut = labels,
        protectedComponentStatsOut = protectedStats,
        protectedComponentCenterOut = protectedCenter,
    )
    require(pixelGlyphs.isNotEmpty()) { "PIXEL_TEXT_SCANNER_RETURNED_NO_GLYPHS" }

    val association = associateVisualHintsWithPixelGlyphs(
        glyphs = pixelGlyphs,
        hints = visualHints,
        sourceWidth = source.width,
        sourceHeight = source.height,
        diagnostics = diagnostics,
        diagnosticHintIds = diagnosticHintIds,
    )

    val hasProtectedPixels = protectedStats[4] > 0
    val protectedLabel = if (hasProtectedPixels) association.glyphs.size + 1 else null
    val rows = association.glyphs.size + 1 + if (hasProtectedPixels) 1 else 0
    val stats = IntArray(rows * 5)
    val centers = FloatArray(rows * 2)

    association.glyphs.forEachIndexed { glyphIndex, glyph ->
        val ink = glyph.cell.sourceInkPixelIndices
        require(ink.isNotEmpty()) { "PIXEL_TEXT_BATCH_GLYPH_HAS_NO_SOURCE_PIXELS: $glyphIndex" }
        var left = source.width
        var top = source.height
        var right = -1
        var bottom = -1
        var sumX = 0.0
        var sumY = 0.0
        val componentLabel = glyphIndex + 1
        ink.forEach { index ->
            require(index in labels.indices && labels[index] == componentLabel) {
                "PIXEL_TEXT_BATCH_LABEL_IMAGE_MISMATCH: glyph=$glyphIndex index=$index"
            }
            val x = index % source.width
            val y = index / source.width
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x + 1)
            bottom = maxOf(bottom, y + 1)
            sumX += x + 0.5
            sumY += y + 0.5
        }
        val offset = componentLabel * 5
        stats[offset] = left
        stats[offset + 1] = top
        stats[offset + 2] = right - left
        stats[offset + 3] = bottom - top
        stats[offset + 4] = ink.size
        centers[componentLabel * 2] = (sumX / ink.size).toFloat()
        centers[componentLabel * 2 + 1] = (sumY / ink.size).toFloat()
    }

    if (protectedLabel != null) {
        require(protectedLabel < rows) { "PIXEL_TEXT_PROTECTED_COMPONENT_LABEL_OUT_OF_RANGE" }
        protectedStats.copyInto(stats, protectedLabel * 5)
        protectedCenter.copyInto(centers, protectedLabel * 2)
        diagnostics += "原图前景保护区：保留未归入编辑字形的源图前景像素=" +
            protectedStats[4] + "；不作为目标或供体字形。"
    }

    val componentLabelByHintId = LinkedHashMap<Int, Int>()
    val pixelCharactersByHintId = LinkedHashMap<Int, ReplacementPixelCharacter>()
    association.labelsByGlyphIndex.forEach { (glyphIndex, hint) ->
        val glyph = association.glyphs[glyphIndex]
        val componentLabel = glyphIndex + 1
        componentLabelByHintId[hint.id] = componentLabel
        pixelCharactersByHintId[hint.id] = ReplacementPixelCharacter(
            id = hint.id,
            text = hint.text,
            quadrilateral = pixelCellQuadrilateral(glyph.cell),
            confidence = hint.confidence,
            isVertical = glyph.cell.isVertical,
            regionId = glyph.lineId,
        )
    }

    val batchScan = PythonReferenceBatchScan(
        thresholdBlockSize = 25,
        imageWidth = source.width,
        imageHeight = source.height,
        labels = labels,
        componentStats = stats,
        componentCenters = centers,
        componentRows = rows,
        componentLabelByHintId = componentLabelByHintId,
        pixelCharactersByHintId = pixelCharactersByHintId,
    )
    diagnostics += "Python 输入标签由 PixelTextScanner 的完整源图扫描生成；视觉模型只提供中心点与字符语义。"

    val validCount = visualHints.count {
        it.text.isNotBlank() && singleGrapheme(it.text) != null
    }

    return PythonReferencePixelScan(
        glyphs = association.glyphs,
        batchScan = batchScan,
        labelsByGlyphIndex = association.labelsByGlyphIndex,
        componentCount = association.glyphs.size,
        validLabelCount = validCount,
        matchedLabelCount = association.labelsByGlyphIndex.size,
        ambiguousLabelCount = association.ambiguousCharacterLabels,
        lineCount = association.glyphs.map { it.lineId }.distinct().size,
    )
}
