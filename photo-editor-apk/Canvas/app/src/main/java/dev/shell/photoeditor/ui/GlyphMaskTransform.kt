package dev.shell.photoeditor.ui

import android.graphics.Bitmap

/**
 * Geometry needed to map a cropped source glyph bitmap into the repaired
 * destination patch. All source origin values are in original-image space;
 * target anchors are already expressed in destination-patch space.
 */
internal data class GlyphMaskTransformSpec(
    val scaleAdvance: Float,
    val scaleCross: Float,
    val targetAdvanceX: Float,
    val targetAdvanceY: Float,
    val targetCrossX: Float,
    val targetCrossY: Float,
    val sourceAdvanceX: Float,
    val sourceAdvanceY: Float,
    val sourceCrossX: Float,
    val sourceCrossY: Float,
    val cropOriginX: Float,
    val cropOriginY: Float,
    val sourceCenterAdvance: Float,
    val sourceAnchorCross: Float,
    val targetCenterAdvance: Float,
    val targetAnchorCross: Float,
)

/**
 * Converts a projection measured in original-image coordinates to the
 * corresponding coordinate in a cropped destination patch.
 */
internal fun globalAdvanceProjectionToPatchLocal(
    globalProjection: Float,
    patchOffsetX: Float,
    patchOffsetY: Float,
    advanceAxisX: Float,
    advanceAxisY: Float,
): Float = globalProjection -
    (patchOffsetX * advanceAxisX + patchOffsetY * advanceAxisY)

/**
 * Returns the Android Matrix 3x3 values for a cropped source bitmap.
 *
 * The source Bitmap starts at local (0,0), even though its crop origin is
 * non-zero in the original image. The translation is therefore the mapped
 * destination position of that crop origin, not the translation of a matrix
 * operating directly on original-image coordinates.
 */
internal fun buildCroppedGlyphMaskTransformValues(
    spec: GlyphMaskTransformSpec,
): FloatArray {
    val a = spec.scaleAdvance * spec.targetAdvanceX * spec.sourceAdvanceX +
        spec.scaleCross * spec.targetCrossX * spec.sourceCrossX
    val b = spec.scaleAdvance * spec.targetAdvanceX * spec.sourceAdvanceY +
        spec.scaleCross * spec.targetCrossX * spec.sourceCrossY
    val c = spec.scaleAdvance * spec.targetAdvanceY * spec.sourceAdvanceX +
        spec.scaleCross * spec.targetCrossY * spec.sourceCrossX
    val d = spec.scaleAdvance * spec.targetAdvanceY * spec.sourceAdvanceY +
        spec.scaleCross * spec.targetCrossY * spec.sourceCrossY

    val originAdvance = spec.cropOriginX * spec.sourceAdvanceX +
        spec.cropOriginY * spec.sourceAdvanceY
    val originCross = spec.cropOriginX * spec.sourceCrossX +
        spec.cropOriginY * spec.sourceCrossY
    val mappedOriginAdvance = spec.targetCenterAdvance +
        (originAdvance - spec.sourceCenterAdvance) * spec.scaleAdvance
    val mappedOriginCross = spec.targetAnchorCross +
        (originCross - spec.sourceAnchorCross) * spec.scaleCross

    val localTranslationX = mappedOriginAdvance * spec.targetAdvanceX +
        mappedOriginCross * spec.targetCrossX
    val localTranslationY = mappedOriginAdvance * spec.targetAdvanceY +
        mappedOriginCross * spec.targetCrossY

    return floatArrayOf(
        a, b, localTranslationX,
        c, d, localTranslationY,
        0f, 0f, 1f,
    )
}

/**
 * Copies a same-size glyph bitmap region through Android's pixel API without
 * Canvas rasterization, filtering, or alpha blending. The caller supplies an
 * integer destination offset and performs a read-back audit after this write.
 */
internal fun copyBitmapPixelsExact(
    source: Bitmap,
    destination: Bitmap,
    destinationLeft: Int,
    destinationTop: Int,
) {
    require(!source.isRecycled && !destination.isRecycled) {
        "Cannot copy a recycled glyph bitmap"
    }
    require(source.width > 0 && source.height > 0) {
        "Source glyph bitmap must not be empty"
    }
    require(
        destinationLeft >= 0 &&
            destinationTop >= 0 &&
            destinationLeft + source.width <= destination.width &&
            destinationTop + source.height <= destination.height
    ) {
        "Source glyph bitmap does not fit inside the destination patch"
    }

    val pixels = IntArray(source.width * source.height)
    source.getPixels(
        pixels,
        0,
        source.width,
        0,
        0,
        source.width,
        source.height,
    )
    destination.setPixels(
        pixels,
        0,
        source.width,
        destinationLeft,
        destinationTop,
        source.width,
        source.height,
    )
}
