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

/**
 * Applies an averaged-color mosaic inside the complete rounded brush stroke.
 * Each grid cell is averaged from all of its pixels, including blank background
 * pixels, so individual letter strokes are mixed with the surrounding area.
 */
fun ImageBitmap.applyMosaic(
    points: List<IntOffset>,
    brushSize: Float,
    blockSize: Int,
): ImageBitmap {
    if (points.isEmpty()) return this

    val source = asAndroidBitmap()
    if (source.isRecycled || source.width <= 0 || source.height <= 0) return this

    val block = blockSize.coerceAtLeast(4)
    val radius = brushSize.coerceAtLeast(1f) / 2f

    val strokeLeft = floor(points.minOf { it.x } - radius - 1f)
        .toInt().coerceIn(0, source.width - 1)
    val strokeTop = floor(points.minOf { it.y } - radius - 1f)
        .toInt().coerceIn(0, source.height - 1)
    val strokeRight = ceil(points.maxOf { it.x } + radius + 1f)
        .toInt().coerceIn(strokeLeft + 1, source.width)
    val strokeBottom = ceil(points.maxOf { it.y } + radius + 1f)
        .toInt().coerceIn(strokeTop + 1, source.height)

    // Expand to complete grid cells so blank pixels in the same cell contribute
    // to the average even when the brush only covers part of that cell.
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

        // Read the whole affected grid-cell region once. The source pixels are
        // modified only after every cell average has been calculated.
        val regionPixels = IntArray(regionWidth * regionHeight)
        source.getPixels(regionPixels, 0, regionWidth, left, top, regionWidth, regionHeight)

        val cellsWide = (regionWidth + block - 1) / block
        val cellsHigh = (regionHeight + block - 1) / block
        val cellAverages = IntArray(cellsWide * cellsHigh)

        for (cellY in 0 until cellsHigh) {
            val cellTop = cellY * block
            val cellBottom = min(cellTop + block, regionHeight)
            for (cellX in 0 until cellsWide) {
                val cellLeft = cellX * block
                val cellRight = min(cellLeft + block, regionWidth)

                var alphaSum = 0L
                var redSum = 0L
                var greenSum = 0L
                var blueSum = 0L
                var count = 0L

                for (y in cellTop until cellBottom) {
                    for (x in cellLeft until cellRight) {
                        val pixel = regionPixels[y * regionWidth + x]
                        alphaSum += (pixel ushr 24) and 0xFF
                        redSum += (pixel ushr 16) and 0xFF
                        greenSum += (pixel ushr 8) and 0xFF
                        blueSum += pixel and 0xFF
                        count++
                    }
                }

                cellAverages[cellY * cellsWide + cellX] =
                    (((alphaSum + count / 2) / count).toInt() shl 24) or
                    (((redSum + count / 2) / count).toInt() shl 16) or
                    (((greenSum + count / 2) / count).toInt() shl 8) or
                    ((blueSum + count / 2) / count).toInt()
            }
        }

        for (y in 0 until regionHeight) {
            val cellRow = (y / block) * cellsWide
            for (x in 0 until regionWidth) {
                val index = y * regionWidth + x
                val maskAlpha = maskPixels[index] ushr 24
                if (maskAlpha == 0) continue

                val average = cellAverages[cellRow + x / block]
                regionPixels[index] = blendArgb(regionPixels[index], average, maskAlpha)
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

private fun blendArgb(original: Int, average: Int, amount: Int): Int {
    if (amount >= 255) return average
    val inverse = 255 - amount

    fun channel(shift: Int): Int {
        val first = (original ushr shift) and 0xFF
        val second = (average ushr shift) and 0xFF
        return (first * inverse + second * amount + 127) / 255
    }

    return (channel(24) shl 24) or
        (channel(16) shl 16) or
        (channel(8) shl 8) or
        channel(0)
}

/**
 * Creates the averaged-color mosaic source used by the live stroke preview.
 * Every preview cell uses the average of all source pixels in the same grid cell.
 */
fun ImageBitmap.createMosaicPreview(blockSize: Int): Bitmap {
    val source = asAndroidBitmap()
    val block = blockSize.coerceAtLeast(4)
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
            val right = min(left + block, source.width)
            var alphaSum = 0L
            var redSum = 0L
            var greenSum = 0L
            var blueSum = 0L
            var count = 0L

            for (y in 0 until rows) {
                val rowOffset = y * source.width
                for (x in left until right) {
                    val pixel = stripPixels[rowOffset + x]
                    alphaSum += (pixel ushr 24) and 0xFF
                    redSum += (pixel ushr 16) and 0xFF
                    greenSum += (pixel ushr 8) and 0xFF
                    blueSum += pixel and 0xFF
                    count++
                }
            }

            averagedRow[cellX] =
                (((alphaSum + count / 2) / count).toInt() shl 24) or
                (((redSum + count / 2) / count).toInt() shl 16) or
                (((greenSum + count / 2) / count).toInt() shl 8) or
                ((blueSum + count / 2) / count).toInt()
        }

        preview.setPixels(averagedRow, 0, previewWidth, 0, cellY, previewWidth, 1)
    }

    return preview
}
