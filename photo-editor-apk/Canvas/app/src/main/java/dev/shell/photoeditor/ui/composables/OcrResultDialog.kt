/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui.composables

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.shell.photoeditor.ui.OcrTextRegion
import dev.shell.photoeditor.ui.formatOcrRegions
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun OcrResultDialog(
    bitmap: ImageBitmap,
    regions: List<OcrTextRegion>,
    onDismiss: () -> Unit,
    onCopyText: (String) -> Unit,
) {
    val selectedIds = remember(regions) { mutableStateListOf<Int>() }
    var zoom by remember(bitmap) { mutableFloatStateOf(1f) }
    var pan by remember(bitmap) { mutableStateOf(Offset.Zero) }
    val currentZoom by rememberUpdatedState(zoom)
    val currentPan by rememberUpdatedState(pan)

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val nextZoom = (zoom * zoomChange).coerceIn(1f, 5f)
        val zoomRatio = nextZoom / zoom
        zoom = nextZoom
        pan = if (nextZoom <= 1f) Offset.Zero else pan * zoomRatio + panChange
    }

    val selectedRegions = regions.filter { it.id in selectedIds }
    val selectedText = remember(selectedRegions) { formatOcrRegions(selectedRegions) }
    val allText = remember(regions) { formatOcrRegions(regions) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF151515)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("文字识别", color = Color.White)
                    Text(
                        "点击文字框可多选 · 双指缩放 · 拖动查看",
                        color = Color(0xFFBDBDBD),
                    )
                }
                TextButton(
                    onClick = {
                        zoom = 1f
                        pan = Offset.Zero
                    },
                    enabled = zoom > 1.01f || pan != Offset.Zero,
                ) {
                    Text("复位")
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "关闭",
                        tint = Color.White,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .background(Color(0xFF080808)),
                contentAlignment = Alignment.Center,
            ) {
                if (regions.isEmpty()) {
                    Text("没有识别到文字", color = Color.White)
                } else {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(bitmap, regions) {
                                detectTapGestures { tap ->
                                    val fitScale = min(
                                        size.width / bitmap.width.toFloat(),
                                        size.height / bitmap.height.toFloat(),
                                    )
                                    val baseWidth = bitmap.width * fitScale
                                    val baseHeight = bitmap.height * fitScale
                                    val baseLeft = (size.width - baseWidth) / 2f
                                    val baseTop = (size.height - baseHeight) / 2f
                                    val center = Offset(size.width / 2f, size.height / 2f)
                                    val imagePoint = Offset(
                                        x = (tap.x - center.x - currentPan.x) / currentZoom + center.x,
                                        y = (tap.y - center.y - currentPan.y) / currentZoom + center.y,
                                    )
                                    val sourceX = (imagePoint.x - baseLeft) / fitScale
                                    val sourceY = (imagePoint.y - baseTop) / fitScale
                                    val hitSlop = 10f / (fitScale * currentZoom)
                                    val hit = regions.asSequence()
                                        .filter { region ->
                                            sourceX >= region.left - hitSlop &&
                                                sourceX <= region.right + hitSlop &&
                                                sourceY >= region.top - hitSlop &&
                                                sourceY <= region.bottom + hitSlop
                                        }
                                        .minByOrNull { region ->
                                            (region.right - region.left) *
                                                (region.bottom - region.top)
                                        }

                                    if (hit != null) {
                                        if (hit.id in selectedIds) {
                                            selectedIds.remove(hit.id)
                                        } else {
                                            selectedIds.add(hit.id)
                                        }
                                    }
                                }
                            }
                            .transformable(state = transformState),
                    ) {
                        val fitScale = min(
                            size.width / bitmap.width.toFloat(),
                            size.height / bitmap.height.toFloat(),
                        )
                        val baseWidth = bitmap.width * fitScale
                        val baseHeight = bitmap.height * fitScale
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val baseLeft = (size.width - baseWidth) / 2f
                        val baseTop = (size.height - baseHeight) / 2f
                        val drawScale = fitScale * zoom
                        val drawLeft = center.x + (baseLeft - center.x) * zoom + pan.x
                        val drawTop = center.y + (baseTop - center.y) * zoom + pan.y
                        val drawWidth = baseWidth * zoom
                        val drawHeight = baseHeight * zoom

                        drawImage(
                            image = bitmap,
                            dstOffset = IntOffset(
                                drawLeft.roundToInt(),
                                drawTop.roundToInt(),
                            ),
                            dstSize = IntSize(
                                drawWidth.roundToInt(),
                                drawHeight.roundToInt(),
                            ),
                        )

                        regions.forEach { region ->
                            val isSelected = region.id in selectedIds
                            val left = drawLeft + region.left * drawScale
                            val top = drawTop + region.top * drawScale
                            val right = drawLeft + region.right * drawScale
                            val bottom = drawTop + region.bottom * drawScale
                            val rectTopLeft = Offset(left, top)
                            val rectSize = Size(
                                (right - left).coerceAtLeast(1f),
                                (bottom - top).coerceAtLeast(1f),
                            )

                            drawRect(
                                color = if (isSelected) {
                                    Color(0x5542A5F5)
                                } else {
                                    Color(0x22FFC107)
                                },
                                topLeft = rectTopLeft,
                                size = rectSize,
                                style = Fill,
                            )
                            drawRect(
                                color = if (isSelected) {
                                    Color(0xFF64B5F6)
                                } else {
                                    Color(0xFFFFD54F)
                                },
                                topLeft = rectTopLeft,
                                size = rectSize,
                                style = Stroke(width = 2.dp.toPx()),
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF202020))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已选中 ${selectedIds.size} 个文字框",
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { selectedIds.clear() },
                        enabled = selectedIds.isNotEmpty(),
                    ) {
                        Text("清除选择")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { if (selectedText.isNotBlank()) onCopyText(selectedText) },
                        enabled = selectedText.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("复制选中")
                    }
                    OutlinedButton(
                        onClick = { if (allText.isNotBlank()) onCopyText(allText) },
                        enabled = allText.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("复制全部")
                    }
                }
            }
        }
    }
}
