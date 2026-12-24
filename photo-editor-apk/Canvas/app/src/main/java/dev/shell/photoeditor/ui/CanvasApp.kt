/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.Text as VisionText
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.shell.photoeditor.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import dev.shell.photoeditor.models.EditMode
import dev.shell.photoeditor.ui.composables.CanvasTopAppBar
import dev.shell.photoeditor.ui.composables.HistorySheet
import dev.shell.photoeditor.ui.navigation.CanvasNavDisplay
import dev.shell.photoeditor.ui.navigation.Screen
import dev.shell.photoeditor.viewmodels.EditViewModel

private const val OCR_LOG_TAG = "PhotoEditorOCR"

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
    val clipboardManager = LocalClipboardManager.current

    fun extractText() {
        if (ocrLoading) return

        val sourceBitmap = finalResultBitmap?.asAndroidBitmap()
        if (sourceBitmap == null || sourceBitmap.isRecycled) {
            ocrText = null
            ocrError = true
            return
        }

        ocrLoading = true
        ocrError = false
        ocrText = null

        ocrScope.launch {
            val inputBitmap = try {
                withContext(Dispatchers.Default) {
                    val maxDimension = max(sourceBitmap.width, sourceBitmap.height)
                    val resizedBitmap = if (maxDimension > 3072) {
                        val scale = 3072f / maxDimension
                        Bitmap.createScaledBitmap(
                            sourceBitmap,
                            (sourceBitmap.width * scale).roundToInt().coerceAtLeast(1),
                            (sourceBitmap.height * scale).roundToInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        sourceBitmap
                    }

                    try {
                        // ML Kit's Bitmap backend requires ARGB_8888. Always create a
                        // dedicated copy so wide-gamut / hardware-backed source images
                        // are never passed straight into InputImage.fromBitmap().
                        val normalized = resizedBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            ?: throw IllegalStateException("Unable to convert OCR bitmap to ARGB_8888")
                        if (normalized.config != Bitmap.Config.ARGB_8888) {
                            normalized.recycle()
                            throw IllegalStateException("OCR bitmap is not ARGB_8888")
                        }
                        normalized
                    } finally {
                        if (resizedBitmap !== sourceBitmap && !resizedBitmap.isRecycled) {
                            resizedBitmap.recycle()
                        }
                    }
                }
            } catch (exception: Exception) {
                Log.e(OCR_LOG_TAG, "Unable to prepare OCR bitmap", exception)
                ocrLoading = false
                ocrError = true
                return@launch
            }

            val inputImage = try {
                InputImage.fromBitmap(inputBitmap, 0)
            } catch (exception: Exception) {
                Log.e(OCR_LOG_TAG, "Unable to create OCR input image", exception)
                if (!inputBitmap.isRecycled) inputBitmap.recycle()
                ocrLoading = false
                ocrError = true
                return@launch
            }

            var chineseResult: VisionText? = null
            var latinResult: VisionText? = null

            val chineseRecognizer = try {
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            } catch (exception: Exception) {
                Log.e(OCR_LOG_TAG, "Unable to create Chinese recognizer", exception)
                null
            }
            val latinRecognizer = try {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (exception: Exception) {
                Log.e(OCR_LOG_TAG, "Unable to create Latin recognizer", exception)
                null
            }

            val expectedCompletions =
                (if (chineseRecognizer != null) 1 else 0) +
                (if (latinRecognizer != null) 1 else 0)

            if (expectedCompletions == 0) {
                if (!inputBitmap.isRecycled) inputBitmap.recycle()
                ocrLoading = false
                ocrError = true
                return@launch
            }

            var completedCount = 0
            var finished = false

            fun finishOneRecognizer() {
                completedCount++
                if (finished || completedCount < expectedCompletions) return
                finished = true

                try {
                    ocrText = formatOcrLines(chineseResult, latinResult)
                    ocrError = chineseResult == null && latinResult == null
                } catch (exception: Exception) {
                    Log.e(OCR_LOG_TAG, "Unable to format OCR result", exception)
                    ocrText = null
                    ocrError = true
                } finally {
                    if (!inputBitmap.isRecycled) inputBitmap.recycle()
                    ocrLoading = false
                }
            }

            chineseRecognizer?.let { recognizer ->
                try {
                    recognizer.process(inputImage)
                        .addOnSuccessListener { chineseResult = it }
                        .addOnFailureListener {
                            Log.e(OCR_LOG_TAG, "Chinese OCR failed", it)
                        }
                        .addOnCompleteListener {
                            runCatching { recognizer.close() }
                            finishOneRecognizer()
                        }
                } catch (exception: Exception) {
                    Log.e(OCR_LOG_TAG, "Chinese OCR threw an exception", exception)
                    runCatching { recognizer.close() }
                    finishOneRecognizer()
                }
            }

            latinRecognizer?.let { recognizer ->
                try {
                    recognizer.process(inputImage)
                        .addOnSuccessListener { latinResult = it }
                        .addOnFailureListener {
                            Log.e(OCR_LOG_TAG, "Latin OCR failed", it)
                        }
                        .addOnCompleteListener {
                            runCatching { recognizer.close() }
                            finishOneRecognizer()
                        }
                } catch (exception: Exception) {
                    Log.e(OCR_LOG_TAG, "Latin OCR threw an exception", exception)
                    runCatching { recognizer.close() }
                    finishOneRecognizer()
                }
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
                                .heightIn(max = 420.dp)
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


private data class RecognizedLine(
    val text: String,
    val bounds: Rect,
    val cjkCharacters: Int,
)

private fun formatOcrLines(chinese: VisionText?, latin: VisionText?): String {
    val candidates = mutableListOf<RecognizedLine>()

    fun collect(result: VisionText?) {
        result?.textBlocks?.forEach { block ->
            block.lines.forEach { line ->
                val text = line.text.replace(Regex("[\\t ]+"), " ").trim()
                val bounds = line.boundingBox
                if (text.isNotEmpty() && bounds != null) {
                    val cjkCount = text.count {
                        it.code in 0x3400..0x4DBF ||
                            it.code in 0x4E00..0x9FFF ||
                            it.code in 0xF900..0xFAFF
                    }
                    candidates += RecognizedLine(text, Rect(bounds), cjkCount)
                }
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

        val intersection = (right - left).toFloat() * (bottom - top)
        val firstArea = max(1, first.width()) * max(1, first.height())
        val secondArea = max(1, second.width()) * max(1, second.height())
        return intersection / min(firstArea, secondArea).toFloat()
    }

    fun quality(line: RecognizedLine): Int {
        val usefulCharacters = line.text.count { it.isLetterOrDigit() }
        return line.cjkCharacters * 100 + usefulCharacters * 2 + line.text.length
    }

    // Both script models often find the same line. Keep the Chinese model's CJK output,
    // otherwise prefer the Latin model's spelling and digit recognition.
    val uniqueLines = mutableListOf<RecognizedLine>()
    candidates.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })).forEach { candidate ->
        val duplicateIndex = uniqueLines.indexOfFirst {
            overlapRatio(it.bounds, candidate.bounds) >= 0.62f
        }
        if (duplicateIndex < 0) {
            uniqueLines += candidate
        } else if (quality(candidate) > quality(uniqueLines[duplicateIndex])) {
            uniqueLines[duplicateIndex] = candidate
        }
    }

    val ordered = uniqueLines.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    return buildString {
        var previous: RecognizedLine? = null
        ordered.forEach { line ->
            val last = previous
            if (last != null) {
                val verticalGap = line.bounds.top - last.bounds.bottom
                val lineHeight = max(last.bounds.height(), line.bounds.height())
                append(if (verticalGap > lineHeight * 0.75f) "\n\n" else "\n")
            }
            append(line.text)
            previous = line
        }
    }
}
