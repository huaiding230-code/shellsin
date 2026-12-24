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
 * Source appearance captured before a selected glyph is inpainted.
 *
 * originalCrop retains the source pixels, while the remaining fields preserve the
 * position, orientation and estimated drawing characteristics needed for replacement.
 */
data class TextCharacterSnapshot(
    val originalText: String,
    val bounds: IntRect,
    val quadrilateral: List<Offset>,
    val originalCrop: ImageBitmap,
    val inkBounds: Rect,
    val textColor: Color,
    val fontSize: Float,
    val fontFamily: String,
    val typefaceStyle: Int,
    val rotationDegrees: Float,
    val confidence: Float,
    val isVertical: Boolean,
    val baselineOffset: Float,
    val slotWidth: Float,
)
