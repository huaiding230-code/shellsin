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

private fun pointInsidePixelCell(point: Offset, quadrilateral: List<Offset>): Boolean {
    if (quadrilateral.size != 4) return false
    var inside = false
    var previous = quadrilateral.last()
    for (current in quadrilateral) {
        val crosses = (current.y > point.y) != (previous.y > point.y)
        if (crosses) {
            val intersectionX = (previous.x - current.x) *
                (point.y - current.y) / (previous.y - current.y) + current.x
            if (point.x < intersectionX) inside = !inside
        }
        previous = current
    }
    return inside
}

/**
 * Run a second, semantic OCR pass over the fully composited result. Pixel-mask
 * audits alone cannot prove that a requested character was actually rendered.
 * Every output OCR character must map uniquely inside its original pixel cell.
 */
internal suspend fun verifyRenderedReplacementCharacters(
    context: android.content.Context,
    source: android.graphics.Bitmap,
    patch: PythonReferencePatch,
    targets: List<ReplacementPixelCharacter>,
    replacements: List<String>,
): List<String> {
    require(!source.isRecycled) { "STRICT_CHARACTER_VERIFY_SOURCE_RECYCLED" }
    require(targets.isNotEmpty() && targets.size == replacements.size) {
        "STRICT_CHARACTER_VERIFY_TARGET_COUNT_MISMATCH"
    }

    val output = source.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        ?: error("STRICT_CHARACTER_VERIFY_OUTPUT_ALLOCATION_FAILED")
    try {
        val patchBitmap = patch.bitmap.asAndroidBitmap()
        check(!patchBitmap.isRecycled) { "STRICT_CHARACTER_VERIFY_PATCH_RECYCLED" }
        android.graphics.Canvas(output).drawBitmap(
            patchBitmap,
            patch.offset.x.toFloat(),
            patch.offset.y.toFloat(),
            android.graphics.Paint().apply {
                isFilterBitmap = false
                isAntiAlias = false
                isDither = false
            },
        )

        PythonReferenceReplacement.prepareRuntime(context)
        check(OpenCVUtils.init(context)) {
            "STRICT_CHARACTER_VERIFY_OPENCV_INITIALIZATION_FAILED"
        }
        val modelDirectory = ModelStorage.directory(context)
        val detector = java.io.File(modelDirectory, "ocr_det.onnx")
        val recognizerModel = java.io.File(modelDirectory, "ocr_rec.onnx")
        val recognizerConfig = java.io.File(modelDirectory, "ocr_rec.yml")
        val invalidModels = listOf(detector, recognizerModel, recognizerConfig)
            .filterNot { it.isFile && it.length() > 0L }
        check(invalidModels.isEmpty()) {
            "STRICT_CHARACTER_VERIFY_OCR_MODELS_MISSING: " +
                invalidModels.joinToString { "${it.name}(${it.length()} bytes)" }
        }

        var recognizer: PaddleOCR? = null
        val recognizedCharacters = try {
            recognizer = PaddleOCR.create(
                context,
                PaddleOCRConfig(
                    detLimitSideLen = 64,
                    detLimitType = "min",
                    detMaxSideLimit = 4000,
                    recBatchSize = 1,
                ),
                EngineConfig(numThreads = 2),
                detector.absolutePath,
                recognizerModel.absolutePath,
                recognizerConfig.absolutePath,
            )
            val result = recognizer.recognize(output)
            buildOcrTextRegions(result.results).flatMap { it.characters }
        } finally {
            runCatching { recognizer?.release() }
        }

        val usedOutputIds = mutableSetOf<Int>()
        val checks = targets.indices.map { index ->
            val target = targets[index]
            val expected = replacements[index]
            require(singleGrapheme(expected) == expected) {
                "STRICT_CHARACTER_VERIFY_EXPECTED_VALUE_NOT_SINGLE_GRAPHEME: " +
                    "target=${target.text}#${target.id}; expected=$expected"
            }
            require(target.quadrilateral.size == 4) {
                "STRICT_CHARACTER_VERIFY_TARGET_PIXEL_CELL_INVALID: " +
                    "${target.text}#${target.id}; corners=${target.quadrilateral.size}"
            }

            val center = Offset(
                target.quadrilateral.map { it.x }.average().toFloat(),
                target.quadrilateral.map { it.y }.average().toFloat(),
            )
            val cellCharacters = recognizedCharacters.filter { candidate ->
                candidate.isVertical == target.isVertical &&
                    pointInsidePixelCell(
                        Offset(
                            candidate.quadrilateral.map { it.x }.average().toFloat(),
                            candidate.quadrilateral.map { it.y }.average().toFloat(),
                        ),
                        target.quadrilateral,
                    )
            }
            if (cellCharacters.size != 1) {
                val nearby = recognizedCharacters
                    .sortedBy { candidate ->
                        val candidateCenterX = candidate.quadrilateral.map { it.x }.average().toFloat()
                        val candidateCenterY = candidate.quadrilateral.map { it.y }.average().toFloat()
                        kotlin.math.hypot(candidateCenterX - center.x, candidateCenterY - center.y)
                    }
                    .take(5)
                    .joinToString(" | ") { candidate ->
                        val candidateCenterX = candidate.quadrilateral.map { it.x }.average().toFloat()
                        val candidateCenterY = candidate.quadrilateral.map { it.y }.average().toFloat()
                        val distance = kotlin.math.hypot(
                            candidateCenterX - center.x,
                            candidateCenterY - center.y,
                        )
                        "${candidate.text}#${candidate.id}@(${candidateCenterX},${candidateCenterY})" +
                            " distance=${java.lang.String.format(java.util.Locale.ROOT, "%.2f", distance)}"
                    }
                val reason = if (cellCharacters.isEmpty()) {
                    "目标像素字格内没有识别到输出字符"
                } else {
                    "目标像素字格内识别到多个候选字符，无法唯一核验"
                }
                throw IllegalStateException(
                    "STRICT_CHARACTER_VERIFY_FAILED: target=${target.text}#${target.id}; " +
                        "expected=$expected; reason=$reason; " +
                        "cell=${target.quadrilateral}; candidates=" +
                        cellCharacters.joinToString { "${it.text}#${it.id}" } +
                        "; nearestOutputCharacters=$nearby"
                )
            }

            val actual = cellCharacters.single()
            check(usedOutputIds.add(actual.id)) {
                "STRICT_CHARACTER_VERIFY_FAILED: output OCR character reused by multiple targets; " +
                    "target=${target.text}#${target.id}; expected=$expected; " +
                    "output=${actual.text}#${actual.id}"
            }
            if (actual.text != expected) {
                throw IllegalStateException(
                    "STRICT_CHARACTER_VERIFY_FAILED: target=${target.text}#${target.id}; " +
                        "expected=$expected; actual=${actual.text}; " +
                        "outputOcrId=${actual.id}; confidence=${actual.confidence}; " +
                        "reason=目标像素字格内识别到的字符与请求字符不一致。"
                )
            }
            check(actual.confidence.isFinite() && actual.confidence > 0f) {
                "STRICT_CHARACTER_VERIFY_FAILED: target=${target.text}#${target.id}; " +
                    "expected=$expected; actual=${actual.text}; " +
                    "confidence=${actual.confidence}; reason=输出 OCR 置信度无效。"
            }
            "严格字符核验 PASS：${target.text}#${target.id} -> $expected；" +
                "输出 OCR=${actual.text}#${actual.id}；bbox=${actual.bounds}；" +
                "confidence=${actual.confidence}；目标像素字格内唯一匹配。"
        }
        return checks
    } finally {
        output.recycle()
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

    var currentCategory by remember { mutableStateOf<EditMode.Category?>(null) }

    val navigationBackStack = remember { mutableStateListOf<Screen>(Screen.Home) }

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
                // Load Chaquopy cv2 first; OpenCV AAR may otherwise load an older libc++_shared.
                PythonReferenceReplacement.prepareRuntime(context)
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

    fun replaceVisualCharacters(
        sourceImage: ImageBitmap,
        instruction: ReplacementInstruction,
        selectedCharacters: List<VisualCharacterHint>,
        referenceCharacters: List<VisualCharacterHint>,
    ) {
        if (textReplacementLoading || selectedCharacters.isEmpty()) return
        val orderedSelectedCharacters = selectedCharacters.sortedWith(
            compareBy<VisualCharacterHint> { it.normalizedCenterY }
                .thenBy { it.normalizedCenterX }
                .thenBy { it.id },
        )
        val changedGlyphs = try {
            mapChangedGlyphsToReplacement(instruction, orderedSelectedCharacters)
        } catch (failure: IllegalArgumentException) {
            textReplacementErrorMessage = failure.message ?: "所选字符与替换指令不匹配。"
            textReplacementError = true
            return
        }
        if (changedGlyphs.isEmpty()) {
            textReplacementErrorMessage = "新旧文字完全相同，无需替换。"
            textReplacementError = true
            return
        }
        val targetsToReplace = changedGlyphs.map { it.first }
        val replacements = changedGlyphs.map { it.second }

        textReplacementLoading = true
        textReplacementError = false
        textReplacementErrorMessage = ""
        textReplacementReport = ""
        textReplacementDebugLog = ""
        textReplacementReportVisible = false
        ocrScope.launch {
            var replacementStage = "读取字符信息"
            var captureDiagnosticsForLog = ""
            var pythonDiagnosticsForFailure = ""
            var uncommittedPatch: PythonReferencePatch? = null
            try {
                // 在清理背景之前，先采集原字符的像素、位置、颜色、字形和重绘参数。
                val captureResult = withContext(Dispatchers.Default) {
                    captureTextCharacterSnapshots(
                        image = sourceImage,
                        characters = targetsToReplace,
                        referenceCharacters = referenceCharacters,
                        replacements = replacements,
                    )
                }
                val replacementPlan = captureResult.snapshots
                captureDiagnosticsForLog = captureResult.diagnostics.joinToString("\n")

                replacementStage = "Python 参考字符替换"
                val pythonReplacement = withContext(Dispatchers.Default) {
                    PythonReferenceReplacement.replace(
                        context = context,
                        source = sourceImage.asAndroidBitmap(),
                        selectedCharacters = captureResult.selectedPixelCharacters,
                        referenceCharacters = captureResult.referencePixelCharacters,
                        replacements = replacements,
                        approvedImageGlyphSampleIdsByTargetId =
                            captureResult.approvedImageGlyphSampleIdsByTargetId,
                        crossRowImageGlyphSampleIdsByTargetId =
                            captureResult.crossRowImageGlyphSampleIdsByTargetId,
                        batchScan = captureResult.batchScan,
                    )
                }
                uncommittedPatch = pythonReplacement
                pythonDiagnosticsForFailure = buildString {
                    appendLine("Python 像素阶段完成；变化像素=${pythonReplacement.changedPixels}")
                    pythonReplacement.reports.forEach(::appendLine)
                }

                replacementStage = "严格字符核验"
                val semanticVerification = withContext(Dispatchers.Default) {
                    verifyRenderedReplacementCharacters(
                        context = context,
                        source = sourceImage.asAndroidBitmap(),
                        patch = pythonReplacement,
                        targets = captureResult.selectedPixelCharacters,
                        replacements = replacements,
                    )
                }
                val pythonReportText = buildString {
                    appendLine("执行引擎：APK 内置 Python 3.10 + OpenCV/NumPy")
                    appendLine("算法源码：receipt_local_glyph_replacement.py（与本地 Python 参考脚本共用）")
                    appendLine(
                        if (captureDiagnosticsForLog.contains("数字替换前景提取：使用 GPT")) {
                            "前景提取：数字对数字替换使用 GPT 灰度 Adaptive Gaussian；blockSize=25；C=11；THRESH_BINARY_INV"
                        } else {
                            "前景提取：原有三尺度 RGB 局部背景阈值；方向、行列与字符格由 PixelTextScanner 生成"
                        },
                    )
                    appendLine("字符定位：8 邻域 connectedComponentsWithStats；OCR 中心锚点只作像素锚点")
                    appendLine("背景修复与重绘：Python Telea + 原始样本 alpha 覆盖率")
                    appendLine("Python 像素补丁：变化像素=${pythonReplacement.changedPixels}；" +
                        "范围=${pythonReplacement.bitmap.width}×${pythonReplacement.bitmap.height}；" +
                        "偏移=${pythonReplacement.offset}")
                    pythonReplacement.reports.forEach(::appendLine)
                    appendLine("严格字符核验：对最终合成图重新执行 APK PaddleOCR；每个目标字格只允许一个输出字符，且识别文字必须与期望完全一致。")
                    semanticVerification.forEach(::appendLine)
                    appendLine("最终状态：像素审计与严格字符核验均已通过。")
                }
                val reportText = pythonReportText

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
                        patchBitmap = pythonReplacement.bitmap,
                        patchOffset = pythonReplacement.offset,
                        originalCharacters = replacementPlan,
                    )
                )
                // The history action now owns the patch bitmap; do not recycle it.
                uncommittedPatch = null
                navigationBackStack.removeLastOrNull()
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
                    appendLine()
                    appendLine("Python 像素阶段诊断：")
                    appendLine(
                        pythonDiagnosticsForFailure.ifBlank {
                            "Python 替换阶段尚未完成，未产生像素补丁审计。"
                        },
                    )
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
                uncommittedPatch?.let { pending ->
                    runCatching { pending.bitmap.asAndroidBitmap().recycle() }
                }
                textReplacementLoading = false
            }
        }
    }

    suspend fun findReplacementTargets(
        sourceText: String,
        replacementText: String,
        sourceImage: ImageBitmap,
    ): ReplacementSearchResult {
        val instruction = when (val parsed = ReplacementInstructionParser.parseFields(sourceText, replacementText)) {
            is InstructionParseResult.Success -> parsed.instruction
            is InstructionParseResult.Error -> {
                return ReplacementSearchResult(
                    instruction = null,
                    candidates = emptyList(),
                    references = emptyList(),
                    initialSelectionIds = emptySet(),
                    error = parsed.message,
                )
            }
        }

        val regions = withContext(Dispatchers.Default) {
            var recognizer: PaddleOCR? = null
            try {
                val modelDirectory = ModelStorage.directory(context)
                val detector = java.io.File(modelDirectory, "ocr_det.onnx")
                val recognizerModel = java.io.File(modelDirectory, "ocr_rec.onnx")
                val recognizerConfig = java.io.File(modelDirectory, "ocr_rec.yml")
                val invalid = listOf(detector, recognizerModel, recognizerConfig)
                    .filterNot { it.isFile && it.length() > 0L }
                check(invalid.isEmpty()) {
                    "OCR 模型未安装或文件无效：${invalid.joinToString { it.name }}；请先在模型管理中导入三个 OCR 模型。"
                }
                PythonReferenceReplacement.prepareRuntime(context)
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
                    detector.absolutePath,
                    recognizerModel.absolutePath,
                    recognizerConfig.absolutePath,
                )
                buildOcrTextRegions(recognizer.recognize(sourceImage.asAndroidBitmap()).results)
            } finally {
                runCatching { recognizer?.release() }
            }
        }
        val hints = buildVisualCharacterHints(regions, sourceImage.width, sourceImage.height)
        return resolveReplacementInstruction(instruction, hints)
    }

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
                    onFindReplacementTargets = ::findReplacementTargets,
                    onApplyTextReplacement = ::replaceVisualCharacters,
                    isReplacementProcessing = textReplacementLoading,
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
