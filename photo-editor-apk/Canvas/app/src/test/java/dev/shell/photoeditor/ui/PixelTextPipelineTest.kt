package dev.shell.photoeditor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PixelTextPipelineTest {
    @Test
    fun selectedAdjacentOcrAnchorsAreJointlyAssignedToDistinctOrderedPixelCells() {
        fun glyph(minX: Float, maxX: Float, start: Float, ink: IntArray) = ScannedImageGlyph(
            cell = GlyphSampleCell(
                cropBounds = IntRect(minX.toInt(), 0, maxX.toInt(), 20),
                advanceAxis = Offset(1f, 0f),
                crossAxis = Offset(0f, 1f),
                minAdvance = minX,
                maxAdvance = maxX,
                minCross = 0f,
                maxCross = 20f,
                isVertical = false,
                sourceInkPixelIndices = ink,
            ),
            lineId = 7,
            inkStart = start,
            inkEnd = start + (maxX - minX),
        )

        val glyphs = listOf(
            glyph(0f, 20f, 0f, intArrayOf(502, 503, 602, 603, 702, 703)),
            glyph(20f, 40f, 20f, intArrayOf(522, 523, 622, 623, 722, 723)),
        )
        val hints = listOf(
            VisualCharacterHint(1, "2", 0.29f, 0.20f, 0.99f, "金额26", 11),
            VisualCharacterHint(2, "6", 0.30f, 0.20f, 0.99f, "金额26", 11),
        )
        val diagnostics = mutableListOf<String>()

        val result = associateVisualHintsWithPixelGlyphs(
            glyphs = glyphs,
            hints = hints,
            sourceWidth = 100,
            sourceHeight = 50,
            diagnostics = diagnostics,
            diagnosticHintIds = setOf(1, 2),
        )

        assertEquals(2, result.labelsByGlyphIndex.size)
        assertEquals(1, result.labelsByGlyphIndex[0]?.id)
        assertEquals(2, result.labelsByGlyphIndex[1]?.id)
    }
}
