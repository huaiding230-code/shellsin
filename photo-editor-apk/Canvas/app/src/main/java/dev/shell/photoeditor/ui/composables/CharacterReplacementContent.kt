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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.shell.photoeditor.ui.OcrCharacterRegion
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun CharacterReplacementContent(
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    characters: List<OcrCharacterRegion>,
    isProcessing: Boolean,
    onBack: () -> Unit,
    onReplace: (
        List<OcrCharacterRegion>,
        List<OcrCharacterRegion>,
        List<String>,
    ) -> Unit,
) {
    val selectedIds = remember(characters) { mutableStateListOf<Int>() }
    var replacementText by remember(characters) { mutableStateOf("") }
    var zoom by remember(bitmap) { mutableFloatStateOf(1f) }
    var pan by remember(bitmap) { mutableStateOf(Offset.Zero) }
    val currentZoom by rememberUpdatedState(zoom)
    val currentPan by rememberUpdatedState(pan)

    val selected = selectedIds.mapNotNull { id -> characters.firstOrNull { it.id == id } }
    val replacementCharacters = splitReplacementGraphemes(replacementText)
    val countMatches = selected.isNotEmpty() &&
        replacementCharacters.size == selected.size

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val nextZoom = (zoom * zoomChange).coerceIn(1f, 7f)
        val ratio = nextZoom / zoom
        zoom = nextZoom
        pan = if (nextZoom <= 1f) Offset.Zero else pan * ratio + panChange
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF202020))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack, enabled = !isProcessing) {
                Text("返回识别")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("文字替换", color = Color.White)
                Text(
                    "只选要修改的字符，自动参考相邻字形 · 已选 ${selected.size} 个",
                    color = Color(0xFFBDBDBD),
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .background(Color(0xFF080808)),
            contentAlignment = Alignment.Center,
        ) {
            if (characters.isEmpty()) {
                Text("没有可用的单字符定位信息", color = Color.White)
            } else {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(bitmap, characters, isProcessing) {
                            detectTapGestures { tap ->
                                if (isProcessing) return@detectTapGestures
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
                                val hit = characters.asSequence()
                                    .filter { character ->
                                        val left = character.quadrilateral.minOf { it.x }
                                        val top = character.quadrilateral.minOf { it.y }
                                        val right = character.quadrilateral.maxOf { it.x }
                                        val bottom = character.quadrilateral.maxOf { it.y }
                                        sourceX >= left && sourceX <= right &&
                                            sourceY >= top && sourceY <= bottom
                                    }
                                    .minByOrNull { character ->
                                        val cx = character.quadrilateral.map { it.x }.average().toFloat()
                                        val cy = character.quadrilateral.map { it.y }.average().toFloat()
                                        abs(sourceX - cx) + abs(sourceY - cy)
                                    }
                                hit?.let {
                                    if (it.id in selectedIds) selectedIds.remove(it.id)
                                    else selectedIds.add(it.id)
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
                    val scale = fitScale * zoom
                    val left = center.x + (baseLeft - center.x) * zoom + pan.x
                    val top = center.y + (baseTop - center.y) * zoom + pan.y

                    drawImage(
                        image = bitmap,
                        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                        dstSize = IntSize(
                            (baseWidth * zoom).roundToInt(),
                            (baseHeight * zoom).roundToInt(),
                        ),
                    )

                    characters.forEach { character ->
                        val isSelected = character.id in selectedIds
                        val points = character.quadrilateral
                        val path = Path().apply {
                            moveTo(left + points[0].x * scale, top + points[0].y * scale)
                            for (index in 1 until points.size) {
                                lineTo(left + points[index].x * scale, top + points[index].y * scale)
                            }
                            close()
                        }
                        drawPath(
                            path = path,
                            color = if (isSelected) Color(0x9942A5F5) else Color(0x77777777),
                            style = Fill,
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF202020))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = replacementText,
                onValueChange = { replacementText = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isProcessing && selected.isNotEmpty(),
                singleLine = true,
                label = { Text("替换内容") },
                placeholder = { Text("按选择顺序输入新字符") },
                supportingText = {
                    Text(
                        if (selected.isEmpty()) "先在图片上选择要替换的字符"
                        else "已选 ${selected.size} 个字符，需要输入 ${selected.size} 个字符"
                    )
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        selectedIds.clear()
                        replacementText = ""
                    },
                    enabled = !isProcessing && selected.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("清空选择")
                }
                Button(
                    onClick = {
                        onReplace(selected, characters, replacementCharacters)
                    },
                    enabled = !isProcessing && countMatches,
                    modifier = Modifier.weight(1.2f),
                ) {
                    if (isProcessing) {
                        CircularProgressIndicator()
                    } else {
                        Text("开始替换")
                    }
                }
            }
        }
    }
}

private fun splitReplacementGraphemes(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    val result = mutableListOf<String>()
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        result += text.substring(start, end)
        start = end
        end = iterator.next()
    }
    return result
}
