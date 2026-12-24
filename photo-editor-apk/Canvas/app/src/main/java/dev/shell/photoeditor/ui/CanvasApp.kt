/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import androidx.compose.ui.graphics.asAndroidBitmap
import dev.shell.photoeditor.R
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.OCRResult
import com.paddle.ocr.util.OpenCVUtils
import dev.shell.photoeditor.models.EditMode
import dev.shell.photoeditor.ui.composables.CanvasTopAppBar
import dev.shell.photoeditor.ui.composables.HistorySheet
import dev.shell.photoeditor.ui.navigation.CanvasNavDisplay
import dev.shell.photoeditor.ui.navigation.Screen
import dev.shell.photoeditor.viewmodels.EditViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch


private data class OcrTextRegion(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerY: Float get() = (top + bottom) / 2f
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

private data class OcrTextLine(
    val regions: MutableList<OcrTextRegion> = mutableListOf(),
) {
    val centerY: Float
        get() = median(regions.map { it.centerY })

    val medianHeight: Float
        get() = median(regions.map { it.height })
}

private fun median(values: List<Float>): Float {
    val sorted = values.sorted()
    if (sorted.isEmpty()) return 0f
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2f
    } else {
        sorted[middle]
    }
}

private fun formatOcrResults(results: List<OCRResult>): String {
    val regions = results.mapNotNull { result ->
        val text = result.text.trim()
        if (text.isEmpty()) return@mapNotNull null
        val points = result.box.points
        OcrTextRegion(
            text = text,
            left = points.minOf { it.x },
            top = points.minOf { it.y },
            right = points.maxOf { it.x },
            bottom = points.maxOf { it.y },
        )
    }.sortedWith(compareBy<OcrTextRegion> { it.centerY }.thenBy { it.left })

    val lines = mutableListOf<OcrTextLine>()
    for (region in regions) {
        val match = lines.mapNotNull { line ->
            val centerDistance = kotlin.math.abs(region.centerY - line.centerY)
            val tolerance = maxOf(6f, minOf(region.height, line.medianHeight) * 0.45f)
            val overlapRatio = line.regions.maxOfOrNull { other ->
                val overlap = (minOf(region.bottom, other.bottom) - maxOf(region.top, other.top))
                    .coerceAtLeast(0f)
                overlap / minOf(region.height, other.height).coerceAtLeast(1f)
            } ?: 0f
            if (overlapRatio >= 0.35f || centerDistance <= tolerance) {
                line to (centerDistance / tolerance)
            } else {
                null
            }
        }.minByOrNull { it.second }?.first

        if (match != null) {
            match.regions += region
        } else {
            lines += OcrTextLine(mutableListOf(region))
        }
    }

    return lines
        .sortedBy { it.centerY }
        .joinToString("\n") { line ->
            val ordered = line.regions.sortedBy { it.left }
            buildString {
                var previous: OcrTextRegion? = null
                for (region in ordered) {
                    val prior = previous
                    if (prior != null) {
                        append(separatorBetweenRegions(prior, region))
                    }
                    append(region.text)
                    previous = region
                }
            }
        }
        .trim()
}

private fun separatorBetweenRegions(
    previous: OcrTextRegion,
    next: OcrTextRegion,
): String {
    val left = previous.text.lastOrNull() ?: return ""
    val right = next.text.firstOrNull() ?: return ""
    val horizontalGap = (next.left - previous.right).coerceAtLeast(0f)
    val typicalHeight = maxOf(previous.height, next.height, 1f)
    val gapRatio = horizontalGap / typicalHeight

    return when {
        gapRatio >= 1.0f -> "    "
        gapRatio >= 0.45f -> "  "
        gapRatio >= 0.18f -> " "
        left.isDigit() && right.isDigit() && gapRatio >= 0.07f -> " "
        else -> ""
    }
}

private fun isCjk(char: Char): Boolean =
    char in '\u3400'..'\u9fff' ||
        char in '\uf900'..'\ufaff' ||
        char in '\u3040'..'\u30ff' ||
        char in '\uac00'..'\ud7af'

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalMaterial3Api::class)
@Composable
fun CanvasApp(
    editViewModel: EditViewModel,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onSaveAs: () -> Unit,
    onShare: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val ocrScope = rememberCoroutineScope()
    val isWritable by editViewModel.isWritable.collectAsState()

    val canUndo by editViewModel.canUndo.collectAsState()
    val canRedo by editViewModel.canRedo.collectAsState()

    val history by editViewModel.currentSnapshot.collectAsState()
    var showHistory by remember { mutableStateOf(false) }

    val cropRect by editViewModel.cropRect.collectAsState()

    val adjustedBitmapWithActions by editViewModel.adjustedBitmapWithActions.collectAsState()
    val finalResultBitmap by editViewModel.finalResultBitmap.collectAsState()
    var ocrText by remember { mutableStateOf<String?>(null) }
    var ocrLoading by remember { mutableStateOf(false) }
    var ocrError by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current
    val ocrResultMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.72f

    fun extractText() {
        val bitmap = finalResultBitmap?.asAndroidBitmap() ?: return
        if (ocrLoading) return
        ocrLoading = true
        ocrError = false

        ocrScope.launch {
            var recognizer: PaddleOCR? = null
            try {
                check(OpenCVUtils.init(context)) { "OpenCV could not be initialized" }
                recognizer = PaddleOCR.create(
                    context,
                    PaddleOCRConfig(
                        detLimitSideLen = 64,
                        detLimitType = "min",
                        detMaxSideLimit = 4000,
                        recBatchSize = 1,
                    ),
                    EngineConfig(numThreads = 2),
                )
                val result = recognizer.recognize(bitmap)
                ocrText = formatOcrResults(result.results)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ocrError = true
            } finally {
                runCatching { recognizer?.release() }
                ocrLoading = false
            }
        }
    }

    var currentCategory by remember { mutableStateOf<EditMode.Category?>(null) }

    val navigationBackStack = remember { mutableStateListOf<Screen>(Screen.Home) }

    SharedTransitionScope { modifier ->
        CompositionLocalProvider(LocalSharedTransitionScope provides this) {
            Scaffold(
                modifier = modifier,
                topBar = {
                    CanvasTopAppBar(
                        canClose = navigationBackStack.size == 1,
                        onClose = onClose,
                        currentScreen = navigationBackStack.last(),
                        isWritable = isWritable,
                        onSave = onSave,
                        onSaveAs = onSaveAs,
                        onShare = onShare,
                        hasHistory = history.allElements.isNotEmpty(),
                        onShowHistory = { showHistory = true },
                        onExtractText = ::extractText,
                    )
                },
            ) { innerPadding ->
                CanvasNavDisplay(
                    navigationBackStack = navigationBackStack,
                    bitmapWithOverlayActions = adjustedBitmapWithActions ?: return@Scaffold,
                    finalResultBitmap = finalResultBitmap ?: return@Scaffold,
                    cropRect = cropRect ?: return@Scaffold,
                    onAddAction = editViewModel::addAction,
                    canUndo = canUndo,
                    canRedo = canRedo,
                    onUndo = editViewModel::undo,
                    onRedo = editViewModel::redo,
                    currentCategory = currentCategory,
                    onCategorySelected = { currentCategory = it },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding),
                )
            }

            if (ocrLoading) {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(stringResource(R.string.extract_text)) },
                    text = { CircularProgressIndicator() },
                    confirmButton = {},
                )
            }

            if (ocrText != null || ocrError) {
                val resultText = when {
                    ocrError -> stringResource(R.string.ocr_failed)
                    ocrText.isNullOrBlank() -> stringResource(R.string.ocr_empty)
                    else -> ocrText.orEmpty()
                }
                AlertDialog(
                    onDismissRequest = { ocrText = null; ocrError = false },
                    title = { Text(stringResource(R.string.ocr_result)) },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = ocrResultMaxHeight)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            SelectionContainer { Text(resultText) }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            clipboardManager.setText(AnnotatedString(resultText))
                            ocrText = null
                            ocrError = false
                        }) { Text(stringResource(R.string.copy_text)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { ocrText = null; ocrError = false }) {
                            Text(stringResource(R.string.close))
                        }
                    },
                )
            }

            if (showHistory) {
                HistorySheet(
                    history = history,
                    onGoTo = editViewModel::goToHistory,
                    onDismissRequest = { showHistory = false },
                )
            }
        }
    }
}
