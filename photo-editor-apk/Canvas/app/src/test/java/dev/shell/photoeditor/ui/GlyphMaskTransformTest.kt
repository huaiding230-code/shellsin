package dev.shell.photoeditor.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class GlyphMaskTransformTest {
    @Test
    fun globalTargetAdvanceIsConvertedToPatchLocalCoordinates() {
        val patchLocal = globalAdvanceProjectionToPatchLocal(
            globalProjection = 715f,
            patchOffsetX = 702f,
            patchOffsetY = 1520f,
            advanceAxisX = 1f,
            advanceAxisY = 0f,
        )
        assertEquals(13f, patchLocal, 0.0001f)
    }

    @Test
    fun rotatedGlobalTargetAdvanceUsesPatchOriginProjection() {
        val radians = Math.toRadians(2.0)
        val axisX = kotlin.math.cos(radians).toFloat()
        val axisY = kotlin.math.sin(radians).toFloat()
        val patchX = 702f
        val patchY = 1520f
        val expectedLocal = 23f
        val global = patchX * axisX + patchY * axisY + expectedLocal
        assertEquals(
            expectedLocal,
            globalAdvanceProjectionToPatchLocal(global, patchX, patchY, axisX, axisY),
            0.0001f,
        )
    }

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
    fun androidBitmapCanvasDrawsCroppedGlyphAtPatchCoordinates() {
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

        val source = Bitmap.createBitmap(13, 26, Bitmap.Config.ARGB_8888)
        val sourcePixels = IntArray(13 * 26)
        // A solid, asymmetric test glyph gives the canvas a distinctive shape to copy.
        for (y in 4..21) {
            for (x in 3..9) {
                if (x <= 5 || y <= 7 || y >= 18 || (x == 9 && y in 12..15)) {
                    sourcePixels[y * 13 + x] = 0xFFFFFFFF.toInt()
                }
            }
        }
        source.setPixels(sourcePixels, 0, 13, 0, 0, 13, 26)

        val output = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val matrix = Matrix().apply { setValues(values) }
        Canvas(output).drawBitmap(source, matrix, Paint())

        // Verify the actual Android Bitmap/Canvas path, not only the matrix numbers.
        for (y in 0 until 26) {
            for (x in 0 until 13) {
                val expected = source.getPixel(x, y)
                val actual = output.getPixel(x + 13, y)
                assertEquals(
                    String.format(
                        "Bitmap/Canvas mismatch at source (%d,%d), destination (%d,%d): expected=0x%08X, actual=0x%08X",
                        x, y, x + 13, y, expected, actual,
                    ),
                    expected,
                    actual,
                )
            }
        }
        assertTrue(output.getPixel(16, 10) ushr 24 > 0)
        assertEquals(0, output.getPixel(3, 10) ushr 24)
        source.recycle()
        output.recycle()
    }

    @Test
    fun directBitmapPixelCopyClipsOnlyTransparentPadding() {
        val sourceWidth = 20
        val sourceHeight = 12
        val source = Bitmap.createBitmap(
            sourceWidth,
            sourceHeight,
            Bitmap.Config.ARGB_8888,
        )
        val sourcePixels = IntArray(sourceWidth * sourceHeight)
        for (y in 2..9) {
            for (x in 3..17) {
                val alpha = ((x * 13 + y * 17) % 255) + 1
                sourcePixels[y * sourceWidth + x] = (alpha shl 24) or 0x00FFFFFF
            }
        }
        source.setPixels(sourcePixels, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight)

        val destination = Bitmap.createBitmap(16, 10, Bitmap.Config.ARGB_8888)
        val clipped = copyBitmapPixelsExact(
            source = source,
            destination = destination,
            destinationLeft = -2,
            destinationTop = -1,
        )
        assertEquals(20 * 12 - 16 * 10, clipped)

        for (y in 0 until destination.height) {
            for (x in 0 until destination.width) {
                val sourceX = x + 2
                val sourceY = y + 1
                val expected = source.getPixel(sourceX, sourceY)
                assertEquals(
                    "Unexpected pixel at destination ($x,$y)",
                    expected,
                    destination.getPixel(x, y),
                )
            }
        }
        source.recycle()
        destination.recycle()
    }

    @Test(expected = IllegalArgumentException::class)
    fun directBitmapPixelCopyRejectsVisibleInkOutsideDestination() {
        val source = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        source.setPixel(0, 0, 0x80FFFFFF.toInt())
        val destination = Bitmap.createBitmap(6, 6, Bitmap.Config.ARGB_8888)
        copyBitmapPixelsExact(
            source = source,
            destination = destination,
            destinationLeft = -1,
            destinationTop = 0,
        )
        source.recycle()
        destination.recycle()
    }

    @Test
    fun directBitmapPixelCopyPreservesEveryAntialiasAlphaValue() {
        val sourceWidth = 16
        val sourceHeight = 30
        val source = Bitmap.createBitmap(
            sourceWidth,
            sourceHeight,
            Bitmap.Config.ARGB_8888,
        )
        val sourcePixels = IntArray(sourceWidth * sourceHeight) { index ->
            val alphaValues = intArrayOf(0, 1, 2, 3, 7, 16, 32, 64, 96, 127, 128, 192, 224, 254, 255)
            val alpha = alphaValues[index % alphaValues.size]
            (alpha shl 24) or 0x00FFFFFF
        }
        source.setPixels(
            sourcePixels,
            0,
            sourceWidth,
            0,
            0,
            sourceWidth,
            sourceHeight,
        )

        val destination = Bitmap.createBitmap(40, 48, Bitmap.Config.ARGB_8888)
        copyBitmapPixelsExact(
            source = source,
            destination = destination,
            destinationLeft = 13,
            destinationTop = 5,
        )

        val expected = IntArray(sourceWidth * sourceHeight)
        val actual = IntArray(sourceWidth * sourceHeight)
        source.getPixels(expected, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight)
        destination.getPixels(actual, 0, sourceWidth, 13, 5, sourceWidth, sourceHeight)
        assertArrayEquals(
            "Direct Bitmap copy must retain every source ARGB/antialias value",
            expected,
            actual,
        )
        assertEquals(0, destination.getPixel(0, 0) ushr 24)
        assertEquals(0, destination.getPixel(39, 47) ushr 24)

        source.recycle()
        destination.recycle()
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
