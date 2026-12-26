package dev.shell.photoeditor.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class GlyphMaskTransformTest {
    @Test
    fun largeReceiptCropOriginMapsIntoTheDestinationPatch() {
        val values = buildCroppedGlyphMaskTransformValues(
            GlyphMaskTransformSpec(
                scaleAdvance = 1f,
                scaleCross = 1f,
                targetAdvanceX = 1f,
                targetAdvanceY = 0f,
                targetCrossX = 0f,
                targetCrossY = 1f,
                sourceAdvanceX = 1f,
                sourceAdvanceY = 0f,
                sourceCrossX = 0f,
                sourceCrossY = 1f,
                cropOriginX = 731f,
                cropOriginY = 1525f,
                sourceCenterAdvance = 737f,
                sourceAnchorCross = 1551f,
                targetCenterAdvance = 19f,
                targetAnchorCross = 26f,
            )
        )

        // The local bitmap origin (0,0) represents source-image point (731,1525).
        // It must map to the patch at (13,0), not to an off-canvas global coordinate.
        assertEquals(1f, values[0], 0.0001f)
        assertEquals(0f, values[1], 0.0001f)
        assertEquals(13f, values[2], 0.0001f)
        assertEquals(0f, values[3], 0.0001f)
        assertEquals(1f, values[4], 0.0001f)
        assertEquals(0f, values[5], 0.0001f)

        // A source glyph pixel at local (6,26) lands at the intended patch point.
        assertEquals(19f, values[0] * 6f + values[1] * 26f + values[2], 0.0001f)
        assertEquals(26f, values[3] * 6f + values[4] * 26f + values[5], 0.0001f)
    }

    @Test
    fun rotatedCropUsesTheSameGlobalToPatchMappingForEveryPixel() {
        val angle = Math.toRadians(7.5)
        val sourceAdvanceX = kotlin.math.cos(angle).toFloat()
        val sourceAdvanceY = kotlin.math.sin(angle).toFloat()
        val sourceCrossX = -sourceAdvanceY
        val sourceCrossY = sourceAdvanceX

        val targetAngle = Math.toRadians(2.0)
        val targetAdvanceX = kotlin.math.cos(targetAngle).toFloat()
        val targetAdvanceY = kotlin.math.sin(targetAngle).toFloat()
        val targetCrossX = -targetAdvanceY
        val targetCrossY = targetAdvanceX

        val originX = 715f
        val originY = 1524f
        val centerX = originX + 8.5f
        val centerY = originY + 13.0f
        val baselineX = originX + 8.5f
        val baselineY = originY + 26.0f
        val sourceCenterAdvance =
            centerX * sourceAdvanceX + centerY * sourceAdvanceY
        val sourceAnchorCross =
            baselineX * sourceCrossX + baselineY * sourceCrossY

        val spec = GlyphMaskTransformSpec(
            scaleAdvance = 0.96f,
            scaleCross = 0.96f,
            targetAdvanceX = targetAdvanceX,
            targetAdvanceY = targetAdvanceY,
            targetCrossX = targetCrossX,
            targetCrossY = targetCrossY,
            sourceAdvanceX = sourceAdvanceX,
            sourceAdvanceY = sourceAdvanceY,
            sourceCrossX = sourceCrossX,
            sourceCrossY = sourceCrossY,
            cropOriginX = originX,
            cropOriginY = originY,
            sourceCenterAdvance = sourceCenterAdvance,
            sourceAnchorCross = sourceAnchorCross,
            targetCenterAdvance = 22f,
            targetAnchorCross = 31f,
        )
        val values = buildCroppedGlyphMaskTransformValues(spec)

        val localX = 3.25f
        val localY = 17.5f
        val globalX = originX + localX
        val globalY = originY + localY
        val sourceAdvance =
            globalX * sourceAdvanceX + globalY * sourceAdvanceY
        val sourceCross =
            globalX * sourceCrossX + globalY * sourceCrossY
        val expectedAdvance =
            spec.targetCenterAdvance +
                (sourceAdvance - spec.sourceCenterAdvance) * spec.scaleAdvance
        val expectedCross =
            spec.targetAnchorCross +
                (sourceCross - spec.sourceAnchorCross) * spec.scaleCross
        val expectedX =
            targetAdvanceX * expectedAdvance + targetCrossX * expectedCross
        val expectedY =
            targetAdvanceY * expectedAdvance + targetCrossY * expectedCross

        val actualX = values[0] * localX + values[1] * localY + values[2]
        val actualY = values[3] * localX + values[4] * localY + values[5]
        assertEquals(expectedX, actualX, 0.0005f)
        assertEquals(expectedY, actualY, 0.0005f)
    }
}
