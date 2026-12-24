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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.shell.photoeditor.ui.OcrTextLine
import dev.shell.photoeditor.ui.OcrTextRegion
import dev.shell.photoeditor.ui.OcrCharacterRegion
import dev.shell.photoeditor.ui.formatOcrTextLine
import dev.shell.photoeditor.ui.groupOcrTextRegions
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private enum class OcrSelectionMode {
    ROW,
    COLUMN,
}

private data class OcrColumnCluster(
    val regions: MutableList<OcrTextRegion> = mutableListOf(),
) {
    val centerX: Float
        get() = medianValue(regions.map { (it.left + it.right) / 2f })

    val medianWidth: Float
        get() = medianValue(regions.map { (it.right - it.left).coerceAtLeast(1f) })

    val medianHeight: Float
        get() = medianValue(regions.map { it.height })
}

private fun medianValue(values: List<Float>): Float {
    val sorted = values.sorted()
    if (sorted.isEmpty()) return 0f
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2f
    } else {
        sorted[middle]
    }
}

private fun verticalDistance(first: OcrTextRegion, second: OcrTextRegion): Float =
    when {
        first.bottom < second.top -> second.top - first.bottom
        second.bottom < first.top -> first.top - second.bottom
        else -> 0f
    }

private fun groupOcrTextColumns(input: List<OcrTextRegion>): List<OcrTextLine> {
    if (input.isEmpty()) return emptyList()

    // Wide OCR boxes are horizontal text lines, not members of a vertical column.
    // Keep them as independent selectable rows in column mode.
    val horizontalRegions = input.filter { region ->
        val width = (region.right - region.left).coerceAtLeast(1f)
        width >= maxOf(region.height * 1.6f, region.height + 8f) &&
            region.text.length >= 2
    }
    val verticalRegions = input - horizontalRegions.toSet()

    val regions = verticalRegions.sortedWith(
        compareBy<OcrTextRegion> { (it.left + it.right) / 2f }.thenBy { it.top }
    )
    val clusters = mutableListOf<OcrColumnCluster>()

    for (region in regions) {
        val regionWidth = (region.right - region.left).coerceAtLeast(1f)
        val match = clusters.mapNotNull { column ->
            val centerDistance = abs((region.left + region.right) / 2f - column.centerX)
            val horizontalTolerance = maxOf(6f, min(regionWidth, column.medianWidth) * 0.45f)
            val overlapRatio = column.regions.maxOfOrNull { other ->
                val overlap = (min(region.right, other.right) - maxOf(region.left, other.left))
                    .coerceAtLeast(0f)
                overlap / min(
                    regionWidth,
                    (other.right - other.left).coerceAtLeast(1f),
                )
            } ?: 0f
            val nearestVerticalGap = column.regions.minOfOrNull { other ->
                verticalDistance(region, other)
            } ?: Float.MAX_VALUE
            val verticalTolerance = maxOf(
                10f,
                min(region.height, column.medianHeight) * 1.6f,
            )
            val sameColumn = overlapRatio >= 0.35f || centerDistance <= horizontalTolerance
            val verticallyAdjacent = nearestVerticalGap <= verticalTolerance

            if (sameColumn && verticallyAdjacent) {
                column to (centerDistance / horizontalTolerance +
                    nearestVerticalGap / verticalTolerance)
            } else {
                null
            }
        }.minByOrNull { it.second }?.first

        if (match != null) {
            match.regions += region
        } else {
            clusters += OcrColumnCluster(mutableListOf(region))
        }
    }

    val verticalColumns = clusters
        // Traditional vertical text is read from right to left.
        .sortedByDescending { it.centerX }
        .map { column ->
            OcrTextLine(
                id = 0,
                regions = column.regions.sortedWith(
                    compareBy<OcrTextRegion> { it.top }.thenBy { it.left }
                ),
            )
        }

    val horizontalRows = groupOcrTextRegions(horizontalRegions)
    return (verticalColumns + horizontalRows)
        .sortedWith(
            compareBy<OcrTextLine> { it.top }
                .thenByDescending { (it.left + it.right) / 2f }
        )
        .mapIndexed { index, group ->
            OcrTextLine(id = index, regions = group.regions)
        }
}

// Horizontal blocks and vertically continuous columns remain independent selection units.
private fun formatOcrColumn(column: OcrTextLine): String =
    column.regions.sortedWith(
        compareBy<OcrTextRegion> { it.top }.thenBy { it.left }
    ).joinToString(separator = "") { it.text }.trim()

private fun formatOcrGroup(group: OcrTextLine, mode: OcrSelectionMode): String =
    when (mode) {
        OcrSelectionMode.ROW -> formatOcrTextLine(group)
        OcrSelectionMode.COLUMN -> {
            val width = (group.right - group.left).coerceAtLeast(1f)
            val height = (group.bottom - group.top).coerceAtLeast(1f)
            // Horizontal text blocks kept separate in column mode still use left-to-right spacing.
            if (width >= maxOf(height * 1.6f, height + 8f)) {
                formatOcrTextLine(group)
            } else {
                formatOcrColumn(group)
            }
        }
    }

@Composable
internal fun OcrResultDialog(
    bitmap: ImageBitmap,
    regions: List<OcrTextRegion>,
    onDismiss: () -> Unit,
    onCopyText: (String) -> Unit,
    onReplaceCharacters: (
        List<OcrCharacterRegion>,
        List<OcrCharacterRegion>,
        List<String>,
    ) -> Unit,
    isReplacementProcessing: Boolean,
) {
    var showReplacement by remember(bitmap) { mutableStateOf(false) }
    val characters = remember(regions) { regions.flatMap { it.characters } }
    var selectionMode by remember { mutableStateOf(OcrSelectionMode.ROW) }
    val groups = remember(regions, selectionMode) {
        when (selectionMode) {
            OcrSelectionMode.ROW -> groupOcrTextRegions(regions)
            OcrSelectionMode.COLUMN -> groupOcrTextColumns(regions)
        }
    }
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

    // Keep the user's tap order; do not re-sort selected rows or columns by image position.
    val selectedGroups = selectedIds.mapNotNull { selectedId ->
        groups.firstOrNull { it.id == selectedId }
    }
    val selectedText = selectedGroups
        .joinToString(separator = " ") { formatOcrGroup(it, selectionMode) }
        .trim()
    // Copy all follows the active row/column grouping and reading order.
    val allText = groups
        .joinToString(separator = " ") { formatOcrGroup(it, selectionMode) }
        .trim()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF151515)),
        ) {
            if (showReplacement) {
                CharacterReplacementContent(
                    bitmap = bitmap,
                    characters = characters,
                    isProcessing = isReplacementProcessing,
                    onBack = { showReplacement = false },
                    onReplace = { selected, references, replacements ->
                        onReplaceCharacters(selected, references, replacements)
                    },
                )
            } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("文字识别", color = Color.White)
                    Text(
                        "当前按${if (selectionMode == OcrSelectionMode.ROW) "排" else "列"}选择 · 已选 ${selectedIds.size} 项",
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
                            .pointerInput(bitmap, regions, selectionMode) {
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

                                    val hit = when (selectionMode) {
                                        OcrSelectionMode.ROW -> {
                                            if (sourceX in 0f..bitmap.width.toFloat()) {
                                                groups.asSequence()
                                                    .filter { group ->
                                                        sourceY >= group.top - hitSlop &&
                                                            sourceY <= group.bottom + hitSlop
                                                    }
                                                    .minByOrNull { group ->
                                                        abs(sourceY - group.centerY)
                                                    }
                                            } else {
                                                null
                                            }
                                        }
                                        OcrSelectionMode.COLUMN -> {
                                            if (sourceY in 0f..bitmap.height.toFloat()) {
                                                groups.asSequence()
                                                    .filter { group ->
                                                        sourceX >= group.left - hitSlop &&
                                                            sourceX <= group.right + hitSlop &&
                                                            sourceY >= group.top - hitSlop &&
                                                            sourceY <= group.bottom + hitSlop
                                                    }
                                                    .minByOrNull { group ->
                                                        val horizontalDistance = abs(
                                                            sourceX - (group.left + group.right) / 2f
                                                        )
                                                        val verticalDistance = abs(
                                                            sourceY - (group.top + group.bottom) / 2f
                                                        )
                                                        horizontalDistance + verticalDistance * 0.35f
                                                    }
                                            } else {
                                                null
                                            }
                                        }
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

                        groups.forEach { group ->
                            val isSelected = group.id in selectedIds
                            group.regions.forEach { region ->
                                val horizontalPadding = maxOf(1f, region.height * 0.06f)
                                val verticalPadding = maxOf(1f, region.height * 0.05f)
                                val regionLeft = (region.left - horizontalPadding).coerceAtLeast(0f)
                                val regionTop = (region.top - verticalPadding).coerceAtLeast(0f)
                                val regionRight = (region.right + horizontalPadding)
                                    .coerceAtMost(bitmap.width.toFloat())
                                val regionBottom = (region.bottom + verticalPadding)
                                    .coerceAtMost(bitmap.height.toFloat())
                                val rectTopLeft = Offset(
                                    drawLeft + regionLeft * drawScale,
                                    drawTop + regionTop * drawScale,
                                )
                                val rectSize = Size(
                                    ((regionRight - regionLeft) * drawScale).coerceAtLeast(1f),
                                    ((regionBottom - regionTop) * drawScale).coerceAtLeast(1f),
                                )

                                drawRect(
                                    color = if (isSelected) {
                                        Color(0x6642A5F5)
                                    } else {
                                        Color(0x55808080)
                                    },
                                    topLeft = rectTopLeft,
                                    size = rectSize,
                                    style = Fill,
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF202020))
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        selectedIds.clear()
                        selectionMode = if (selectionMode == OcrSelectionMode.ROW) {
                            OcrSelectionMode.COLUMN
                        } else {
                            OcrSelectionMode.ROW
                        }
                    },
                    modifier = Modifier.weight(0.8f),
                ) {
                    Text(if (selectionMode == OcrSelectionMode.ROW) "按列" else "按排")
                }
                Button(
                    onClick = { if (selectedText.isNotBlank()) onCopyText(selectedText) },
                    enabled = selectedText.isNotBlank(),
                    modifier = Modifier.weight(1.1f),
                ) {
                    Text("复制选中")
                }
                OutlinedButton(
                    onClick = { if (allText.isNotBlank()) onCopyText(allText) },
                    enabled = allText.isNotBlank(),
                    modifier = Modifier.weight(0.95f),
                ) {
                    Text("复制全部")
                }
                OutlinedButton(
                    onClick = { showReplacement = true },
                    enabled = characters.isNotEmpty() && !isReplacementProcessing,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("文字替换")
                }
            }
            }
        }
    }
}
