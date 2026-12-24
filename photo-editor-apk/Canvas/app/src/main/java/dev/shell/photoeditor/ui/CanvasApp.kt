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
import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.ceil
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
        if (ocrLoading) return

        val bitmap = try {
            finalResultBitmap?.asAndroidBitmap()
        } catch (_: Exception) {
            null
        }

        if (bitmap == null || bitmap.isRecycled) {
            ocrText = null
            ocrError = true
            return
        }

        ocrLoading = true
        ocrError = false

        val supplementalTiles = createOcrTiles(bitmap)
        val chineseResults = mutableListOf<OcrTileResult>()
        val latinResults = mutableListOf<OcrTileResult>()

        fun finishRecognition() {
            try {
                ocrText = formatOcrLines(chineseResults, latinResults)
                ocrError = chineseResults.isEmpty() && latinResults.isEmpty()
            } catch (_: Exception) {
                ocrText = null
                ocrError = true
            } finally {
                ocrLoading = false
            }
        }

        // Process one image region at a time. Temporary crop bitmaps are released
        // after ML Kit finishes with them, avoiding a queue of full-resolution copies.
        fun runRecognizer(
            recognizer: TextRecognizer,
            destination: MutableList<OcrTileResult>,
            onComplete: () -> Unit,
        ) {
            val regions = buildList {
                add(OcrTile(0, 0, bitmap.width, bitmap.height))
                addAll(supplementalTiles)
            }
            var regionIndex = 0

            fun processNextRegion() {
                if (regionIndex >= regions.size) {
                    try {
                        recognizer.close()
                    } catch (_: Exception) {
                    }
                    onComplete()
                    return
                }

                val region = regions[regionIndex++]
                val regionBitmap = try {
                    if (region.left == 0 &&
                        region.top == 0 &&
                        region.width == bitmap.width &&
                        region.height == bitmap.height
                    ) {
                        bitmap
                    } else {
                        Bitmap.createBitmap(
                            bitmap,
                            region.left,
                            region.top,
                            region.width,
                            region.height,
                        )
                    }
                } catch (_: Exception) {
                    processNextRegion()
                    return
                }
                val isTemporary = regionBitmap !== bitmap

                val inputImage = try {
                    InputImage.fromBitmap(regionBitmap, 0)
                } catch (_: Exception) {
                    if (isTemporary && !regionBitmap.isRecycled) {
                        regionBitmap.recycle()
                    }
                    processNextRegion()
                    return
                }

                try {
                    recognizer.process(inputImage).addOnCompleteListener { task ->
                        try {
                            if (task.isSuccessful) {
                                task.result?.let { result ->
                                    destination += OcrTileResult(
                                        result = result,
                                        offsetX = region.left,
                                        offsetY = region.top,
                                    )
                                }
                            }
                        } catch (_: Exception) {
                            // Keep successful results from the other regions.
                        } finally {
                            if (isTemporary && !regionBitmap.isRecycled) {
                                regionBitmap.recycle()
                            }
                            processNextRegion()
                        }
                    }
                } catch (_: Exception) {
                    if (isTemporary && !regionBitmap.isRecycled) {
                        regionBitmap.recycle()
                    }
                    processNextRegion()
                }
            }

            processNextRegion()
        }

        fun runLatinRecognition() {
            val recognizer = try {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (_: Exception) {
                finishRecognition()
                return
            }

            runRecognizer(recognizer, latinResults, ::finishRecognition)
        }

        val chineseRecognizer = try {
            TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
        } catch (_: Exception) {
            runLatinRecognition()
            return
        }

        runRecognizer(chineseRecognizer, chineseResults, ::runLatinRecognition)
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



private const val OCR_TILE_SIZE = 1600
private const val OCR_TILE_OVERLAP = 320

private data class OcrTile(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

private data class OcrTileResult(
    val result: VisionText,
    val offsetX: Int,
    val offsetY: Int,
)

private data class RecognizedLine(
    val text: String,
    val bounds: Rect?,
    val hasLineBounds: Boolean,
    val order: Int,
)

/**
 * Adds overlapping image regions as a second OCR pass.
 * The original full image is always processed first to preserve long lines and layout.
 */
private fun createOcrTiles(bitmap: Bitmap): List<OcrTile> {
    fun splitAxis(length: Int): List<Pair<Int, Int>> {
        if (length <= OCR_TILE_SIZE) return listOf(0 to length)

        val tileCount = ceil(
            (length - OCR_TILE_OVERLAP).toDouble() /
                (OCR_TILE_SIZE - OCR_TILE_OVERLAP)
        ).toInt().coerceAtLeast(2)
        val lastStart = length - OCR_TILE_SIZE

        return (0 until tileCount).map { index ->
            val start = (
                lastStart.toDouble() * index / (tileCount - 1)
            ).roundToInt()
            start to OCR_TILE_SIZE
        }.distinctBy { it.first }
    }

    val horizontalTiles = splitAxis(bitmap.width)
    val verticalTiles = splitAxis(bitmap.height)

    if (horizontalTiles.size == 1 && verticalTiles.size == 1) {
        return emptyList()
    }

    return buildList {
        verticalTiles.forEach { (top, height) ->
            horizontalTiles.forEach { (left, width) ->
                add(OcrTile(left, top, width, height))
            }
        }
    }
}

private fun formatOcrLines(
    chinese: List<OcrTileResult>,
    latin: List<OcrTileResult>,
): String {
    val candidates = mutableListOf<RecognizedLine>()
    var nextOrder = 0

    fun collect(results: List<OcrTileResult>) {
        results.forEach { tileResult ->
            val result = tileResult.result
            var collectedLines = 0
            var collectedBlockFallbacks = 0

            result.textBlocks.forEach { block ->
                val linesInBlock = block.lines
                if (linesInBlock.isNotEmpty()) {
                    linesInBlock.forEach { line ->
                        val text = line.text.replace(Regex("[\\t ]+"), " ").trim()
                        if (text.isNotEmpty()) {
                            val bounds = line.boundingBox?.let {
                                Rect(it).apply {
                                    offset(tileResult.offsetX, tileResult.offsetY)
                                }
                            } ?: block.boundingBox?.let {
                                Rect(it).apply {
                                    offset(tileResult.offsetX, tileResult.offsetY)
                                }
                            }
                            candidates += RecognizedLine(
                                text = text,
                                bounds = bounds,
                                hasLineBounds = line.boundingBox != null,
                                order = nextOrder++,
                            )
                            collectedLines++
                        }
                    }
                } else {
                    // Some OCR results expose a block text without child lines.
                    val blockText = block.text.replace(Regex("[\\t ]+"), " ").trim()
                    if (blockText.isNotEmpty()) {
                        val bounds = block.boundingBox?.let {
                            Rect(it).apply {
                                offset(tileResult.offsetX, tileResult.offsetY)
                            }
                        }
                        candidates += RecognizedLine(
                            text = blockText,
                            bounds = bounds,
                            hasLineBounds = false,
                            order = nextOrder++,
                        )
                        collectedBlockFallbacks++
                    }
                }
            }

            // Preserve the API's complete text if it returned no usable block/line tree.
            if (collectedLines == 0 &&
                collectedBlockFallbacks == 0 &&
                result.text.isNotBlank()
            ) {
                candidates += RecognizedLine(
                    text = result.text.replace(Regex("[\\t ]+"), " ").trim(),
                    bounds = null,
                    hasLineBounds = false,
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
        text.lowercase().filter { it.isLetterOrDigit() }

    fun isSameText(first: String, second: String): Boolean {
        val a = normalized(first)
        val b = normalized(second)
        return a.isNotEmpty() && a == b
    }

    fun quality(line: RecognizedLine): Int =
        line.text.count { it.isLetterOrDigit() } * 10 +
            line.text.length +
            if (line.hasLineBounds) 100_000 else 0

    // Only remove identical text occupying the same image area.
    // Partial or differently recognized text is retained rather than discarded.
    val uniqueLines = mutableListOf<RecognizedLine>()
    candidates.sortedWith(
        compareBy<RecognizedLine>(
            { it.bounds?.top ?: Int.MAX_VALUE },
            { it.bounds?.left ?: Int.MAX_VALUE },
            { it.order },
        )
    ).forEach { candidate ->
        val duplicateIndex = uniqueLines.indexOfFirst { existing ->
            val first = existing.bounds
            val second = candidate.bounds
            first != null &&
                second != null &&
                overlapRatio(first, second) >= 0.35f &&
                isSameText(existing.text, candidate.text)
        }

        if (duplicateIndex < 0) {
            uniqueLines += candidate
        } else if (quality(candidate) > quality(uniqueLines[duplicateIndex])) {
            uniqueLines[duplicateIndex] = candidate
        }
    }

    val ordered = uniqueLines.sortedWith(
        compareBy<RecognizedLine>(
            { it.bounds?.top ?: Int.MAX_VALUE },
            { it.bounds?.left ?: Int.MAX_VALUE },
            { it.order },
        )
    )

    return buildString {
        var previous: RecognizedLine? = null
        ordered.forEach { line ->
            val last = previous
            if (last != null) {
                val previousBounds = last.bounds
                val currentBounds = line.bounds
                if (previousBounds != null && currentBounds != null) {
                    val verticalGap = currentBounds.top - previousBounds.bottom
                    val lineHeight = max(previousBounds.height(), currentBounds.height())
                    append(if (verticalGap > lineHeight * 0.75f) "\n\n" else "\n")
                } else {
                    append("\n")
                }
            }
            append(line.text)
            previous = line
        }
    }
}
