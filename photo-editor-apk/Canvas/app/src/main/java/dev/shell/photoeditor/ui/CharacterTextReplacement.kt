/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntRect
import dev.shell.photoeditor.ext.EraserPatch
import dev.shell.photoeditor.models.TextCharacterSnapshot
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class CharacterInkStats(
    val character: OcrCharacterRegion,
    val bounds: IntRect,
    val inkBounds: Rect,
    val color: Color,
    val inkHeight: Float,
    val density: Float,
    val isBold: Boolean,
    val isItalic: Boolean,
    val center: Offset,
    val inkBottomCenter: Offset,
    val angleDegrees: Float,
    val boxWidth: Float,
)

/**
 * Analyze the target glyph and its unmodified neighbours.
 *
 * Neighbour glyphs provide the shared line style (colour, size, weight, slant and baseline).
 * Their pixels are used only as references: only [characters] are erased and redrawn.
 */
internal fun captureTextCharacterSnapshots(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
): List<TextCharacterSnapshot> {
    require(characters.isNotEmpty()) { "No characters selected" }

    val source = image.asAndroidBitmap()
    val allCharacters = (referenceCharacters + characters).distinctBy { it.id }
    val statsById = allCharacters.associate { character ->
        character.id to analyzeCharacter(source, character)
    }
    val selectedIds = characters.mapTo(mutableSetOf()) { it.id }

    return characters.map { character ->
        val target = statsById[character.id]
            ?: error("Selected character statistics are missing")

        val regionCharacters = allCharacters.filter { it.regionId == character.regionId }
        val neighbours = regionCharacters
            .filter { it.id !in selectedIds && it.id != character.id }
            .mapNotNull { statsById[it.id] }
        val styleReferences = neighbours.ifEmpty {
            regionCharacters.filter { it.id != character.id }
                .mapNotNull { statsById[it.id] }
                .ifEmpty { listOf(target) }
        }

        // Use medians so one unusual glyph or an OCR box outlier cannot dominate the style.
        val referenceInkHeight = median(styleReferences.map { it.inkHeight }, target.inkHeight)
        val red = median(styleReferences.map { (it.color.toArgb() shr 16) and 0xFF }.map(Int::toFloat), 0f)
        val green = median(styleReferences.map { (it.color.toArgb() shr 8) and 0xFF }.map(Int::toFloat), 0f)
        val blue = median(styleReferences.map { it.color.toArgb() and 0xFF }.map(Int::toFloat), 0f)
        val textColor = Color(
            android.graphics.Color.rgb(red.toInt(), green.toInt(), blue.toInt())
        )
        val bold = median(styleReferences.map { if (it.isBold) 1f else 0f }, 0f) >= 0.5f
        val italic = median(styleReferences.map { if (it.isItalic) 1f else 0f }, 0f) >= 0.5f
        val typefaceStyle = (if (bold) Typeface.BOLD else Typeface.NORMAL) or
            (if (italic) Typeface.ITALIC else 0)

        val groupAngle = median(styleReferences.map { it.angleDegrees }, target.angleDegrees)
        val radians = Math.toRadians(groupAngle.toDouble()).toFloat()
        val advanceAxis = Offset(cos(radians), sin(radians))
        val baselineAxis = Offset(-sin(radians), cos(radians))
        val targetCenter = target.center
        val baselineProjection = median(
            styleReferences.map { it.inkBottomCenter.x * baselineAxis.x +
                it.inkBottomCenter.y * baselineAxis.y },
            target.inkBottomCenter.x * baselineAxis.x +
                target.inkBottomCenter.y * baselineAxis.y,
        )
        val baselineOffset = if (character.isVertical) {
            0f
        } else {
            baselineProjection -
                (targetCenter.x * baselineAxis.x + targetCenter.y * baselineAxis.y)
        }

        val groupStats = regionCharacters.mapNotNull { statsById[it.id] }
        val targetPosition = targetCenter.x * advanceAxis.x + targetCenter.y * advanceAxis.y
        val orderedPositions = groupStats
            .map { it.center.x * advanceAxis.x + it.center.y * advanceAxis.y }
            .sorted()
        val gaps = orderedPositions.zipWithNext { first, second -> second - first }
            .filter { it > 1f }
        val medianGap = median(gaps, target.boxWidth)
        val previousGap = orderedPositions.filter { it < targetPosition }
            .maxOrNull()?.let { targetPosition - it }
        val nextGap = orderedPositions.filter { it > targetPosition }
            .minOrNull()?.let { it - targetPosition }
        val nearestGap = listOfNotNull(previousGap, nextGap)
            .filter { it > 1f }
            .minOrNull() ?: medianGap
        val neighbourGlyphWidth = median(
            styleReferences.map { it.inkBounds.width },
            target.inkBounds.width,
        )
        val availableCellWidth = min(
            median(
                styleReferences.map { it.boxWidth },
                target.boxWidth,
            ),
            nearestGap * 0.92f,
        )
        // The neighbours' real ink widths set the new glyph's natural size.
        // The character-cell spacing is only a safety ceiling to protect untouched neighbours.
        val slotWidth = min(neighbourGlyphWidth * 1.08f, availableCellWidth)
            .coerceAtLeast(1f)

        val left = target.bounds.left.coerceIn(0, source.width - 1)
        val top = target.bounds.top.coerceIn(0, source.height - 1)
        val right = target.bounds.right.coerceIn(left + 1, source.width)
        val bottom = target.bounds.bottom.coerceIn(top + 1, source.height)
        val originalCrop = Bitmap.createBitmap(source, left, top, right - left, bottom - top)

        TextCharacterSnapshot(
            originalText = character.text,
            bounds = IntRect(left, top, right, bottom),
            quadrilateral = character.quadrilateral,
            originalCrop = originalCrop.asImageBitmap(),
            inkBounds = target.inkBounds,
            textColor = textColor,
            // This is the measured glyph height, not a textSize tied to the old glyph's width.
            fontSize = referenceInkHeight.coerceAtLeast(1f),
            typefaceStyle = typefaceStyle,
            rotationDegrees = groupAngle,
            confidence = character.confidence,
            isVertical = character.isVertical,
            baselineOffset = baselineOffset,
            slotWidth = slotWidth,
        )
    }
}

private fun analyzeCharacter(
    source: Bitmap,
    character: OcrCharacterRegion,
): CharacterInkStats {
    require(character.quadrilateral.size == 4) { "Invalid character quadrilateral" }
    val bounds = character.bounds
    val left = bounds.left.coerceIn(0, source.width - 1)
    val top = bounds.top.coerceIn(0, source.height - 1)
    val right = bounds.right.coerceIn(left + 1, source.width)
    val bottom = bounds.bottom.coerceIn(top + 1, source.height)
    val width = right - left
    val height = bottom - top
    val crop = Bitmap.createBitmap(source, left, top, width, height)

    try {
        val pixels = IntArray(width * height)
        crop.getPixels(pixels, 0, width, 0, 0, width, height)

        val border = ArrayList<Int>()
        val borderX = max(1, width / 10)
        val borderY = max(1, height / 10)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (x < borderX || y < borderY ||
                    x >= width - borderX || y >= height - borderY
                ) {
                    border += pixels[y * width + x]
                }
            }
        }

        fun medianChannel(selector: (Int) -> Int): Int {
            val values = border.map(selector)
            return median(values.map(Int::toFloat), 255f).toInt()
        }

        val backgroundRed = medianChannel { (it ushr 16) and 0xFF }
        val backgroundGreen = medianChannel { (it ushr 8) and 0xFF }
        val backgroundBlue = medianChannel { it and 0xFF }

        val contrasts = IntArray(pixels.size)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val red = ((pixel ushr 16) and 0xFF) - backgroundRed
            val green = ((pixel ushr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            contrasts[index] = red * red + green * green + blue * blue
        }

        val sortedContrasts = contrasts.sorted()
        val threshold = max(
            28 * 28,
            if (sortedContrasts.isEmpty()) 0
            else sortedContrasts[
                (sortedContrasts.size * 0.58f).toInt().coerceIn(0, sortedContrasts.lastIndex)
            ],
        )

        var inkLeft = width
        var inkTop = height
        var inkRight = -1
        var inkBottom = -1
        val inkPixels = ArrayList<Int>()
        val inkTopXs = ArrayList<Int>()
        val inkBottomXs = ArrayList<Int>()

        for (index in pixels.indices) {
            if (contrasts[index] >= threshold) {
                val x = index % width
                val y = index / width
                inkLeft = min(inkLeft, x)
                inkTop = min(inkTop, y)
                inkRight = max(inkRight, x)
                inkBottom = max(inkBottom, y)
                inkPixels += pixels[index]
            }
        }

        val hasInk = inkRight >= inkLeft && inkBottom >= inkTop
        val inkBounds = if (hasInk) {
            Rect(
                left = (inkLeft - 1).coerceAtLeast(0).toFloat(),
                top = (inkTop - 1).coerceAtLeast(0).toFloat(),
                right = (inkRight + 2).coerceAtMost(width).toFloat(),
                bottom = (inkBottom + 2).coerceAtMost(height).toFloat(),
            )
        } else {
            Rect(0f, 0f, width.toFloat(), height.toFloat())
        }

        if (hasInk) {
            val topLimit = inkTop + max(1, (inkBottom - inkTop + 1) / 4)
            val bottomStart = inkBottom - max(1, (inkBottom - inkTop + 1) / 4)
            for (index in pixels.indices) {
                if (contrasts[index] < threshold) continue
                val x = index % width
                val y = index / width
                if (y <= topLimit) inkTopXs += x
                if (y >= bottomStart) inkBottomXs += x
            }
        }

        val strongestCount = max(1, inkPixels.size / 3)
        val strongest = inkPixels.sortedByDescending { pixel ->
            val red = ((pixel ushr 16) and 0xFF) - backgroundRed
            val green = ((pixel ushr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            red * red + green * green + blue * blue
        }.take(strongestCount)
        val color = if (strongest.isEmpty()) {
            Color.Black
        } else {
            val red = strongest.map { (it ushr 16) and 0xFF }.average().toInt()
            val green = strongest.map { (it ushr 8) and 0xFF }.average().toInt()
            val blue = strongest.map { it and 0xFF }.average().toInt()
            Color(android.graphics.Color.rgb(red, green, blue))
        }

        val inkWidth = inkBounds.width.coerceAtLeast(1f)
        val inkHeight = inkBounds.height.coerceAtLeast(1f)
        val density = inkPixels.size.toFloat() / (inkWidth * inkHeight).coerceAtLeast(1f)
        val italic = inkTopXs.isNotEmpty() && inkBottomXs.isNotEmpty() &&
            abs(inkTopXs.average() - inkBottomXs.average()) > inkWidth * 0.045f

        val points = character.quadrilateral
        val angle = Math.toDegrees(
            atan2(
                (points[1].y - points[0].y).toDouble(),
                (points[1].x - points[0].x).toDouble(),
            )
        ).toFloat()
        val center = Offset(
            points.map { it.x }.average().toFloat(),
            points.map { it.y }.average().toFloat(),
        )
        val bottomX = if (inkBottomXs.isEmpty()) width / 2f else inkBottomXs.average().toFloat()
        val inkBottomCenter = Offset(
            left + bottomX,
            top + if (hasInk) inkBottom + 0.5f else height.toFloat(),
        )
        val boxWidth = hypot(points[1].x - points[0].x, points[1].y - points[0].y)
            .coerceAtLeast(1f)

        return CharacterInkStats(
            character = character,
            bounds = IntRect(left, top, right, bottom),
            inkBounds = inkBounds,
            color = color,
            inkHeight = inkHeight,
            density = density,
            isBold = density >= 0.20f,
            isItalic = italic,
            center = center,
            inkBottomCenter = inkBottomCenter,
            angleDegrees = angle,
            boxWidth = boxWidth,
        )
    } finally {
        crop.recycle()
    }
}

private fun median(values: List<Float>, fallback: Float): Float {
    if (values.isEmpty()) return fallback
    val sorted = values.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2f
    } else {
        sorted[middle]
    }
}

/**
 * Draw only the selected replacements. Their size and baseline come from neighbouring glyphs;
 * the old selected glyph's narrow ink width is never used to squash the new character.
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
            typeface = Typeface.create(Typeface.DEFAULT, snapshot.typefaceStyle)
            textAlign = Paint.Align.CENTER
            isDither = true
            textSize = 100f
        }

        val measuredBounds = android.graphics.Rect()
        paint.getTextBounds(replacement, 0, replacement.length, measuredBounds)
        val measuredHeight = measuredBounds.height().coerceAtLeast(1).toFloat()
        paint.textSize = 100f * snapshot.fontSize.coerceAtLeast(1f) / measuredHeight

        val measuredWidth = paint.measureText(replacement).coerceAtLeast(1f)
        val maximumWidth = snapshot.slotWidth.coerceAtLeast(1f) * 0.98f
        paint.textScaleX = (maximumWidth / measuredWidth).coerceAtMost(1f).coerceAtLeast(0.45f)

        val baseline = if (snapshot.isVertical) {
            val metrics = paint.fontMetrics
            -(metrics.ascent + metrics.descent) / 2f
        } else {
            snapshot.baselineOffset
        }

        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(snapshot.rotationDegrees)
        canvas.drawText(replacement, 0f, baseline, paint)
        canvas.restore()
    }

    return output.asImageBitmap()
}
