/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.models

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect

/**
 * Full source-character archive captured before inpainting.
 *
 * originalCrop preserves the exact source pixels. The masks and metrics are a diagnostic and
 * rendering record: they let us distinguish acquisition errors from cleanup and redraw errors.
 * All geometric and pixel measurements are expressed in original-image pixels unless named local.
 */
data class TextCharacterSnapshot(
    val schemaVersion: Int,
    val originalText: String,

    // Original source image and character geometry.
    val sourceImageWidthPx: Int,
    val sourceImageHeightPx: Int,
    val sourceBounds: IntRect,
    val bounds: IntRect,
    val quadrilateral: List<Offset>,
    val sourceCenter: Offset,
    val cropOffset: IntOffset,
    val cropWidthPx: Int,
    val cropHeightPx: Int,
    val originalCrop: ImageBitmap,

    // Pixel-exact source glyph information, indexed by cropWidthPx * cropHeightPx.
    // 0 / 255 solid mask; edgeCoverage stores the measured edge coverage in 0..255.
    val sourceInkMask: ByteArray,
    val sourceEdgeCoverage: ByteArray,
    val sourceInkThreshold: Int,
    val sourceInkBounds: Rect,
    val inkBounds: Rect,
    val sourceInkCentroid: Offset,
    val sourceInkWidthPx: Float,
    val sourceInkHeightPx: Float,
    val sourceInkPixelCount: Int,
    val sourceEdgePixelCount: Int,
    val sourceInkCoverage: Float,
    val sourceEdgeSoftness: Float,
    val sourceMeanEdgeCoverage: Float,
    val sourceInkPerimeterPx: Float,
    val sourceStrokeWidthPx: Float,
    val sourceInkAspectRatio: Float,

    // Color and contrast before cleanup.
    val sourceTextColor: Color,
    val sourceBackgroundColor: Color,
    val textColor: Color,
    val sourceColorStdDev: Float,
    val sourceMeanContrast: Float,
    val sourceForegroundLuminance: Float,
    val sourceBackgroundLuminance: Float,

    // OCR cell, spacing, line geometry and baseline.
    val sourceCellWidthPx: Float,
    val sourceCellHeightPx: Float,
    val slotWidth: Float,
    val sourceAdvanceAxis: Offset,
    val sourceCrossAxis: Offset,
    val sourcePreviousNeighborGapPx: Float,
    val sourceNextNeighborGapPx: Float,
    val sourceLineBaselineProjectionPx: Float,
    val baselineOffset: Float,
    val rotationDegrees: Float,
    val confidence: Float,
    val isVertical: Boolean,

    // Matched font and actual renderer parameters.
    val fontFamily: String,
    val typefaceStyle: Int,
    val fontMatchScore: Float,
    val fontSize: Float,
    val sourceFontTextSizePx: Float,
    val sourceFontAscentPx: Float,
    val sourceFontDescentPx: Float,
    val horizontalScale: Float,
    val verticalScale: Float,
    val referenceStrokeWidthPx: Float,
    val rendererText: String,
    val rendererTextSizePx: Float,
    val rendererTextScaleXPx: Float,
    val rendererStrokeWidthPx: Float,
    val rendererColor: Int,
    val rendererAlpha: Int,
    val rendererBaselinePx: Float,
    val rendererRotationDegrees: Float,
    val rendererAntiAlias: Boolean,
    val rendererSubpixelText: Boolean,
    val rendererDither: Boolean,
    val rendererFillAndStroke: Boolean,
    val rendererFakeBold: Boolean,
    val rendererSkewX: Float,
)
