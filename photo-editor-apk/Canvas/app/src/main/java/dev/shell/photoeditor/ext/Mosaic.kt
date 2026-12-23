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

/**
 * Applies a pixelated mosaic only inside a rounded brush stroke.
 * Coordinates and brush size are measured in source-image pixels.
 */
fun ImageBitmap.applyMosaic(
    points: List<IntOffset>,
    brushSize: Float,
    blockSize: Int,
): ImageBitmap {
    if (points.isEmpty()) return this

    val source = asAndroidBitmap()
    val radius = brushSize.coerceAtLeast(1f) / 2f
    val block = blockSize.coerceAtLeast(4)

    val left = floor((points.minOf { it.x } - radius - 1f).toDouble())
        .toInt().coerceIn(0, source.width - 1)
    val top = floor((points.minOf { it.y } - radius - 1f).toDouble())
        .toInt().coerceIn(0, source.height - 1)
    val right = ceil((points.maxOf { it.x } + radius + 1f).toDouble())
        .toInt().coerceIn(left + 1, source.width)
    val bottom = ceil((points.maxOf { it.y } + radius + 1f).toDouble())
        .toInt().coerceIn(top + 1, source.height)

    val regionWidth = right - left
    val regionHeight = bottom - top

    val mask = Bitmap.createBitmap(regionWidth, regionHeight, Bitmap.Config.ARGB_8888)
    val maskCanvas = android.graphics.Canvas(mask)
    val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = brushSize.coerceAtLeast(1f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    if (points.size == 1) {
        maskCanvas.drawCircle(
            points.first().x - left.toFloat(),
            points.first().y - top.toFloat(),
            radius,
            Paint(maskPaint).apply { style = Paint.Style.FILL },
        )
    } else {
        val path = Path().apply {
            moveTo(points.first().x - left.toFloat(), points.first().y - top.toFloat())
            points.drop(1).forEach {
                lineTo(it.x - left.toFloat(), it.y - top.toFloat())
            }
        }
        maskCanvas.drawPath(path, maskPaint)
    }

    val maskPixels = IntArray(regionWidth * regionHeight)
    mask.getPixels(maskPixels, 0, regionWidth, 0, 0, regionWidth, regionHeight)

    val lowWidth = ((source.width + block - 1) / block).coerceAtLeast(1)
    val lowHeight = ((source.height + block - 1) / block).coerceAtLeast(1)
    val lowResolution = Bitmap.createScaledBitmap(source, lowWidth, lowHeight, false)
    val lowPixels = IntArray(lowWidth * lowHeight)
    lowResolution.getPixels(lowPixels, 0, lowWidth, 0, 0, lowWidth, lowHeight)

    val originalPixels = IntArray(regionWidth * regionHeight)
    source.getPixels(originalPixels, 0, regionWidth, left, top, regionWidth, regionHeight)
    val outputPixels = originalPixels.copyOf()

    for (y in 0 until regionHeight) {
        val imageY = top + y
        val sampleY = (imageY / block).coerceIn(0, lowHeight - 1)
        for (x in 0 until regionWidth) {
            val maskAlpha = maskPixels[y * regionWidth + x] ushr 24
            if (maskAlpha == 0) continue

            val imageX = left + x
            val sampleX = (imageX / block).coerceIn(0, lowWidth - 1)
            val original = originalPixels[y * regionWidth + x]
            val mosaic = lowPixels[sampleY * lowWidth + sampleX]

            outputPixels[y * regionWidth + x] = blendArgb(original, mosaic, maskAlpha)
        }
    }

    val output = source.copy(Bitmap.Config.ARGB_8888, true)
        ?: Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            .also { copy -> android.graphics.Canvas(copy).drawBitmap(source, 0f, 0f, null) }
    output.setPixels(outputPixels, 0, regionWidth, left, top, regionWidth, regionHeight)

    mask.recycle()
    if (lowResolution !== source) lowResolution.recycle()
    return output.asImageBitmap()
}

private fun blendArgb(original: Int, mosaic: Int, amount: Int): Int {
    val inverse = 255 - amount
    fun channel(shift: Int): Int {
        val first = (original ushr shift) and 0xFF
        val second = (mosaic ushr shift) and 0xFF
        return (first * inverse + second * amount + 127) / 255
    }
    return (original and -0x1000000) or
        (channel(16) shl 16) or
        (channel(8) shl 8) or
        channel(0)
}


/**
 * Creates the cached low-resolution image used by the live mosaic brush preview.
 * The caller draws this bitmap without filtering so each sample remains a crisp block.
 */
fun ImageBitmap.createMosaicPreview(blockSize: Int): Bitmap {
    val source = asAndroidBitmap()
    val block = blockSize.coerceAtLeast(4)
    val previewWidth = ((source.width + block - 1) / block).coerceAtLeast(1)
    val previewHeight = ((source.height + block - 1) / block).coerceAtLeast(1)

    // Always allocate an independent preview bitmap. createScaledBitmap() may return
    // the source itself when the dimensions are unchanged; the screen disposes this preview.
    val preview = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
    val sourceRect = android.graphics.Rect(0, 0, source.width, source.height)
    val previewRect = android.graphics.Rect(0, 0, previewWidth, previewHeight)
    val previewPaint = Paint().apply {
        setFilterBitmap(false)
        setDither(false)
    }
    android.graphics.Canvas(preview).drawBitmap(source, sourceRect, previewRect, previewPaint)
    return preview
}
