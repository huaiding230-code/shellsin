/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.models

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect

/**
 * Complete source-glyph record captured before background reconstruction.
 *
 * originalCrop preserves the exact source pixels. The numeric metrics describe the glyph's
 * geometry, pixel coverage, stroke profile, edge softness, color and matched typeface so the
 * replacement renderer does not have to infer them after the original character is erased.
 */
data class TextCharacterSnapshot(
    val originalText: String,
    val bounds: IntRect,
    val quadrilateral: List<Offset>,
    val originalCrop: ImageBitmap,
    val inkBounds: Rect,
    val textColor: Color,
    val sourceTextColor: Color,
    /** Shared line reference ink height used as the replacement em-height. */
    val fontSize: Float,
    val fontFamily: String,
    val typefaceStyle: Int,
    val rotationDegrees: Float,
    val confidence: Float,
    val isVertical: Boolean,
    val baselineOffset: Float,
    /** Available character-cell width, measured before erasing. */
    val slotWidth: Float,
    /** Original glyph ink dimensions in source-image pixels. */
    val sourceInkWidthPx: Float,
    val sourceInkHeightPx: Float,
    /** Original OCR cell dimensions in source-image pixels. */
    val sourceCellWidthPx: Float,
    val sourceCellHeightPx: Float,
    /** Count of source pixels classified as solid glyph ink. */
    val sourceInkPixelCount: Int,
    /** Fraction of the glyph's ink bounding box occupied by solid ink pixels. */
    val sourceInkCoverage: Float,
    /** Approximate mean stroke thickness measured from the original pixel mask. */
    val sourceStrokeWidthPx: Float,
    /** Fraction of soft edge pixels around the solid glyph mask. */
    val sourceEdgeSoftness: Float,
    /** Mean RGB distance from the estimated local background to solid glyph pixels. */
    val sourceMeanContrast: Float,
    /** Line-level stroke width used to calibrate the replacement renderer. */
    val referenceStrokeWidthPx: Float,
    /** Line-level horizontal scaling measured against the matched typeface. */
    val horizontalScale: Float,
    /** Similarity score of the detected typeface against observed glyph silhouettes. */
    val fontMatchScore: Float,
)
