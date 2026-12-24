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
    val clipboardManager = LocalClipboardManager.current
    val ocrResultMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.72f

    fun extractText() {
        val bitmap = finalResultBitmap?.asAndroidBitmap() ?: return
        if (ocrLoading) return

        ocrLoading = true
        ocrError = false

        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val chineseRecognizer = TextRecognition.getClient(
            ChineseTextRecognizerOptions.Builder().build()
        )
        val latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        var chineseResult: VisionText? = null
        var latinResult: VisionText? = null
        var completedCount = 0

        fun finishOneRecognizer() {
            completedCount++
            if (completedCount != 2) return

            val chinese = chineseResult
            val latin = latinResult
            val merged = formatOcrLines(chinese, latin)

            ocrText = merged
            ocrError = chinese == null && latin == null
            chineseRecognizer.close()
            latinRecognizer.close()
            ocrLoading = false
        }

        chineseRecognizer.process(inputImage)
            .addOnSuccessListener { chineseResult = it }
            .addOnFailureListener { }
            .addOnCompleteListener { finishOneRecognizer() }

        latinRecognizer.process(inputImage)
            .addOnSuccessListener { latinResult = it }
            .addOnFailureListener { }
            .addOnCompleteListener { finishOneRecognizer() }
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


private data class RecognizedLine(
    val text: String,
    val bounds: Rect,
)

private fun formatOcrLines(chinese: VisionText?, latin: VisionText?): String {
    val candidates = mutableListOf<RecognizedLine>()

    fun collect(result: VisionText?) {
        result?.textBlocks?.forEach { block ->
            block.lines.forEach { line ->
                val text = line.text.replace(Regex("[\\t ]+"), " ").trim()
                if (text.isNotEmpty()) {
                    // Preserve text even when ML Kit has no line bounding box.
                    val bounds = line.boundingBox?.let { Rect(it) } ?: Rect()
                    candidates += RecognizedLine(text, bounds)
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

    fun normalized(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    fun isSameText(first: String, second: String): Boolean {
        val a = normalized(first)
        val b = normalized(second)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true

        val shorter = minOf(a.length, b.length)
        val longer = maxOf(a.length, b.length)
        // Treat a contained phrase as a duplicate only when it represents most
        // of the longer result. This avoids deleting separate short text fragments.
        return shorter >= 3 &&
            shorter.toFloat() / longer >= 0.7f &&
            (a.contains(b) || b.contains(a))
    }

    fun quality(line: RecognizedLine): Int =
        line.text.count { it.isLetterOrDigit() } * 10 + line.text.length

    // Overlapping boxes can contain different text. Drop a result only when
    // both its position and its recognized content identify it as a duplicate.
    val uniqueLines = mutableListOf<RecognizedLine>()
    candidates.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })).forEach { candidate ->
        val duplicateIndex = uniqueLines.indexOfFirst { existing ->
            existing.bounds.width() > 0 &&
                existing.bounds.height() > 0 &&
                candidate.bounds.width() > 0 &&
                candidate.bounds.height() > 0 &&
                overlapRatio(existing.bounds, candidate.bounds) >= 0.35f &&
                isSameText(existing.text, candidate.text)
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
