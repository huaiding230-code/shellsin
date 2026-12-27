/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.shell.photoeditor.ui.ReplacementInstruction
import dev.shell.photoeditor.ui.ReplacementSearchResult
import dev.shell.photoeditor.ui.VisualCharacterHint
import dev.shell.photoeditor.ui.composables.CanvasImage
import dev.shell.photoeditor.ui.composables.ImageInformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.hypot

@Composable
internal fun ReplacementScreen(
    imageBitmap: ImageBitmap,
    onFindTargets: suspend (String) -> ReplacementSearchResult,
    onApply: (ReplacementInstruction, List<VisualCharacterHint>, List<VisualCharacterHint>) -> Unit,
    isProcessing: Boolean,
    onCancel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var command by remember(imageBitmap) { mutableStateOf("") }
    var result by remember(imageBitmap) { mutableStateOf<ReplacementSearchResult?>(null) }
    var selectedIds by remember(imageBitmap) { mutableStateOf<Set<Int>>(emptySet()) }
    var isSearching by remember(imageBitmap) { mutableStateOf(false) }
    var searchError by remember(imageBitmap) { mutableStateOf<String?>(null) }
    var imageInformation by remember(imageBitmap) { mutableStateOf<ImageInformation?>(null) }
    var expandedImageInformation by remember(imageBitmap) { mutableStateOf<ImageInformation?>(null) }
    var showExpandedPreview by remember(imageBitmap) { mutableStateOf(false) }

    BackHandler(enabled = !isProcessing, onBack = onCancel)

    val currentResult = result
    val candidates = currentResult?.candidates.orEmpty()
    val selected = candidates.filter { it.id in selectedIds }

    fun toggleCandidateAt(viewPosition: Offset, info: ImageInformation) {
        if (!info.imageViewRect.contains(viewPosition)) return
        val imagePoint = info.viewOffsetToOriginalBitmap(viewPosition)
        val nearest = candidates.minByOrNull { hint ->
            hypot(
                hint.normalizedCenterX * imageBitmap.width - imagePoint.x,
                hint.normalizedCenterY * imageBitmap.height - imagePoint.y,
            )
        } ?: return
        val distance = hypot(
            nearest.normalizedCenterX * imageBitmap.width - imagePoint.x,
            nearest.normalizedCenterY * imageBitmap.height - imagePoint.y,
        )
        if (distance <= maxOf(24f, imageBitmap.width * 0.035f)) {
            selectedIds = if (nearest.id in selectedIds) {
                selectedIds - nearest.id
            } else {
                selectedIds + nearest.id
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("输入要修改的内容", style = MaterialTheme.typography.titleMedium)
        Text(
            "例如：把460000.00改成123456.78，或把合计金额里的5改成7。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = command,
            onValueChange = {
                command = it
                result = null
                selectedIds = emptySet()
                searchError = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("修改指令") },
            placeholder = { Text("把460000.00改成123456.78") },
            enabled = !isSearching && !isProcessing,
            minLines = 1,
            maxLines = 3,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    scope.launch {
                        isSearching = true
                        result = null
                        selectedIds = emptySet()
                        searchError = null
                        try {
                            val found = onFindTargets(command)
                            result = found
                            selectedIds = found.initialSelectionIds
                            searchError = found.error
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            searchError = failure.message ?: "查找目标失败。"
                        } finally {
                            isSearching = false
                        }
                    }
                },
                enabled = command.isNotBlank() && !isSearching && !isProcessing,
            ) { Text("查找目标") }
            if (isSearching || isProcessing) {
                CircularProgressIndicator(modifier = Modifier.height(26.dp))
                Text(if (isSearching) "正在识别并定位…" else "正在处理…")
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .pointerInput(currentResult, imageInformation) {
                    detectTapGestures { position ->
                        val info = imageInformation ?: return@detectTapGestures
                        toggleCandidateAt(position, info)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            CanvasImage(
                imageBitmap = imageBitmap,
                cropRect = null,
                modifier = Modifier.fillMaxSize().padding(4.dp),
                onImageInformation = { imageInformation = it },
            )
            TextButton(
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                onClick = {
                    expandedImageInformation = null
                    showExpandedPreview = true
                },
                enabled = !isSearching && !isProcessing,
            ) {
                Text("放大查看")
            }
        }

        if (showExpandedPreview) {
            Dialog(
                onDismissRequest = { showExpandedPreview = false },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().pointerInput(
                            currentResult,
                            expandedImageInformation,
                        ) {
                            detectTapGestures { position ->
                                val info = expandedImageInformation
                                    ?: return@detectTapGestures
                                toggleCandidateAt(position, info)
                            }
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        CanvasImage(
                            imageBitmap = imageBitmap,
                            cropRect = null,
                            modifier = Modifier.fillMaxSize().padding(8.dp),
                            onImageInformation = { expandedImageInformation = it },
                        )
                        Text(
                            "放大预览 · 点击字符可选择",
                            modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        TextButton(
                            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                            onClick = { showExpandedPreview = false },
                        ) {
                            Text("完成")
                        }
                    }
                }
            }
        }

        searchError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        if (currentResult != null && currentResult.error == null) {
            val instruction = currentResult.instruction
            if (instruction != null) {
                Text(
                    text = "目标：${instruction.sourceText} → 替换为：${instruction.replacementText}" +
                        (instruction.contextText?.let { " · 位置：$it" } ?: ""),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Text(
                text = if (instruction != null &&
                    dev.shell.photoeditor.ui.ReplacementInstructionParser.graphemes(instruction.sourceText).size > 1
                ) {
                    "找到 ${currentResult.matchCount} 组连续字符，每组 ${dev.shell.photoeditor.ui.ReplacementInstructionParser.graphemes(instruction.sourceText).size} 个字格；默认选中唯一匹配组，可逐字确认。"
                } else if (candidates.size > 1) {
                    "找到 ${candidates.size} 个候选。点选图片中的字符或下方条目，确认实际要修改的位置。"
                } else {
                    "已定位到一个候选，请确认后执行。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(candidates, key = { it.id }) { candidate ->
                    val checked = candidate.id in selectedIds
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isProcessing) {
                                selectedIds = if (checked) selectedIds - candidate.id
                                else selectedIds + candidate.id
                            },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { selectedIds =
                                    if (it) selectedIds + candidate.id else selectedIds - candidate.id
                                },
                                enabled = !isProcessing,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text("目标字符：${candidate.text}")
                                Text(
                                    candidate.context.ifBlank { "OCR 识别行未提供上下文" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Text(
                text = "先输入指令并查找。OCR 只帮助识别文字和大致位置，实际字形边界由像素算法重新扫描原图。",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        ) {
            Button(onClick = onCancel, enabled = !isProcessing && !isSearching) {
                Text("取消")
            }
            val ready = currentResult?.instruction != null &&
                selected.isNotEmpty() &&
                !isSearching && !isProcessing
            Button(
                onClick = {
                    val instruction = currentResult?.instruction ?: return@Button
                    onApply(instruction, selected, currentResult.references)
                },
                enabled = ready,
            ) {
                Text("确认替换（${selected.size}）")
            }
        }
    }
}
