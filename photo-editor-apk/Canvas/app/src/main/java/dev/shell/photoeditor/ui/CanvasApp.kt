/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.Text as VisionText
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.shell.photoeditor.R
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import dev.shell.photoeditor.models.EditMode
import dev.shell.photoeditor.ui.composables.CanvasTopAppBar
import dev.shell.photoeditor.ui.composables.HistorySheet
import dev.shell.photoeditor.ui.navigation.CanvasNavDisplay
import dev.shell.photoeditor.ui.navigation.Screen
import dev.shell.photoeditor.viewmodels.EditViewModel

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalMaterial3Api::class)
@Composable
fun CanvasApp(
    editViewModel: EditViewModel,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onSaveAs: () -> Unit,
    onShare: () -> Unit,
) {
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
    var ocrFailureMessage by remember { mutableStateOf<String?>(null) }
    val clipboardManager = LocalClipboardManager.current
    val ocrResultMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.72f

    fun extractText() {
        if (ocrLoading) return

        fun captureOcrError(error: Throwable?) {
            if (ocrFailureMessage != null || error == null) return
            val detail = error.message?.trim()?.take(180)
            ocrFailureMessage = buildString {
                append(error.javaClass.simpleName)
                if (!detail.isNullOrEmpty()) append(": ").append(detail)
            }
        }

        ocrFailureMessage = null
        val currentBitmap = finalResultBitmap ?: return
        val bitmap = try {
            currentBitmap.asAndroidBitmap()
        } catch (error: Exception) {
            captureOcrError(error)
            ocrText = null
            ocrError = true
            return
        }

        if (bitmap.isRecycled) return

        val inputImage = try {
            InputImage.fromBitmap(bitmap, 0)
        } catch (error: Exception) {
            captureOcrError(error)
            ocrText = null
            ocrError = true
            return
        }

        ocrLoading = true
        ocrError = false
        ocrText = null

        var chineseResult: VisionText? = null
        var latinResult: VisionText? = null
        var completedRecognizers = 0
        var expectedRecognizers = 0

        var chineseRecognizer: TextRecognizer? = null
        var latinRecognizer: TextRecognizer? = null

        fun finishRecognition() {
            try {
                val chinese = chineseResult?.let {
                    listOf(OcrTileResult(it, offsetX = 0, offsetY = 0))
                }.orEmpty()
                val latin = latinResult?.let {
                    listOf(OcrTileResult(it, offsetX = 0, offsetY = 0))
                }.orEmpty()
                ocrText = formatOcrLines(chinese, latin)
                ocrError = chinese.isEmpty() && latin.isEmpty()
            } catch (error: Exception) {
                captureOcrError(error)
                ocrText = null
                ocrError = true
            } finally {
                try {
                    chineseRecognizer?.close()
                } catch (_: Exception) {
                }
                try {
                    latinRecognizer?.close()
                } catch (_: Exception) {
                }
                ocrLoading = false
            }
        }

        fun finishOneRecognizer() {
            completedRecognizers++
            if (completedRecognizers == expectedRecognizers) {
                finishRecognition()
            }
        }

        // Restore the known-working #40 sequence: create both recognizers first,
        // then submit both tasks in parallel. Do not close the Chinese recognizer
        // before constructing the Latin recognizer.
        chineseRecognizer = try {
            TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
        } catch (error: Exception) {
            captureOcrError(error)
            null
        }

        latinRecognizer = try {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } catch (error: Exception) {
            captureOcrError(error)
            null
        }

        expectedRecognizers =
            (if (chineseRecognizer != null) 1 else 0) +
            (if (latinRecognizer != null) 1 else 0)

        if (expectedRecognizers == 0) {
            finishRecognition()
            return
        }

        chineseRecognizer?.let { recognizer ->
            try {
                recognizer.process(inputImage)
                    .addOnSuccessListener { chineseResult = it }
                    .addOnFailureListener { captureOcrError(it) }
                    .addOnCompleteListener { finishOneRecognizer() }
            } catch (error: Exception) {
                captureOcrError(error)
                finishOneRecognizer()
            }
        }

        latinRecognizer?.let { recognizer ->
            try {
                recognizer.process(inputImage)
                    .addOnSuccessListener { latinResult = it }
                    .addOnFailureListener { captureOcrError(it) }
                    .addOnCompleteListener { finishOneRecognizer() }
            } catch (error: Exception) {
                captureOcrError(error)
                finishOneRecognizer()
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
                        canExtractText = finalResultBitmap != null,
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
                    onDismissRequest = { ocrText = null; ocrError = false; ocrFailureMessage = null },
                    title = { Text(stringResource(R.string.ocr_result)) },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = ocrResultMaxHeight)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            SelectionContainer {
                                Text(
                                    resultText + (ocrFailureMessage?.let { "\n\n$it" } ?: "")
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            clipboardManager.setText(AnnotatedString(resultText))
                            ocrText = null
                            ocrError = false
                            ocrFailureMessage = null
                        }) { Text(stringResource(R.string.copy_text)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { ocrText = null; ocrError = false; ocrFailureMessage = null }) {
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



private data class OcrTileResult(
    val result: VisionText,
    val offsetX: Int,
    val offsetY: Int,
)

private data class RecognizedChunk(
    val text: String,
    val bounds: Rect?,
    val order: Int,
)

private fun formatOcrLines(
    chinese: List<OcrTileResult>,
    latin: List<OcrTileResult>,
): String {
    val candidates = mutableListOf<RecognizedChunk>()
    var nextOrder = 0

    fun collect(results: List<OcrTileResult>) {
        results.forEach { tileResult ->
            val result = tileResult.result
            var collectedBlocks = 0

            result.textBlocks.forEach { block ->
                // Keep ML Kit's block text intact: it already contains the
                // recognizer's own line breaks and reading order for this block.
                val blockText = block.text.takeIf { it.isNotBlank() }
                    ?: block.lines
                        .map { it.text.trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")

                if (blockText.isNotBlank()) {
                    val bounds = block.boundingBox?.let {
                        Rect(it).apply {
                            offset(tileResult.offsetX, tileResult.offsetY)
                        }
                    }
                    candidates += RecognizedChunk(
                        text = blockText.trim(),
                        bounds = bounds,
                        order = nextOrder++,
                    )
                    collectedBlocks++
                }
            }

            // Some successful results expose the complete text without text blocks.
            if (collectedBlocks == 0 && result.text.isNotBlank()) {
                candidates += RecognizedChunk(
                    text = result.text.trim(),
                    bounds = null,
                    order = nextOrder++,
                )
            }
        }
    }

    collect(chinese)
    collect(latin)

    if (candidates.isEmpty()) return ""

    fun overlapRatio(first: Rect, second: Rect): Float {
        val left = max(first.left, second.left)
        val top = max(first.top, second.top)
        val right = min(first.right, second.right)
        val bottom = min(first.bottom, second.bottom)
        if (right <= left || bottom <= top) return 0f

        val intersection = (right - left).toLong() * (bottom - top).toLong()
        val firstArea = max(1, first.width()).toLong() * max(1, first.height()).toLong()
        val secondArea = max(1, second.width()).toLong() * max(1, second.height()).toLong()
        return intersection.toFloat() / min(firstArea, secondArea).toFloat()
    }

    fun normalized(text: String): String =
        text.lowercase().filterNot { it.isWhitespace() }

    fun isDuplicate(first: RecognizedChunk, second: RecognizedChunk): Boolean {
        val firstBounds = first.bounds ?: return false
        val secondBounds = second.bounds ?: return false
        val overlap = overlapRatio(firstBounds, secondBounds)
        if (overlap < 0.35f) return false

        val firstText = normalized(first.text)
        val secondText = normalized(second.text)
        if (firstText.isEmpty() || secondText.isEmpty()) return false

        if (firstText == secondText) return true

        // Overlapping tile passes can return a full paragraph in one result
        // and only a fragment of that same paragraph in another.
        return overlap >= 0.75f &&
            min(firstText.length, secondText.length) >= 4 &&
            (firstText.contains(secondText) || secondText.contains(firstText))
    }

    fun quality(chunk: RecognizedChunk): Int =
        normalized(chunk.text).length * 10 + chunk.text.length

    // Resolve only spatially overlapping duplicates. Distinct or partial
    // detections in separate image areas are retained.
    val uniqueChunks = mutableListOf<RecognizedChunk>()
    candidates.sortedWith(
        compareBy<RecognizedChunk>(
            { it.bounds?.top ?: Int.MAX_VALUE },
            { it.bounds?.left ?: Int.MAX_VALUE },
            { it.order },
        )
    ).forEach { candidate ->
        val duplicateIndex = uniqueChunks.indexOfFirst { existing ->
            isDuplicate(existing, candidate)
        }

        if (duplicateIndex < 0) {
            uniqueChunks += candidate
        } else if (quality(candidate) > quality(uniqueChunks[duplicateIndex])) {
            uniqueChunks[duplicateIndex] = candidate
        }
    }

    val ordered = uniqueChunks.sortedWith(
        compareBy<RecognizedChunk>(
            { it.bounds?.top ?: Int.MAX_VALUE },
            { it.bounds?.left ?: Int.MAX_VALUE },
            { it.order },
        )
    )

    return buildString {
        var previous: RecognizedChunk? = null
        ordered.forEach { chunk ->
            val last = previous
            if (last != null) {
                val previousBounds = last.bounds
                val currentBounds = chunk.bounds
                if (previousBounds != null && currentBounds != null) {
                    val verticalGap = currentBounds.top - previousBounds.bottom
                    val blockHeight = max(previousBounds.height(), currentBounds.height())
                    append(if (verticalGap > blockHeight * 0.75f) "\n\n" else "\n")
                } else {
                    append("\n\n")
                }
            }
            append(chunk.text)
            previous = chunk
        }
    }
}
