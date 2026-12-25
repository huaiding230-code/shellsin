/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.geometry.Offset
import dev.shell.photoeditor.R
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntRect
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.OCRResult
import com.paddle.ocr.util.OpenCVUtils
import dev.shell.photoeditor.models.EditMode
import dev.shell.photoeditor.models.Action
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ui.composables.CanvasTopAppBar
import dev.shell.photoeditor.ui.composables.OcrResultDialog
import dev.shell.photoeditor.ui.composables.HistorySheet
import dev.shell.photoeditor.ui.navigation.CanvasNavDisplay
import dev.shell.photoeditor.ui.navigation.Screen
import dev.shell.photoeditor.viewmodels.EditViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


internal data class OcrCharacterRegion(
    val id: Int,
    val text: String,
    val quadrilateral: List<Offset>,
    val confidence: Float,
    val isVertical: Boolean,
    val regionId: Int,
) {
    val bounds: IntRect
        get() = IntRect(
            kotlin.math.floor(quadrilateral.minOf { it.x }).toInt(),
            kotlin.math.floor(quadrilateral.minOf { it.y }).toInt(),
            kotlin.math.ceil(quadrilateral.maxOf { it.x }).toInt(),
            kotlin.math.ceil(quadrilateral.maxOf { it.y }).toInt(),
        )
}

internal data class OcrTextRegion(
    val id: Int,
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val characters: List<OcrCharacterRegion> = emptyList(),
) {
    val centerY: Float get() = (top + bottom) / 2f
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

internal data class OcrTextLine(
    val id: Int,
    val regions: List<OcrTextRegion>,
) {
    val centerY: Float
        get() = median(regions.map { it.centerY })

    val medianHeight: Float
        get() = median(regions.map { it.height })

    val left: Float
        get() = regions.minOf { it.left }

    val top: Float
        get() = regions.minOf { it.top }

    val right: Float
        get() = regions.maxOf { it.right }

    val bottom: Float
        get() = regions.maxOf { it.bottom }
}

private data class OcrLineCluster(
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

internal fun buildOcrTextRegions(results: List<OCRResult>): List<OcrTextRegion> {
    var nextCharacterId = 0
    return results.mapIndexedNotNull { index, result ->
        val text = result.text.trim()
        if (text.isEmpty()) return@mapIndexedNotNull null
        val points = result.box.points
        val characters = result.characterResults.mapNotNull { character ->
            if (character.text.isEmpty() || character.box.points.size != 4) {
                null
            } else {
                OcrCharacterRegion(
                    id = nextCharacterId++,
                    text = character.text,
                    quadrilateral = character.box.points.map { Offset(it.x, it.y) },
                    confidence = character.confidence,
                    isVertical = character.isVertical,
                    regionId = index,
                )
            }
        }
        OcrTextRegion(
            id = index,
            text = text,
            left = points.minOf { it.x },
            top = points.minOf { it.y },
            right = points.maxOf { it.x },
            bottom = points.maxOf { it.y },
            characters = characters,
        )
    }
}

internal fun groupOcrTextRegions(input: List<OcrTextRegion>): List<OcrTextLine> {
    if (input.isEmpty()) return emptyList()
    val regions = input.sortedWith(
        compareBy<OcrTextRegion> { it.centerY }.thenBy { it.left }
    )
    val clusters = mutableListOf<OcrLineCluster>()
    for (region in regions) {
        val match = clusters.mapNotNull { line ->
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
            clusters += OcrLineCluster(mutableListOf(region))
        }
    }

    return clusters
        .sortedBy { it.centerY }
        .mapIndexed { index, cluster ->
            OcrTextLine(
                id = index,
                regions = cluster.regions.sortedBy { it.left },
            )
        }
}

internal fun formatOcrTextLine(line: OcrTextLine): String = buildString {
    var previous: OcrTextRegion? = null
    for (region in line.regions.sortedBy { it.left }) {
        val prior = previous
        if (prior != null) append(separatorBetweenRegions(prior, region))
        append(region.text)
        previous = region
    }
}.trim()

internal fun formatOcrRegions(input: List<OcrTextRegion>): String =
    groupOcrTextRegions(input)
        .joinToString("\n") { line -> formatOcrTextLine(line) }
        .trim()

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
    var ocrResultImage by remember { mutableStateOf<ImageBitmap?>(null) }
    var ocrRegions by remember { mutableStateOf<List<OcrTextRegion>>(emptyList()) }
    var ocrLoading by remember { mutableStateOf(false) }
    var ocrError by remember { mutableStateOf(false) }
    var ocrErrorMessage by remember { mutableStateOf("") }
    var textReplacementLoading by remember { mutableStateOf(false) }
    var textReplacementError by remember { mutableStateOf(false) }
    var textReplacementErrorMessage by remember { mutableStateOf("") }
    var textReplacementReport by remember { mutableStateOf("") }
    var textReplacementReportVisible by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current

    fun extractText() {
        val sourceImage = finalResultBitmap ?: return
        val bitmap = sourceImage.asAndroidBitmap()
        if (ocrLoading) return
        ocrLoading = true
        ocrError = false
        ocrErrorMessage = ""
        ocrResultImage = null

        ocrScope.launch {
            var recognizer: PaddleOCR? = null
            try {
                val externalFilesDir = context.getExternalFilesDir(null)
                    ?: error("无法访问应用外部文件目录")
                val modelDirectory = java.io.File(externalFilesDir, "models")
                if (!modelDirectory.isDirectory) {
                    check(modelDirectory.mkdirs()) {
                        "无法创建 OCR 模型目录：${modelDirectory.absolutePath}"
                    }
                }
                val requiredModels = listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml")
                fun locateModelFile(name: String): java.io.File? {
                    val expected = java.io.File(modelDirectory, name)
                    if (expected.isFile && expected.length() > 0L) return expected

                    // Some Android archive managers extract each archive entry into a
                    // same-named folder. Search that folder for the real model file.
                    val searchRoot = if (expected.isDirectory) expected else modelDirectory
                    val extension = name.substringAfterLast('.', "")
                    val candidates = runCatching {
                        searchRoot.walkTopDown()
                            .maxDepth(5)
                            .filter { it.isFile && it.length() > 0L && !it.name.startsWith("._") }
                            .toList()
                    }.getOrDefault(emptyList())
                    return candidates.firstOrNull { it.name.equals(name, ignoreCase = true) }
                        ?: candidates.filter {
                            it.extension.equals(extension, ignoreCase = true)
                        }.singleOrNull()
                }
                val modelFiles = requiredModels.associateWith(::locateModelFile)
                val missingModels = requiredModels.filter { modelFiles[it] == null }
                if (missingModels.isNotEmpty()) {
                    val visibleFiles = runCatching {
                        modelDirectory.walkTopDown()
                            .maxDepth(5)
                            .drop(1)
                            .take(80)
                            .joinToString { entry ->
                                val relative = entry.relativeTo(modelDirectory).path
                                "$relative(${if (entry.isDirectory) "dir" else "${entry.length()}B"})"
                            }.ifBlank { "<empty>" }
                    }.getOrElse { "<list error: ${it.javaClass.simpleName}: ${it.message}>" }
                    val storageState = runCatching {
                        android.os.Environment.getExternalStorageState(externalFilesDir)
                    }.getOrDefault("<unknown>")
                    error(
                        "OCR 模型缺失：${missingModels.joinToString("、")}；" +
                            "目录=${runCatching { modelDirectory.canonicalPath }.getOrDefault(modelDirectory.absolutePath)}；" +
                            "存储状态=$storageState；目录内容=[$visibleFiles]"
                    )
                }
                val detModelFile = checkNotNull(modelFiles["ocr_det.onnx"])
                val recModelFile = checkNotNull(modelFiles["ocr_rec.onnx"])
                val recConfigFile = checkNotNull(modelFiles["ocr_rec.yml"])
                check(OpenCVUtils.init(context)) { "OpenCV 初始化失败，无法加载 opencv_java4" }
                recognizer = PaddleOCR.create(
                    context,
                    PaddleOCRConfig(
                        detLimitSideLen = 64,
                        detLimitType = "min",
                        detMaxSideLimit = 4000,
                        recBatchSize = 1,
                    ),
                    EngineConfig(numThreads = 2),
                    detModelFile.absolutePath,
                    recModelFile.absolutePath,
                    recConfigFile.absolutePath,
                )
                val result = recognizer.recognize(bitmap)
                ocrRegions = buildOcrTextRegions(result.results)
                ocrResultImage = sourceImage
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val causes = generateSequence(failure as Throwable?) { it.cause }
                    .mapNotNull { it.message?.takeIf(String::isNotBlank) }
                    .distinct()
                    .toList()
                ocrErrorMessage = buildString {
                    append(failure.javaClass.simpleName)
                    if (causes.isNotEmpty()) {
                        append(": ")
                        append(causes.joinToString(" → "))
                    }
                }.take(1400)
                ocrError = true
            } finally {
                runCatching { recognizer?.release() }
                ocrLoading = false
            }
        }
    }

    fun replaceOcrCharacters(
        sourceImage: ImageBitmap,
        selectedCharacters: List<OcrCharacterRegion>,
        referenceCharacters: List<OcrCharacterRegion>,
        replacements: List<String>,
    ) {
        if (textReplacementLoading || selectedCharacters.isEmpty() ||
            selectedCharacters.size != replacements.size
        ) return

        textReplacementLoading = true
        textReplacementError = false
        textReplacementErrorMessage = ""
        textReplacementReport = ""
        textReplacementReportVisible = false
        ocrScope.launch {
            var engine: GaRNetInpaintingEngine? = null
            var replacementStage = "读取字符信息"
            try {
                // 在清理背景之前，先采集原字符的像素、位置、颜色、字形和重绘参数。
                val replacementPlan = withContext(Dispatchers.Default) {
                    captureTextCharacterSnapshots(
                        image = sourceImage,
                        characters = selectedCharacters,
                        referenceCharacters = referenceCharacters,
                        replacements = replacements,
                    )
                }

                replacementStage = "加载 GaRNet 模型"
                engine = withContext(Dispatchers.IO) {
                    GaRNetInpaintingEngine.create(context)
                }

                replacementStage = "GaRNet 文字清理"
                // 第一步：使用专门的 GaRNet 场景文字模型修复选中字符背后的背景。
                // 手动擦除仍由独立的 LaMa 引擎负责，两套功能不混用。
                val cleanBackground = withContext(Dispatchers.Default) {
                    engine!!.eraseRectangles(
                        image = sourceImage,
                        rectangles = replacementPlan.map { it.bounds },
                    )
                }

                replacementStage = "绘制替换数字"
                // 第二步：根据清理前保存的字符档案，绘制替换文字并记录最终实际使用的参数。
                val renderedReplacement = withContext(Dispatchers.Default) {
                    renderTextReplacementPatch(
                        repaired = cleanBackground,
                        snapshots = replacementPlan,
                        replacements = replacements,
                    )
                }

                textReplacementReport = renderedReplacement.report.toDisplayText()
                textReplacementReportVisible = true
                editViewModel.addAction(
                    Action.Drawing.TextReplacement(
                        text = replacements.joinToString(separator = ""),
                        patchBitmap = renderedReplacement.bitmap,
                        patchOffset = cleanBackground.offset,
                        originalCharacters = renderedReplacement.snapshots,
                    )
                )
                ocrResultImage = null
                ocrRegions = emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                textReplacementErrorMessage = "$replacementStage：${failure.message ?: failure.javaClass.simpleName}"
                textReplacementError = true
            } finally {
                runCatching { engine?.close() }
                textReplacementLoading = false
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

            ocrResultImage?.let { image ->
                OcrResultDialog(
                    bitmap = image,
                    regions = ocrRegions,
                    onDismiss = {
                        ocrResultImage = null
                        ocrRegions = emptyList()
                    },
                    onCopyText = { text ->
                        clipboardManager.setText(AnnotatedString(text))
                    },
                    onReplaceCharacters = { selected, references, replacements ->
                        replaceOcrCharacters(image, selected, references, replacements)
                    },
                    isReplacementProcessing = textReplacementLoading,
                )
            }

            if (textReplacementLoading) {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("文字替换") },
                    text = { CircularProgressIndicator() },
                    confirmButton = {},
                )
            }

            if (textReplacementReportVisible) {
                AlertDialog(
                    onDismissRequest = { textReplacementReportVisible = false },
                    title = { Text("文字重绘核验报告") },
                    text = {
                        Text(
                            text = textReplacementReport,
                            modifier = Modifier
                                .heightIn(max = 480.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(textReplacementReport))
                            },
                        ) {
                            Text("复制全部报告")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { textReplacementReportVisible = false }) {
                            Text(stringResource(R.string.close))
                        }
                    },
                )
            }

            if (textReplacementError) {
                AlertDialog(
                    onDismissRequest = { textReplacementError = false },
                    title = { Text("文字替换失败") },
                    text = {
                        Text(
                            text = textReplacementErrorMessage.ifBlank { "无法完成文字替换。" },
                            modifier = Modifier
                                .heightIn(max = 480.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { textReplacementError = false }) {
                            Text(stringResource(R.string.close))
                        }
                    },
                )
            }

            if (ocrError) {
                AlertDialog(
                    onDismissRequest = { ocrError = false },
                    title = { Text(stringResource(R.string.ocr_result)) },
                    text = {
                        Text(
                            text = buildString {
                                append(stringResource(R.string.ocr_failed))
                                if (ocrErrorMessage.isNotBlank()) {
                                    append("\n\n")
                                    append(ocrErrorMessage)
                                }
                            },
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { ocrError = false }) {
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
