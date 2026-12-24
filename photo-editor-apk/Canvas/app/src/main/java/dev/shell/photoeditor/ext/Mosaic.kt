/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ext

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import kotlin.math.ceil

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
    if (source.isRecycled || source.width <= 0 || source.height <= 0) return this

    val block = blockSize.coerceAtLeast(4)
    val strokeWidth = brushSize.coerceAtLeast(1f)
    val output = runCatching {
        source.copy(Bitmap.Config.ARGB_8888, true)
    }.getOrNull() ?: Bitmap.createBitmap(
        source.width,
        source.height,
        Bitmap.Config.ARGB_8888,
    ).also { copy ->
        android.graphics.Canvas(copy).drawBitmap(source, 0f, 0f, null)
    }

    // Downsample once, then draw the small bitmap back at its original size using
    // nearest-neighbour sampling. This creates real pixel blocks instead of a
    // transparent/cleared overlay.
    val lowWidth = ceil(source.width.toDouble() / block).toInt().coerceAtLeast(1)
    val lowHeight = ceil(source.height.toDouble() / block).toInt().coerceAtLeast(1)
    val lowResolution = Bitmap.createScaledBitmap(source, lowWidth, lowHeight, false)

    val mosaicPath = Path()
    if (points.all { it == points.first() }) {
        mosaicPath.addCircle(
            points.first().x.toFloat(),
            points.first().y.toFloat(),
            strokeWidth / 2f,
            Path.Direction.CW,
        )
    } else {
        val centerline = Path().apply {
            moveTo(points.first().x.toFloat(), points.first().y.toFloat())
            points.drop(1).forEach { point ->
                lineTo(point.x.toFloat(), point.y.toFloat())
            }
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        strokePaint.getFillPath(centerline, mosaicPath)
    }

    val canvas = android.graphics.Canvas(output)
    val saveCount = canvas.save()
    try {
        canvas.clipPath(mosaicPath)
        canvas.drawBitmap(
            lowResolution,
            Rect(0, 0, lowWidth, lowHeight),
            Rect(0, 0, source.width, source.height),
            Paint().apply {
                isFilterBitmap = false
                isDither = false
            },
        )
    } finally {
        canvas.restoreToCount(saveCount)
        if (lowResolution !== source) lowResolution.recycle()
    }

    return output.asImageBitmap()
}


/**
 * Creates a low-resolution copy for live mosaic previews.
 * The returned bitmap is owned by the Compose state and must not be recycled
 * while the stroke canvas can still draw it.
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
    android.graphics.Canvas(preview).drawBitmap(
        source,
        Rect(0, 0, source.width, source.height),
        Rect(0, 0, previewWidth, previewHeight),
        Paint().apply {
            isFilterBitmap = false
            isDither = false
        },
    )
    return preview
}
