/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import kotlin.math.hypot
import kotlin.math.max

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
)

private fun sourceInkCentroid(cell: GlyphSampleCell, width: Int): Offset {
    require(cell.sourceInkPixelIndices.isNotEmpty()) { "PIXEL_GLYPH_HAS_NO_INK_PIXELS" }
    var sumX = 0.0
    var sumY = 0.0
    cell.sourceInkPixelIndices.forEach { index ->
        require(index >= 0) { "PIXEL_GLYPH_HAS_NEGATIVE_SOURCE_INDEX" }
        sumX += index % width + 0.5
        sumY += index / width + 0.5
    }
    return Offset(
        (sumX / cell.sourceInkPixelIndices.size).toFloat(),
        (sumY / cell.sourceInkPixelIndices.size).toFloat(),
    )
}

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

    val candidatesByHint = validHints.associate { hint ->
        val anchor = Offset(
            hint.normalizedCenterX * sourceWidth,
            hint.normalizedCenterY * sourceHeight,
        )
        val candidates = glyphs.indices.mapNotNull { glyphIndex ->
            val cell = glyphs[glyphIndex].cell
            val inkBounds = cell.sourceInkBounds(sourceWidth, sourceHeight)
                ?: return@mapNotNull null
            if (cell.sourceInkPixelIndices.size < 3 ||
                inkBounds.width < 2 || inkBounds.height < 3
            ) return@mapNotNull null

            val center = sourceInkCentroid(cell, sourceWidth)
            val distance = hypot(center.x - anchor.x, center.y - anchor.y)
            val spanAlong = (cell.maxAdvance - cell.minAdvance).coerceAtLeast(1f)
            val spanCross = (cell.maxCross - cell.minCross).coerceAtLeast(1f)
            val tolerance = max(14f, max(spanAlong, spanCross) * 1.35f)
            if (distance <= tolerance) {
                PixelHintCandidate(hint, glyphIndex, distance, tolerance)
            } else null
        }.sortedWith(compareBy<PixelHintCandidate> { it.distance }.thenBy { it.glyphIndex })
        hint.id to candidates
    }

    val proposed = candidatesByHint.values.mapNotNull { candidates ->
        val best = candidates.firstOrNull() ?: return@mapNotNull null
        val second = candidates.getOrNull(1)
        val ambiguityMargin = max(2f, minOf(best.tolerance * 0.12f, 5f))
        if (second != null && second.distance - best.distance < ambiguityMargin) null else best
    }
    val byGlyph = proposed.groupBy { it.glyphIndex }
    val assignments = LinkedHashMap<Int, VisualCharacterHint>()

    byGlyph.toSortedMap().forEach { (glyphIndex, candidates) ->
        val ordered = candidates.sortedWith(
            compareBy<PixelHintCandidate> { it.distance }
                .thenByDescending { it.hint.confidence }
                .thenBy { it.hint.id },
        )
        val best = ordered.first()
        val second = ordered.getOrNull(1)
        val ambiguityMargin = max(2f, minOf(best.tolerance * 0.12f, 5f))
        if (second != null && second.distance - best.distance < ambiguityMargin) {
            candidates.forEach { candidate ->
                if (candidate.hint.id in diagnosticHintIds) {
                    diagnostics += "视觉锚点冲突：多个语义目标落到同一像素字格，均未绑定。"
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
            diagnostics += "视觉目标未能唯一对应像素字格：" + hint.text + "#" + id +
                "；拒绝使用模型坐标作为字形边界。"
        }
    }

    val ambiguous = validHints.size - assignments.size
    diagnostics += "语义锚点映射：有效锚点=" + validHints.size +
        "；唯一映射=" + assignments.size +
        "；未映射/歧义=" + ambiguous +
        "；独立像素字格=" + glyphs.size +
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
