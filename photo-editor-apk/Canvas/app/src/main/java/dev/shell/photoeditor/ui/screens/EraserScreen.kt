/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.shell.photoeditor.R
import dev.shell.photoeditor.ext.LaMaInpaintingEngine
import dev.shell.photoeditor.ext.applyEraserPatch
import dev.shell.photoeditor.models.Action
import dev.shell.photoeditor.ui.composables.ActionButton
import dev.shell.photoeditor.ui.composables.CanvasBottomBar
import dev.shell.photoeditor.ui.composables.CanvasImage
import dev.shell.photoeditor.ui.composables.ImageInformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ERASER_BRUSH_WIDTH = 32f

/**
 * Remove text or objects with local AI inpainting.
 * The model session exists only while this editing screen is active.
 */
@Composable
fun EraserScreen(
    imageBitmap: androidx.compose.ui.graphics.ImageBitmap,
    onAddAction: (Action) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    var imageInformation by remember { mutableStateOf<ImageInformation?>(null) }
    var isDrawing by remember { mutableStateOf(false) }
    var previewPoints by remember { mutableStateOf(emptyList<Offset>()) }
    var imagePoints by remember { mutableStateOf(emptyList<IntOffset>()) }
    var strokes by remember { mutableStateOf(emptyList<Action.Drawing.Eraser>()) }
    var undoneStrokes by remember { mutableStateOf(emptyList<Action.Drawing.Eraser>()) }
    var outputBitmap by remember { mutableStateOf(imageBitmap) }
    var isProcessing by remember { mutableStateOf(false) }
    var showError by remember { mutableStateOf(false) }
    val engineHolder = remember { mutableStateOf<LaMaInpaintingEngine?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { engineHolder.value?.close() }
            engineHolder.value = null
        }
    }

    fun rebuildPreview(actions: List<Action.Drawing.Eraser>) {
        isProcessing = true
        scope.launch {
            try {
                outputBitmap = withContext(Dispatchers.Default) {
                    actions.fold(imageBitmap) { current, action ->
                        val patch = action.patchBitmap ?: return@fold current
                        current.applyEraserPatch(patch, action.patchOffset)
                    }
                }
            } finally {
                isProcessing = false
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
                imageBitmap = outputBitmap,
                cropRect = null,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) { imageInformation = it }

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(imageInformation, isProcessing) {
                        detectDragGestures(
                            onDragStart = { offset ->
                                val info = imageInformation
                                isDrawing = !isProcessing &&
                                    info != null &&
                                    info.imageViewRect.contains(offset)
                                if (isDrawing) {
                                    previewPoints = listOf(offset)
                                    imagePoints = listOf(
                                        info!!.viewOffsetToOriginalBitmap(offset).let {
                                            IntOffset(
                                                it.x.coerceIn(0, outputBitmap.width - 1),
                                                it.y.coerceIn(0, outputBitmap.height - 1),
                                            )
                                        }
                                    )
                                }
                            },
                            onDragEnd = {
                                val points = imagePoints.toList()
                                if (isDrawing && points.isNotEmpty() && !isProcessing) {
                                    isProcessing = true
                                    val baseBitmap = outputBitmap
                                    scope.launch {
                                        try {
                                            val activeEngine = engineHolder.value
                                                ?: withContext(Dispatchers.IO) {
                                                    LaMaInpaintingEngine.create(context)
                                                }.also { engineHolder.value = it }

                                            val patch = withContext(Dispatchers.Default) {
                                                activeEngine.erase(
                                                    image = baseBitmap,
                                                    points = points,
                                                    brushSize = ERASER_BRUSH_WIDTH,
                                                )
                                            }
                                            val action = Action.Drawing.Eraser(
                                                marker = Action.Drawing.Marker(
                                                    points = points,
                                                    color = Color.Transparent,
                                                    strokeWidth = ERASER_BRUSH_WIDTH,
                                                ),
                                                patchBitmap = patch.bitmap,
                                                patchOffset = patch.offset,
                                            )
                                            outputBitmap = withContext(Dispatchers.Default) {
                                                baseBitmap.applyEraserPatch(patch.bitmap, patch.offset)
                                            }
                                            strokes = strokes + action
                                            undoneStrokes = emptyList()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Throwable) {
                                            showError = true
                                        } finally {
                                            isProcessing = false
                                        }
                                    }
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
                                if (!isDrawing || isProcessing) return@detectDragGestures
                                val info = imageInformation ?: return@detectDragGestures
                                previewPoints = previewPoints + change.position
                                imagePoints = imagePoints + info.viewOffsetToOriginalBitmap(
                                    change.position,
                                ).let {
                                    IntOffset(
                                        it.x.coerceIn(0, outputBitmap.width - 1),
                                        it.y.coerceIn(0, outputBitmap.height - 1),
                                    )
                                }
                            },
                        )
                    },
            ) {
                val previewStrokeWidth = imageInformation?.let { info ->
                    ERASER_BRUSH_WIDTH * info.imageViewRect.width / info.bitmapSize.width
                } ?: 8.dp.toPx()

                if (isDrawing && previewPoints.isNotEmpty()) {
                    val path = Path().apply {
                        moveTo(previewPoints.first().x, previewPoints.first().y)
                        previewPoints.drop(1).forEach { lineTo(it.x, it.y) }
                    }
                    if (previewPoints.size == 1) {
                        drawCircle(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                            radius = previewStrokeWidth / 2f,
                            center = previewPoints.first(),
                        )
                    } else {
                        drawPath(
                            path = path,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                            style = Stroke(
                                width = previewStrokeWidth,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }

            if (isProcessing) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
        }

        CanvasBottomBar(
            onConfirm = {
                if (!isProcessing) {
                    strokes.forEach(onAddAction)
                    onCancel()
                }
            },
            onCancel = { if (!isProcessing) onCancel() },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionButton(
                    canDo = strokes.isNotEmpty() && !isProcessing,
                    onDo = {
                        undoneStrokes = undoneStrokes + strokes.last()
                        strokes = strokes.dropLast(1)
                        rebuildPreview(strokes)
                    },
                    imageVector = Icons.AutoMirrored.Filled.Undo,
                    contentDescription = R.string.undo,
                )
                ActionButton(
                    canDo = undoneStrokes.isNotEmpty() && !isProcessing,
                    onDo = {
                        strokes = strokes + undoneStrokes.last()
                        undoneStrokes = undoneStrokes.dropLast(1)
                        rebuildPreview(strokes)
                    },
                    imageVector = Icons.AutoMirrored.Filled.Redo,
                    contentDescription = R.string.redo,
                )
            }
        }
    }

    if (showError) {
        AlertDialog(
            onDismissRequest = { showError = false },
            title = { Text(stringResource(R.string.edit_mode_eraser)) },
            text = { Text(stringResource(R.string.eraser_failed)) },
            confirmButton = {
                TextButton(onClick = { showError = false }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
}
