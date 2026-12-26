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
import dev.shell.photoeditor.models.ModelStorage
import dev.shell.photoeditor.ext.EraserPatch
import dev.shell.photoeditor.ext.GaRNetInpaintingEngine
import dev.shell.photoeditor.ext.LocalMaskedTeleaInpainting
import dev.shell.photoeditor.ext.TeleaBackgroundAssessment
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
import java.io.File


private fun saveTextReplacementDebugLog(context: android.content.Context, contents: String): File? {
    return runCatching {
        val directory = File(context.filesDir, "text-replacement-logs")
        check(directory.isDirectory || directory.mkdirs()) {
            "无法创建文字替换诊断日志目录"
        }
        val logFile = File(
            directory,
            "text_replacement_${System.currentTimeMillis()}.txt",
        )
        logFile.writeText(contents, Charsets.UTF_8)
        check(logFile.isFile && logFile.length() > 0L) {
            "文字替换诊断日志写入后为空"
        }
        logFile
    }.getOrNull()
}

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
    onOpenModelManager: () -> Unit,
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
    var textReplacementDebugLog by remember { mutableStateOf("") }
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
                val modelDirectory = ModelStorage.directory(context)
                val requiredModels = listOf("ocr_det.onnx", "ocr_rec.onnx", "ocr_rec.yml")
                val modelFiles = requiredModels.associateWith { name ->
                    java.io.File(modelDirectory, name)
                }
                val invalidModels = requiredModels.filter { name ->
                    val file = checkNotNull(modelFiles[name])
                    !file.isFile || file.length() <= 0L
                }
                if (invalidModels.isNotEmpty()) {
                    val fileStates = requiredModels.joinToString("；") { name ->
                        val file = checkNotNull(modelFiles[name])
                        "$name{path=${file.absolutePath},exists=${file.exists()},file=${file.isFile},directory=${file.isDirectory},bytes=${file.length()},readable=${file.canRead()}}"
                    }
                    error(
                        "OCR 模型文件无效：${invalidModels.joinToString("、")}；" +
                            "必须将模型文件直接放在：${modelDirectory.absolutePath}；" +
                            "检查结果：$fileStates"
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
        textReplacementDebugLog = ""
        textReplacementReportVisible = false
        ocrScope.launch {
            var engine: GaRNetInpaintingEngine? = null
            var replacementStage = "读取字符信息"
            var captureDiagnosticsForLog = ""
            try {
                // 在清理背景之前，先采集原字符的像素、位置、颜色、字形和重绘参数。
                val captureResult = withContext(Dispatchers.Default) {
                    captureTextCharacterSnapshots(
                        image = sourceImage,
                        characters = selectedCharacters,
                        referenceCharacters = referenceCharacters,
                        replacements = replacements,
                    )
                }
                val replacementPlan = captureResult.snapshots
                captureDiagnosticsForLog = captureResult.diagnostics.joinToString("\n")

                replacementStage = "局部背景复杂度分析"
                val teleaAssessment = try {
                    withContext(Dispatchers.Default) {
                        LocalMaskedTeleaInpainting.assess(sourceImage, replacementPlan)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    TeleaBackgroundAssessment(
                        useTelea = false,
                        diagnostics = listOf(
                            "Telea 背景判断异常，改走 GaRNet：" +
                                failure.javaClass.name + ": " +
                                (failure.message ?: "无异常详情") +
                                "\\n" + failure.stackTraceToString(),
                        ),
                    )
                }
                val completeCaptureDiagnostics = (captureResult.diagnostics +
                    teleaAssessment.diagnostics).toMutableList()
                captureDiagnosticsForLog = completeCaptureDiagnostics.joinToString("\n")

                suspend fun repairWithGaRNet(): EraserPatch {
                    replacementStage = "加载 GaRNet 模型"
                    engine = withContext(Dispatchers.IO) {
                        GaRNetInpaintingEngine.create(context)
                    }
                    replacementStage = "GaRNet 文字清理"
                    return withContext(Dispatchers.Default) {
                        engine!!.eraseRectangles(
                            image = sourceImage,
                            rectangles = replacementPlan.map { it.bounds },
                        )
                    }
                }

                var backgroundRepairMethod = "未执行"
                val cleanBackground = if (teleaAssessment.useTelea) {
                    replacementStage = "像素掩码 Telea 局部背景修复"
                    try {
                        withContext(Dispatchers.Default) {
                            LocalMaskedTeleaInpainting.erase(sourceImage, replacementPlan)
                        }.also {
                            backgroundRepairMethod = "局部掩码 Telea（半径 2px）"
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        backgroundRepairMethod = "GaRNet（Telea 局部修复失败后回退）"
                        completeCaptureDiagnostics +=
                            "Telea 局部修复异常，保留原始失败并回退 GaRNet：" +
                                failure.javaClass.name + ": " +
                                (failure.message ?: "无异常详情") +
                                "\\n" + failure.stackTraceToString()
                        captureDiagnosticsForLog = completeCaptureDiagnostics.joinToString("\n")
                        repairWithGaRNet()
                    }
                } else {
                    backgroundRepairMethod = "GaRNet（局部背景复杂或 Telea 不可用）"
                    repairWithGaRNet()
                }
                val repairedWidth = cleanBackground.bitmap.width
                val repairedHeight = cleanBackground.bitmap.height
                val backgroundRepairPassed = repairedWidth > 0 && repairedHeight > 0 &&
                    cleanBackground.offset.x >= 0 && cleanBackground.offset.y >= 0 &&
                    cleanBackground.offset.x + repairedWidth <= sourceImage.width &&
                    cleanBackground.offset.y + repairedHeight <= sourceImage.height
                TextReplacementStageTrace.record(
                    completeCaptureDiagnostics,
                    TextReplacementStage.BACKGROUND_REPAIR,
                    if (backgroundRepairPassed) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                    "原图 ${sourceImage.width}×${sourceImage.height}px；目标数=${replacementPlan.size}",
                    "${backgroundRepairMethod}；修复块=${repairedWidth}×${repairedHeight}px；偏移=${cleanBackground.offset}",
                )
                captureDiagnosticsForLog = completeCaptureDiagnostics.joinToString("\n")
                check(backgroundRepairPassed) {
                    "第8阶段局部背景修复未生成有效且位于原图范围内的修复块；停止绘制。"
                }

                replacementStage = "绘制替换数字"
                // 第二步：根据清理前保存的字符档案，绘制替换文字并记录最终实际使用的参数。
                val renderedReplacement = try {
                    withContext(Dispatchers.Default) {
                        renderTextReplacementPatch(
                            repaired = cleanBackground,
                            snapshots = replacementPlan,
                            replacements = replacements,
                            captureDiagnostics = completeCaptureDiagnostics,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    val renderFailureDiagnostics = (
                        completeCaptureDiagnostics +
                            (failure as? TextReplacementStageException)?.stageDiagnostics.orEmpty() +
                            listOf(
                                "第9阶段绘制入口：修复块尺寸=${cleanBackground.bitmap.width}×" +
                                    "${cleanBackground.bitmap.height}px；偏移=${cleanBackground.offset}；" +
                                    "目标数=${replacementPlan.size}；替换字符=${replacements.joinToString("")}。",
                                "第9阶段完整异常堆栈：\n" + failure.stackTraceToString(),
                            )
                        ).distinct()
                    throw TextReplacementStageException(
                        "第9阶段绘制替换数字失败：${failure.message ?: failure.javaClass.simpleName}",
                        renderFailureDiagnostics,
                        failure,
                    )
                }

                val reportText = renderedReplacement.report.toDisplayText()
                val debugLogText = buildString {
                    appendLine("Photo Editor 字符替换诊断日志")
                    appendLine("时间戳：${System.currentTimeMillis()}")
                    appendLine("源图尺寸：${sourceImage.width}×${sourceImage.height}")
                    appendLine("选中字符：${selectedCharacters.joinToString { it.text }}")
                    appendLine("替换字符：${replacements.joinToString(separator = "")}")
                    appendLine("阶段：全图/局部扫描、字素关联、自适应局部背景修复、像素重绘与审计")
                    appendLine()
                    appendLine("扫描与字素关联诊断：")
                    appendLine(captureDiagnosticsForLog)
                    appendLine()
                    appendLine(reportText)
                }
                val savedLog = withContext(Dispatchers.IO) {
                    saveTextReplacementDebugLog(context, debugLogText)
                }
                textReplacementDebugLog = buildString {
                    append(debugLogText)
                    appendLine()
                    appendLine(
                        savedLog?.let { "持久化日志：${it.absolutePath}" }
                            ?: "持久化日志写入失败；以上诊断仍可复制。",
                    )
                }
                textReplacementReport = buildString {
                    append(reportText)
                    appendLine()
                    append(
                        savedLog?.let { "诊断日志已保存：${it.absolutePath}" }
                            ?: "诊断日志文件未能保存；请复制本窗口的诊断日志。",
                    )
                }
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
                (failure as? TextReplacementCaptureException)?.let { captureFailure ->
                    captureDiagnosticsForLog = captureFailure.diagnostics.joinToString("\n")
                }
                (failure as? TextReplacementStageException)?.let { stageFailure ->
                    captureDiagnosticsForLog = (
                        captureDiagnosticsForLog.lineSequence().toList() +
                            stageFailure.stageDiagnostics
                    ).distinct().joinToString("\n")
                }
                val failureMessage =
                    "$replacementStage：${failure.message ?: failure.javaClass.simpleName}"
                val failureLogText = buildString {
                    appendLine("Photo Editor 字符替换失败诊断日志")
                    appendLine("时间戳：${System.currentTimeMillis()}")
                    appendLine("源图尺寸：${sourceImage.width}×${sourceImage.height}")
                    appendLine("选中字符：${selectedCharacters.joinToString { it.text }}")
                    appendLine("替换字符：${replacements.joinToString(separator = "")}")
                    appendLine("失败阶段：$replacementStage")
                    appendLine("异常类型：${failure.javaClass.name}")
                    appendLine("异常详情：$failureMessage")
                    appendLine()
                    appendLine("扫描与字素关联诊断：")
                    appendLine(captureDiagnosticsForLog.ifBlank { "扫描未完成或未产生诊断记录。" })
                    generateSequence(failure.cause) { it.cause }.forEachIndexed { index, cause ->
                        appendLine("Cause ${index + 1}：${cause.javaClass.name}: ${cause.message}")
                    }
                    appendLine()
                    append(textReplacementDebugLog)
                }
                val failureLogFile = withContext(Dispatchers.IO) {
                    saveTextReplacementDebugLog(context, failureLogText)
                }
                textReplacementDebugLog = buildString {
                    append(failureLogText)
                    appendLine()
                    append(
                        failureLogFile?.let { "持久化日志：${it.absolutePath}" }
                            ?: "持久化日志写入失败；以上错误详情仍可复制。",
                    )
                }
                textReplacementErrorMessage = buildString {
                    append(failureMessage)
                    appendLine()
                    append(
                        failureLogFile?.let { "诊断日志已保存：${it.absolutePath}" }
                            ?: "诊断日志未能保存；可复制错误详情。",
                    )
                }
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
                        onModelManager = onOpenModelManager,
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
                                clipboardManager.setText(
                                    AnnotatedString(
                                        textReplacementDebugLog.ifBlank { textReplacementReport }
                                    )
                                )
                            },
                        ) {
                            Text("复制诊断日志")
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
                    dismissButton = {
                        TextButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(textReplacementDebugLog))
                            },
                        ) {
                            Text("复制诊断日志")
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
