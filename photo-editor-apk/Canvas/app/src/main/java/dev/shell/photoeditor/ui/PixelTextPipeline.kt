/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import kotlin.math.max

/**
 * This stage attaches the OCR meaning to completed pixel glyphs. It must never
 * split, merge, expand, resize, reorient or change the output of PixelTextScanner.
 */
internal data class PixelSemanticAssociationResult(
    val glyphs: List<ScannedImageGlyph>,
    val labelsByGlyphIndex: Map<Int, OcrCharacterRegion>,
    val splitMergedPixelRuns: Int,
    val recoveredCharacterLabels: Int,
    val ambiguousCharacterLabels: Int,
)

private data class PixelLabelCandidate(
    val label: OcrCharacterRegion,
    val glyphIndex: Int,
    val distance: Float,
)

/** Match an OCR label to an existing cell; never use OCR geometry as that cell. */
internal fun associateOcrLabelsWithPixelGlyphs(
    glyphs: List<ScannedImageGlyph>,
    ocrCharacters: List<OcrCharacterRegion>,
    sourceWidth: Int,
    sourceHeight: Int,
    diagnostics: MutableList<String>,
    diagnosticOcrIds: Set<Int> = emptySet(),
): PixelSemanticAssociationResult {
    val validLabels = ocrCharacters
        .filter {
            it.quadrilateral.size == 4 &&
                singleGrapheme(it.text) != null &&
                !it.text.isBlank()
        }
        .distinctBy { it.id }

    val candidatesByLabel = validLabels.associate { label ->
        val anchor = Offset(
            label.quadrilateral.sumOf { it.x.toDouble() }.toFloat() / 4f,
            label.quadrilateral.sumOf { it.y.toDouble() }.toFloat() / 4f,
        )
        val candidates = glyphs.indices.mapNotNull { glyphIndex ->
            val cell = glyphs[glyphIndex].cell
            val inkBounds = cell.sourceInkBounds(sourceWidth, sourceHeight)
                ?: return@mapNotNull null
            if (cell.sourceInkPixelIndices.size < 3 ||
                inkBounds.width < 2 || inkBounds.height < 3
            ) return@mapNotNull null

            val distance = ocrAnchorDistanceToPixelCell(anchor, cell)
            val spanAlong = (cell.maxAdvance - cell.minAdvance).coerceAtLeast(1f)
            val spanCross = (cell.maxCross - cell.minCross).coerceAtLeast(1f)
            val tolerance = max(16f, max(spanAlong * 0.85f, spanCross * 1.15f))
            if (distance <= tolerance) PixelLabelCandidate(label, glyphIndex, distance) else null
        }.sortedWith(
            compareBy<PixelLabelCandidate> { it.distance }
                .thenBy { it.glyphIndex },
        )
        label.id to candidates
    }

    val proposed = candidatesByLabel.values.mapNotNull { candidates ->
        val best = candidates.firstOrNull() ?: return@mapNotNull null
        val second = candidates.getOrNull(1)
        if (second != null && second.distance - best.distance < 0.75f) null else best
    }
    val byGlyph = proposed.groupBy { it.glyphIndex }
    val assignments = LinkedHashMap<Int, OcrCharacterRegion>()

    byGlyph.toSortedMap().forEach { (glyphIndex, candidates) ->
        val ordered = candidates.sortedWith(
            compareBy<PixelLabelCandidate> { it.distance }
                .thenByDescending { it.label.confidence }
                .thenBy { it.label.id },
        )
        val best = ordered.first()
        val second = ordered.getOrNull(1)
        if (second != null && second.distance - best.distance < 0.75f) {
            candidates.forEach { candidate ->
                if (candidate.label.id in diagnosticOcrIds) {
                    diagnostics += "OCR 标签冲突：多个文字标签映射到同一像素字格；均未绑定，未改变像素分割。"
                }
            }
            return@forEach
        }
        assignments[glyphIndex] = best.label
    }

    val ambiguous = validLabels.size - assignments.size
    diagnosticOcrIds.forEach { id ->
        val label = validLabels.firstOrNull { it.id == id } ?: return@forEach
        val assigned = assignments.entries.firstOrNull { it.value.id == id }
        if (assigned != null) {
            diagnostics += "选中字符标签映射成功：" + label.text + "#" + id +
                " -> pixelGlyph#" + assigned.key + "；字形由像素扫描独立生成。"
        } else {
            diagnostics += "选中字符标签未能唯一映射：" + label.text + "#" + id +
                "；像素分割保持不变，拒绝使用 OCR 数量拆分或合并字形。"
        }
    }
    diagnostics += "OCR 语义映射：有效标签=" + validLabels.size +
        "；唯一关联=" + assignments.size +
        "；未关联/歧义=" + ambiguous +
        "；独立像素字格=" + glyphs.size +
        "；关联阶段未改变任何像素边界、方向、行列或字符间隔。"

    return PixelSemanticAssociationResult(
        glyphs = glyphs,
        labelsByGlyphIndex = assignments,
        splitMergedPixelRuns = 0,
        recoveredCharacterLabels = 0,
        ambiguousCharacterLabels = ambiguous,
    )
}

/**
 * Pixel-only segmentation runs first. OCR is not passed into PixelTextScanner.
 * The optional labels are attached only after all pixel glyph geometry exists.
 */
internal fun scanPixelTextAndAssociateOcrLabels(
    source: Bitmap,
    ocrCharacters: List<OcrCharacterRegion>,
    diagnostics: MutableList<String>,
    diagnosticOcrIds: Set<Int> = emptySet(),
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

    val association = associateOcrLabelsWithPixelGlyphs(
        glyphs = pixelGlyphs,
        ocrCharacters = ocrCharacters,
        sourceWidth = source.width,
        sourceHeight = source.height,
        diagnostics = diagnostics,
        diagnosticOcrIds = diagnosticOcrIds,
    )

    val hasProtectedPixels = protectedStats[4] > 0
    val protectedLabel = if (hasProtectedPixels) association.glyphs.size + 1 else null
    val rows = association.glyphs.size + 1 + if (hasProtectedPixels) 1 else 0
    val stats = IntArray(rows * 5)
    val centers = FloatArray(rows * 2)

    association.glyphs.forEachIndexed { glyphIndex, glyph ->
        val ink = glyph.cell.sourceInkPixelIndices
        require(ink.isNotEmpty()) {
            "PIXEL_TEXT_BATCH_GLYPH_HAS_NO_SOURCE_PIXELS: " + glyphIndex
        }
        var left = source.width
        var top = source.height
        var right = -1
        var bottom = -1
        var sumX = 0.0
        var sumY = 0.0
        val componentLabel = glyphIndex + 1
        ink.forEach { index ->
            require(index in labels.indices && labels[index] == componentLabel) {
                "PIXEL_TEXT_BATCH_LABEL_IMAGE_MISMATCH: glyph=" + glyphIndex +
                    " index=" + index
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
        val offset = protectedLabel * 5
        protectedStats.copyInto(stats, offset)
        protectedCenter.copyInto(centers, protectedLabel * 2)
        diagnostics += "原图前景保护区：保留未归入编辑字形的源图前景像素=" +
            protectedStats[4] + "；不作为 OCR 字符或供体。"
    }

    val componentLabelByOcrId = LinkedHashMap<Int, Int>()
    val pixelCharactersByOcrId = LinkedHashMap<Int, OcrCharacterRegion>()
    association.labelsByGlyphIndex.forEach { (glyphIndex, ocr) ->
        val glyph = association.glyphs[glyphIndex]
        val componentLabel = glyphIndex + 1
        componentLabelByOcrId[ocr.id] = componentLabel
        pixelCharactersByOcrId[ocr.id] = OcrCharacterRegion(
            id = ocr.id,
            text = ocr.text,
            quadrilateral = pixelCellQuadrilateral(glyph.cell),
            confidence = ocr.confidence,
            isVertical = glyph.cell.isVertical,
            regionId = ocr.regionId,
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
        componentLabelByOcrId = componentLabelByOcrId,
        pixelCharactersByOcrId = pixelCharactersByOcrId,
    )
    diagnostics += "批处理像素标签来自 PixelTextScanner 已完成的源图字格；OCR 只提供文字 ID 映射。"

    val validCount = ocrCharacters.count {
        it.quadrilateral.size == 4 && singleGrapheme(it.text) != null && !it.text.isBlank()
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
