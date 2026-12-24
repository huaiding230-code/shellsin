/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ext

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow

/**
 * Applies GEGL-style square pixelization inside the rounded brush stroke.
 *
 * Each fixed image-space cell is averaged from every pixel in that cell using
 * linear-light, premultiplied RGBA, then the averaged color is applied through
 * the brush mask. The same cell calculation is used by the live preview.
 */
fun ImageBitmap.applyMosaic(
    points: List<IntOffset>,
    brushSize: Float,
    blockSize: Int,
): ImageBitmap {
    if (points.isEmpty()) return this

    val source = asAndroidBitmap()
    if (source.isRecycled || source.width <= 0 || source.height <= 0) return this

    val block = blockSize.coerceAtLeast(1)
    val radius = brushSize.coerceAtLeast(1f) / 2f

    val strokeLeft = floor(points.minOf { it.x } - radius - 1f)
        .toInt().coerceIn(0, source.width - 1)
    val strokeTop = floor(points.minOf { it.y } - radius - 1f)
        .toInt().coerceIn(0, source.height - 1)
    val strokeRight = ceil(points.maxOf { it.x } + radius + 1f)
        .toInt().coerceIn(strokeLeft + 1, source.width)
    val strokeBottom = ceil(points.maxOf { it.y } + radius + 1f)
        .toInt().coerceIn(strokeTop + 1, source.height)

    // Keep the grid anchored to the image origin, not to each stroke's bounds.
    val left = (strokeLeft / block) * block
    val top = (strokeTop / block) * block
    val right = min(((strokeRight + block - 1) / block) * block, source.width)
    val bottom = min(((strokeBottom + block - 1) / block) * block, source.height)
    val regionWidth = right - left
    val regionHeight = bottom - top
    if (regionWidth <= 0 || regionHeight <= 0) return this

    val mask = Bitmap.createBitmap(regionWidth, regionHeight, Bitmap.Config.ARGB_8888)
    try {
        val maskCanvas = android.graphics.Canvas(mask)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = brushSize.coerceAtLeast(1f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        if (points.all { it == points.first() }) {
            maskCanvas.drawCircle(
                points.first().x - left.toFloat(),
                points.first().y - top.toFloat(),
                radius,
                Paint(maskPaint).apply { style = Paint.Style.FILL },
            )
        } else {
            val path = Path().apply {
                moveTo(points.first().x - left.toFloat(), points.first().y - top.toFloat())
                points.drop(1).forEach { point ->
                    lineTo(point.x - left.toFloat(), point.y - top.toFloat())
                }
            }
            maskCanvas.drawPath(path, maskPaint)
        }

        val maskPixels = IntArray(regionWidth * regionHeight)
        mask.getPixels(maskPixels, 0, regionWidth, 0, 0, regionWidth, regionHeight)

        // Read complete cells before changing any output pixels.
        val regionPixels = IntArray(regionWidth * regionHeight)
        source.getPixels(regionPixels, 0, regionWidth, left, top, regionWidth, regionHeight)

        val cellsWide = (regionWidth + block - 1) / block
        val cellsHigh = (regionHeight + block - 1) / block
        val cellAverages = IntArray(cellsWide * cellsHigh)

        for (cellY in 0 until cellsHigh) {
            val cellTop = cellY * block
            val cellHeight = min(block, regionHeight - cellTop)

            for (cellX in 0 until cellsWide) {
                val cellLeft = cellX * block
                val cellWidth = min(block, regionWidth - cellLeft)
                cellAverages[cellY * cellsWide + cellX] = averageArgb(
                    pixels = regionPixels,
                    left = cellLeft,
                    top = cellTop,
                    width = cellWidth,
                    height = cellHeight,
                    stride = regionWidth,
                )
            }
        }

        // Apply the block color only where the brush mask covers the image.
        for (y in 0 until regionHeight) {
            val cellRow = (y / block) * cellsWide
            for (x in 0 until regionWidth) {
                val index = y * regionWidth + x
                val maskAlpha = maskPixels[index] ushr 24
                if (maskAlpha == 0) continue

                val average = cellAverages[cellRow + x / block]
                regionPixels[index] = blendLinearArgb(
                    original = regionPixels[index],
                    mosaic = average,
                    amount = maskAlpha,
                )
            }
        }

        val output = runCatching {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }.getOrNull() ?: Bitmap.createBitmap(
            source.width,
            source.height,
            Bitmap.Config.ARGB_8888,
        ).also { copy ->
            android.graphics.Canvas(copy).drawBitmap(source, 0f, 0f, null)
        }

        output.setPixels(regionPixels, 0, regionWidth, left, top, regionWidth, regionHeight)
        return output.asImageBitmap()
    } finally {
        mask.recycle()
    }
}

/**
 * Creates the one-pixel-per-cell image used for the live brush preview.
 * It deliberately shares the exact averaging function with applyMosaic().
 */
fun ImageBitmap.createMosaicPreview(blockSize: Int): Bitmap {
    val source = asAndroidBitmap()
    val block = blockSize.coerceAtLeast(1)
    val previewWidth = ((source.width + block - 1) / block).coerceAtLeast(1)
    val previewHeight = ((source.height + block - 1) / block).coerceAtLeast(1)
    val preview = Bitmap.createBitmap(
        previewWidth,
        previewHeight,
        Bitmap.Config.ARGB_8888,
    )

    val stripHeight = min(block, source.height)
    val stripPixels = IntArray(source.width * stripHeight)
    val averagedRow = IntArray(previewWidth)

    for (cellY in 0 until previewHeight) {
        val top = cellY * block
        val rows = min(block, source.height - top)
        source.getPixels(stripPixels, 0, source.width, 0, top, source.width, rows)

        for (cellX in 0 until previewWidth) {
            val left = cellX * block
            val width = min(block, source.width - left)
            averagedRow[cellX] = averageArgb(
                pixels = stripPixels,
                left = left,
                top = 0,
                width = width,
                height = rows,
                stride = source.width,
            )
        }

        preview.setPixels(averagedRow, 0, previewWidth, 0, cellY, previewWidth, 1)
    }

    return preview
}

/*
 * Mirrors GEGL's gegl:pixelize mean_rectangle calculation:
 * average premultiplied linear RGBA over every source pixel in the block.
 */
private fun averageArgb(
    pixels: IntArray,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    stride: Int,
): Int {
    var alphaSum = 0.0
    var redPremultipliedSum = 0.0
    var greenPremultipliedSum = 0.0
    var bluePremultipliedSum = 0.0

    for (y in top until top + height) {
        val rowOffset = y * stride
        for (x in left until left + width) {
            val pixel = pixels[rowOffset + x]
            val alpha = ((pixel ushr 24) and 0xFF) / 255.0
            alphaSum += alpha
            redPremultipliedSum += SRGB_TO_LINEAR[(pixel ushr 16) and 0xFF] * alpha
            greenPremultipliedSum += SRGB_TO_LINEAR[(pixel ushr 8) and 0xFF] * alpha
            bluePremultipliedSum += SRGB_TO_LINEAR[pixel and 0xFF] * alpha
        }
    }

    val count = (width * height).toDouble()
    val averageAlpha = alphaSum / count
    val averageRed = if (alphaSum > 0.0) redPremultipliedSum / alphaSum else 0.0
    val averageGreen = if (alphaSum > 0.0) greenPremultipliedSum / alphaSum else 0.0
    val averageBlue = if (alphaSum > 0.0) bluePremultipliedSum / alphaSum else 0.0

    return ((averageAlpha * 255.0 + 0.5).toInt().coerceIn(0, 255) shl 24) or
        (linearToSrgbByte(averageRed) shl 16) or
        (linearToSrgbByte(averageGreen) shl 8) or
        linearToSrgbByte(averageBlue)
}

/** Blend the antialiased edge of the brush in the same linear-premultiplied space. */
private fun blendLinearArgb(original: Int, mosaic: Int, amount: Int): Int {
    if (amount <= 0) return original
    if (amount >= 255) return mosaic

    val mix = amount / 255.0
    val inverse = 1.0 - mix
    val originalAlpha = ((original ushr 24) and 0xFF) / 255.0
    val mosaicAlpha = ((mosaic ushr 24) and 0xFF) / 255.0
    val outputAlpha = originalAlpha * inverse + mosaicAlpha * mix

    fun channel(shift: Int): Int {
        val originalChannel = (original ushr shift) and 0xFF
        val mosaicChannel = (mosaic ushr shift) and 0xFF
        val premultiplied =
            SRGB_TO_LINEAR[originalChannel] * originalAlpha * inverse +
                SRGB_TO_LINEAR[mosaicChannel] * mosaicAlpha * mix
        val linear = if (outputAlpha > 0.0) premultiplied / outputAlpha else 0.0
        return linearToSrgbByte(linear)
    }

    val alpha = (outputAlpha * 255.0 + 0.5).toInt().coerceIn(0, 255)
    return (alpha shl 24) or
        (channel(16) shl 16) or
        (channel(8) shl 8) or
        channel(0)
}

private val SRGB_TO_LINEAR = FloatArray(256) { value ->
    val encoded = value / 255.0
    (if (encoded <= 0.04045) {
        encoded / 12.92
    } else {
        ((encoded + 0.055) / 1.055).pow(2.4)
    }).toFloat()
}

private fun linearToSrgbByte(value: Double): Int {
    val linear = value.coerceIn(0.0, 1.0)
    val encoded = if (linear <= 0.0031308) {
        linear * 12.92
    } else {
        1.055 * linear.pow(1.0 / 2.4) - 0.055
    }
    return (encoded * 255.0 + 0.5).toInt().coerceIn(0, 255)
}
