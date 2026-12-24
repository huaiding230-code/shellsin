/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.compose.ui.geometry.FloatRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.shell.photoeditor.models.TextCharacterSnapshot
import dev.shell.photoeditor.ext.EraserPatch
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Captures source pixels and measurable style details before the selected glyph is removed.
 * The source crop is retained in the history action as the exact original visual reference.
 */
internal fun captureTextCharacterSnapshots(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
): List<TextCharacterSnapshot> {
    val source = image.asAndroidBitmap()
    return characters.map { character ->
        require(character.quadrilateral.size == 4) { "Invalid character quadrilateral" }
        val left = kotlin.math.floor(character.quadrilateral.minOf { it.x })
            .toInt().coerceIn(0, source.width - 1)
        val top = kotlin.math.floor(character.quadrilateral.minOf { it.y })
            .toInt().coerceIn(0, source.height - 1)
        val right = kotlin.math.ceil(character.quadrilateral.maxOf { it.x })
            .toInt().coerceIn(left + 1, source.width)
        val bottom = kotlin.math.ceil(character.quadrilateral.maxOf { it.y })
            .toInt().coerceIn(top + 1, source.height)
        val bounds = IntRect(left, top, right, bottom)
        val crop = Bitmap.createBitmap(source, left, top, right - left, bottom - top)
        val width = crop.width
        val height = crop.height
        val pixels = IntArray(width * height)
        crop.getPixels(pixels, 0, width, 0, 0, width, height)

        val border = mutableListOf<Int>()
        val borderSize = max(1, min(width, height) / 10)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (x < borderSize || y < borderSize ||
                    x >= width - borderSize || y >= height - borderSize
                ) {
                    border += pixels[y * width + x]
                }
            }
        }
        fun medianChannel(selector: (Int) -> Int): Int {
            val sorted = border.map(selector).sorted()
            return if (sorted.isEmpty()) 255 else sorted[sorted.size / 2]
        }
        val backgroundRed = medianChannel { (it shr 16) and 0xFF }
        val backgroundGreen = medianChannel { (it shr 8) and 0xFF }
        val backgroundBlue = medianChannel { it and 0xFF }

        val contrasts = IntArray(pixels.size)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val red = ((pixel shr 16) and 0xFF) - backgroundRed
            val green = ((pixel shr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            contrasts[i] = red * red + green * green + blue * blue
        }
        val sortedContrasts = contrasts.sorted()
        val threshold = max(
            28 * 28,
            if (sortedContrasts.isEmpty()) 0
            else sortedContrasts[(sortedContrasts.size * 0.58f).toInt().coerceIn(0, sortedContrasts.lastIndex)],
        )

        var inkLeft = width
        var inkTop = height
        var inkRight = -1
        var inkBottom = -1
        data class InkPixel(val x: Int, val y: Int, val color: Int, val contrast: Int)
        val inkPixels = mutableListOf<InkPixel>()
        for (i in pixels.indices) {
            if (contrasts[i] >= threshold) {
                val x = i % width
                val y = i / width
                inkLeft = min(inkLeft, x)
                inkTop = min(inkTop, y)
                inkRight = max(inkRight, x)
                inkBottom = max(inkBottom, y)
                inkPixels += InkPixel(x, y, pixels[i], contrasts[i])
            }
        }

        val hasInk = inkRight >= inkLeft && inkBottom >= inkTop
        val inkBounds = if (hasInk) {
            FloatRect(
                left = (inkLeft - 1).coerceAtLeast(0).toFloat(),
                top = (inkTop - 1).coerceAtLeast(0).toFloat(),
                right = (inkRight + 2).coerceAtMost(width).toFloat(),
                bottom = (inkBottom + 2).coerceAtMost(height).toFloat(),
            )
        } else {
            FloatRect(0f, 0f, width.toFloat(), height.toFloat())
        }

        val strongest = inkPixels.sortedByDescending { it.contrast }
            .take(max(1, inkPixels.size / 3))
        val color = if (strongest.isEmpty()) {
            Color.Black
        } else {
            val red = strongest.map { (it.color shr 16) and 0xFF }.average().roundToInt()
            val green = strongest.map { (it.color shr 8) and 0xFF }.average().roundToInt()
            val blue = strongest.map { it.color and 0xFF }.average().roundToInt()
            Color(android.graphics.Color.rgb(red, green, blue))
        }

        val inkWidth = inkBounds.width.coerceAtLeast(1f)
        val inkHeight = inkBounds.height.coerceAtLeast(1f)
        val density = inkPixels.size.toFloat() / (inkWidth * inkHeight).coerceAtLeast(1f)
        val bold = density >= 0.20f
        val italic = if (hasInk && inkHeight >= 4f) {
            val topLimit = inkTop + max(1, (inkBottom - inkTop + 1) / 4)
            val bottomStart = inkBottom - max(1, (inkBottom - inkTop + 1) / 4)
            val topPoints = inkPixels.filter { it.y <= topLimit }.map { it.x }
            val bottomPoints = inkPixels.filter { it.y >= bottomStart }.map { it.x }
            topPoints.isNotEmpty() && bottomPoints.isNotEmpty() &&
                kotlin.math.abs(topPoints.average() - bottomPoints.average()) > inkWidth * 0.045f
        } else false
        val typefaceStyle = (if (bold) Typeface.BOLD else Typeface.NORMAL) or
            (if (italic) Typeface.ITALIC else 0)
        val rotation = character.quadrilateral.let { points ->
            Math.toDegrees(
                atan2(
                    (points[1].y - points[0].y).toDouble(),
                    (points[1].x - points[0].x).toDouble(),
                )
            ).toFloat()
        }

        TextCharacterSnapshot(
            originalText = character.text,
            bounds = bounds,
            quadrilateral = character.quadrilateral,
            originalCrop = crop.asImageBitmap(),
            inkBounds = inkBounds,
            textColor = color,
            fontSize = (inkHeight * 1.10f).coerceAtLeast(1f),
            typefaceStyle = typefaceStyle,
            rotationDegrees = rotation,
            confidence = character.confidence,
            isVertical = character.isVertical,
        )
    }
}

/**
 * Paints the new glyphs over the LaMa-repaired patch. Each new glyph is fitted to the
 * original detected ink bounds and keeps the source color, weight estimate and angle.
 */
internal fun renderTextReplacementPatch(
    repaired: EraserPatch,
    snapshots: List<TextCharacterSnapshot>,
    replacements: List<String>,
): ImageBitmap {
    require(snapshots.isNotEmpty() && snapshots.size == replacements.size) {
        "Replacement character count does not match the selection"
    }

    val patchSource = repaired.bitmap.asAndroidBitmap()
    val output = patchSource.copy(Bitmap.Config.ARGB_8888, true)
        ?: throw IllegalStateException("Could not create replacement patch")
    val canvas = AndroidCanvas(output)

    snapshots.zip(replacements).forEach { (snapshot, replacement) ->
        val quad = snapshot.quadrilateral
        val centerX = quad.map { it.x }.average().toFloat() - repaired.offset.x
        val centerY = quad.map { it.y }.average().toFloat() - repaired.offset.y

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = snapshot.textColor.toArgb()
            textSize = snapshot.fontSize
            typeface = Typeface.create(Typeface.DEFAULT, snapshot.typefaceStyle)
            textAlign = Paint.Align.CENTER
            isDither = true
        }
        val targetWidth = snapshot.inkBounds.width.coerceAtLeast(1f)
        val measuredWidth = paint.measureText(replacement).coerceAtLeast(1f)
        paint.textScaleX = (targetWidth / measuredWidth).coerceIn(0.35f, 3f)
        val metrics = paint.fontMetrics
        val baseline = -(metrics.ascent + metrics.descent) / 2f

        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(snapshot.rotationDegrees)
        canvas.drawText(replacement, 0f, baseline, paint)
        canvas.restore()
    }

    return output.asImageBitmap()
}
