/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui.screens

import android.graphics.Bitmap
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.shell.photoeditor.ext.applyMosaic
import dev.shell.photoeditor.ext.createMosaicPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import dev.shell.photoeditor.R
import dev.shell.photoeditor.models.Action
import dev.shell.photoeditor.ui.composables.ActionButton
import dev.shell.photoeditor.ui.composables.CanvasBottomBar
import dev.shell.photoeditor.ui.composables.CanvasImage
import dev.shell.photoeditor.ui.composables.ImageInformation
import dev.shell.photoeditor.ui.composables.StrokeColorPalette

private const val MARKER_STROKE_WIDTH = 24f
private const val HIGHLIGHTER_STROKE_WIDTH = 32f
private const val MOSAIC_BLOCK_SIZE = 16
private const val MOSAIC_BRUSH_SIZE = 28f

/**
 * Add marker strokes to the current image.
 */
@Composable
fun MarkerScreen(
    imageBitmap: ImageBitmap,
    onAddAction: (Action) -> Unit,
    onCancel: () -> Unit,
) = StrokeScreen(
    imageBitmap = imageBitmap,
    initialColor = Color.Red,
    strokeWidth = MARKER_STROKE_WIDTH,
    createAction = { points, color ->
        Action.Drawing.Marker(
            points = points,
            color = color,
            strokeWidth = MARKER_STROKE_WIDTH,
        )
    },
    onAddAction = onAddAction,
    onCancel = onCancel,
)

/**
 * Add highlighter strokes to the current image.
 */
@Composable
fun HighlighterScreen(
    imageBitmap: ImageBitmap,
    onAddAction: (Action) -> Unit,
    onCancel: () -> Unit,
) = StrokeScreen(
    imageBitmap = imageBitmap,
    initialColor = Color.Yellow,
    colorTransform = { it.copy(alpha = 0.4f) },
    strokeWidth = HIGHLIGHTER_STROKE_WIDTH,
    createAction = { points, color ->
        Action.Drawing.Highlighter(
            points = points,
            color = color,
            strokeWidth = HIGHLIGHTER_STROKE_WIDTH,
        )
    },
    onAddAction = onAddAction,
    onCancel = onCancel,
)

/** Pixelate an area by painting over it with a mosaic brush. */
@Composable
fun MosaicScreen(
    imageBitmap: ImageBitmap,
    onAddAction: (Action) -> Unit,
    onCancel: () -> Unit,
) = StrokeScreen(
    imageBitmap = imageBitmap,
    initialColor = Color.White.copy(alpha = 0.55f),
    strokeWidth = MOSAIC_BRUSH_SIZE,
    createAction = { points, _ ->
        Action.Drawing.Mosaic(points = points, brushSize = MOSAIC_BRUSH_SIZE, blockSize = MOSAIC_BLOCK_SIZE)
    },
    onAddAction = onAddAction,
    onCancel = onCancel,
    showColorPalette = false,
)

@Composable
private fun StrokeScreen(
    imageBitmap: ImageBitmap,
    initialColor: Color,
    colorTransform: (Color) -> Color = { it },
    strokeWidth: Float,
    createAction: (List<IntOffset>, Color) -> Action,
    onAddAction: (Action) -> Unit,
    onCancel: () -> Unit,
    showColorPalette: Boolean = true,
) {
    var imageInformation by remember { mutableStateOf<ImageInformation?>(null) }
    var isDrawing by remember { mutableStateOf(false) }
    var previewPoints by remember { mutableStateOf(emptyList<Offset>()) }
    var imagePoints by remember { mutableStateOf(emptyList<IntOffset>()) }
    var color by remember { mutableStateOf(initialColor) }
    var activeStrokeColor by remember { mutableStateOf(initialColor) }
    var strokes by remember { mutableStateOf(emptyList<PendingStroke>()) }
    var undoneStrokes by remember { mutableStateOf(emptyList<PendingStroke>()) }

    // Commit completed strokes in order. Every stroke starts from the result of
    // the previous one, so repeated strokes progressively pixelate the latest image.
    val committedMosaic by produceState(
        MosaicSnapshot(imageBitmap, 0),
        imageBitmap,
        strokes,
        showColorPalette,
    ) {
        if (showColorPalette) {
            value = MosaicSnapshot(imageBitmap, 0)
        } else {
            val completedStrokes = strokes
            val committedBitmap = withContext(Dispatchers.Default) {
                completedStrokes.fold(imageBitmap) { currentBitmap, stroke ->
                    val action = stroke.action as? Action.Drawing.Mosaic
                        ?: return@fold currentBitmap
                    currentBitmap.applyMosaic(
                        action.points,
                        action.brushSize,
                        action.blockSize,
                    )
                }
            }
            value = MosaicSnapshot(committedBitmap, completedStrokes.size)
        }
    }

    // The low-resolution preview is regenerated from the latest committed result,
    // not from the original image. While a new commit is rendering, keep the last
    // valid preview on screen.
    val mosaicPreview by produceState<Bitmap?>(
        null,
        imageBitmap,
        committedMosaic,
        showColorPalette,
    ) {
        if (showColorPalette) {
            value = null
        } else if (committedMosaic.strokeCount == strokes.size) {
            value = withContext(Dispatchers.Default) {
                committedMosaic.bitmap.createMosaicPreview(MOSAIC_BLOCK_SIZE)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            CanvasImage(
                imageBitmap = imageBitmap,
                cropRect = null,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) { imageInformation = it }

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(imageInformation) {
                        detectDragGestures(
                            onDragStart = { offset ->
                                val info = imageInformation
                                isDrawing = info != null && info.imageViewRect.contains(offset)
                                if (isDrawing) {
                                    previewPoints = listOf(offset)
                                    imagePoints = listOf(info!!.viewOffsetToOriginalBitmap(offset))
                                    activeStrokeColor = colorTransform(color)
                                }
                            },
                            onDragEnd = {
                                if (isDrawing && imagePoints.isNotEmpty()) {
                                    strokes += PendingStroke(
                                        action = createAction(
                                            imagePoints.toList(),
                                            activeStrokeColor,
                                        ),
                                        previewPoints = previewPoints,
                                        color = activeStrokeColor,
                                    )
                                    undoneStrokes = emptyList()
                                }
                                isDrawing = false
                                previewPoints = emptyList()
                                imagePoints = emptyList()
                            },
                            onDragCancel = {
                                isDrawing = false
                                previewPoints = emptyList()
                                imagePoints = emptyList()
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                if (!isDrawing) return@detectDragGestures

                                val info = imageInformation ?: return@detectDragGestures
                                previewPoints = previewPoints + change.position
                                imagePoints = imagePoints + info.viewOffsetToOriginalBitmap(
                                    change.position,
                                )
                            },
                        )
                    },
            ) {
                val previewStrokeWidth = imageInformation?.let { info ->
                    strokeWidth *
                        info.imageViewRect.width / info.bitmapSize.width
                } ?: 8.dp.toPx()

                fun drawStroke(points: List<Offset>, strokeColor: Color) {
                    if (points.size == 1) {
                        drawCircle(
                            color = strokeColor,
                            radius = previewStrokeWidth / 2f,
                            center = points.first(),
                        )
                    } else if (points.size > 1) {
                        val path = Path().apply {
                            moveTo(points.first().x, points.first().y)
                            points.drop(1).forEach { point ->
                                lineTo(point.x, point.y)
                            }
                        }
                        drawPath(
                            path = path,
                            color = strokeColor,
                            style = Stroke(
                                width = previewStrokeWidth,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }

                if (showColorPalette) {
                    clipRect(
                        imageInformation?.imageViewRect?.left ?: 0f,
                        imageInformation?.imageViewRect?.top ?: 0f,
                        imageInformation?.imageViewRect?.right ?: size.width,
                        imageInformation?.imageViewRect?.bottom ?: size.height,
                    ) {
                        strokes.forEach {
                            drawStroke(it.previewPoints, it.color)
                        }
                        drawStroke(previewPoints, activeStrokeColor)
                    }
                } else {
                    val preview = mosaicPreview
                    val imageRect = imageInformation?.imageViewRect
                    val hasStroke = strokes.isNotEmpty() || (isDrawing && previewPoints.isNotEmpty())
                    if (preview != null && imageRect != null && hasStroke) {
                        drawIntoCanvas { composeCanvas ->
                            val nativeCanvas = composeCanvas.nativeCanvas
                            val bounds = RectF(
                                imageRect.left,
                                imageRect.top,
                                imageRect.right,
                                imageRect.bottom,
                            )
                            val maskPath = AndroidPath()

                            fun addMaskStroke(points: List<Offset>) {
                                if (points.isEmpty()) return
                                if (points.size == 1) {
                                    maskPath.addCircle(
                                        points.first().x,
                                        points.first().y,
                                        previewStrokeWidth / 2f,
                                        AndroidPath.Direction.CW,
                                    )
                                    return
                                }

                                val centerline = AndroidPath().apply {
                                    moveTo(points.first().x, points.first().y)
                                    points.drop(1).forEach { point ->
                                        lineTo(point.x, point.y)
                                    }
                                }
                                val strokeMask = AndroidPath()
                                val maskPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                                    setStyle(AndroidPaint.Style.STROKE)
                                    setStrokeWidth(previewStrokeWidth)
                                    setStrokeCap(AndroidPaint.Cap.ROUND)
                                    setStrokeJoin(AndroidPaint.Join.ROUND)
                                }
                                maskPaint.getFillPath(centerline, strokeMask)
                                maskPath.addPath(strokeMask)
                            }

                            strokes.forEach { addMaskStroke(it.previewPoints) }
                            if (isDrawing) addMaskStroke(previewPoints)

                            val saveCount = nativeCanvas.save()
                            try {
                                nativeCanvas.clipRect(bounds)
                                nativeCanvas.clipPath(maskPath)
                                nativeCanvas.drawBitmap(
                                    preview,
                                    null,
                                    bounds,
                                    AndroidPaint().apply {
                                        isFilterBitmap = false
                                        isDither = false
                                    },
                                )
                            } finally {
                                nativeCanvas.restoreToCount(saveCount)
                            }
                        }
                    }
                }
            }
        }

        if (showColorPalette) {
            StrokeColorPalette(
                selectedColor = color,
                onColorSelected = { color = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }

        CanvasBottomBar(
            onConfirm = {
                strokes.forEach { onAddAction(it.action) }
                onCancel()
            },
            onCancel = onCancel,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionButton(
                    canDo = strokes.isNotEmpty(),
                    onDo = {
                        undoneStrokes += strokes.last()
                        strokes = strokes.dropLast(1)
                    },
                    imageVector = Icons.AutoMirrored.Filled.Undo,
                    contentDescription = R.string.undo,
                )
                ActionButton(
                    canDo = undoneStrokes.isNotEmpty(),
                    onDo = {
                        strokes += undoneStrokes.last()
                        undoneStrokes = undoneStrokes.dropLast(1)
                    },
                    imageVector = Icons.AutoMirrored.Filled.Redo,
                    contentDescription = R.string.redo,
                )
            }
        }
    }
}

/**
 * Result of applying all completed mosaic strokes in order.
 */
private data class MosaicSnapshot(
    val bitmap: ImageBitmap,
    val strokeCount: Int,
)

/**
 * A stroke drawn in this screen that hasn't been committed yet.
 */
private data class PendingStroke(
    val action: Action,
    val previewPoints: List<Offset>,
    val color: Color,
)
