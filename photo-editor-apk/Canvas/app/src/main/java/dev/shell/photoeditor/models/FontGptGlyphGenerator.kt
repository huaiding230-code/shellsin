package dev.shell.photoeditor.models

import android.content.Context
import android.graphics.Bitmap
import com.chaquo.python.Python
import dev.shell.photoeditor.ui.PythonReferencePixelScan
import dev.shell.photoeditor.ui.VisualCharacterHint
import dev.shell.photoeditor.ui.scanPixelTextAndAssociateVisualHints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

internal data class FontGptGenerationResult(
    val fontPathsByCharacter: Map<String, List<String>>,
    val reports: List<String>,
    val temporaryDirectory: File?,
)

/**
 * Generates a temporary one-glyph TTF from the v2.6 ONNX model and four
 * source-image pixel references. The existing GPT pixel renderer still owns
 * target geometry, row fitting, alpha, colour, background repair and audit.
 */
internal object FontGptGlyphGenerator {
    private const val METADATA_FILE = "fontgpt_v2.6_runtime_metadata.json"
    private const val MAX_CONTOURS = 12
    private const val MAX_CONTOUR_POINTS = 96
    private const val MAX_MODEL_GENERATION_MS = 45_000L
    private const val MAX_MODEL_NEW_TOKENS = 900
    private const val LEGACY_MODEL_NEW_TOKENS = 64

    private data class PixelGlyph(
        val hint: VisualCharacterHint,
        val label: Int,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val maskBytes: ByteArray,
    )

    suspend fun generate(
        context: Context,
        source: Bitmap,
        selected: List<VisualCharacterHint>,
        references: List<VisualCharacterHint>,
        replacements: List<String>,
    ): FontGptGenerationResult {
        require(selected.isNotEmpty() && selected.size == replacements.size) {
            "FONTGPT_TARGET_SELECTION_MISMATCH"
        }
        val modelDirectory = ModelStorage.directory(context.applicationContext)
        val cachePrefill = File(modelDirectory, FontGptOnnxRuntime.PREFILL_FILE_NAME)
        val cacheDecode = File(modelDirectory, FontGptOnnxRuntime.DECODE_FILE_NAME)
        val cacheWeights = File(modelDirectory, FontGptOnnxRuntime.SHARED_WEIGHTS_FILE_NAME)
        val legacyModel = File(modelDirectory, FontGptOnnxRuntime.MODEL_FILE_NAME)
        val hasCachePackage =
            cachePrefill.isFile && cacheDecode.isFile && cacheWeights.isFile
        val model = when {
            hasCachePackage -> cachePrefill
            legacyModel.isFile -> legacyModel
            else -> null
        }
        if (model == null) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf(
                    "FontGPT：模型未安装；需要完整 KV-cache 模型包（prefill/decode/weights）或旧版 FP32 图，本次无法生成模型字形。"
                ),
                null,
            )
        }
        val metadata = File(modelDirectory, METADATA_FILE)
        if (!metadata.isFile) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：发现 ONNX 权重但缺少 runtime metadata；请导入完整模型 ZIP。"),
                null,
            )
        }

        val targets = replacements.mapNotNull { it.singleOrNull() }
            .filter { it.code in 0x21..0x7e }
            .distinct()
        if (targets.isEmpty()) {
            return FontGptGenerationResult(emptyMap(), listOf("FontGPT：本次无可生成的 ASCII 目标。"), null)
        }

        val hints = (references + selected)
            .distinctBy { it.id }
            .filter { isUsableHint(it) || (it.id in selected.map { selectedHint -> selectedHint.id } && isPrintableAscii(it)) }
        if (hints.size < 4) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：原图语义提示不足四个可用 ASCII 字符；未使用 OCR 框代替真实字形。"),
                null,
            )
        }

        val selectedIds = selected.mapTo(mutableSetOf()) { it.id }
        val selectedGlobalY = selected.map { it.normalizedCenterY }.average().toFloat()
        val preferredByLabel = mutableListOf<VisualCharacterHint>()
        val nearRowHints = hints.filter {
            isUsableHint(it) && abs(it.normalizedCenterY - selectedGlobalY) <= 0.12f
        }.distinctBy { it.text }
        // Include requested output characters first: when the original image
        // already contains a same-row donor, the main pixel renderer can reuse
        // it and there is no reason to load or run the 658 MB ONNX model.
        for (wanted in targets) {
            nearRowHints.firstOrNull { it.text == wanted.toString() }?.let(preferredByLabel::add)
        }
        for (wanted in listOf("H", "o", "a", "g")) {
            nearRowHints.firstOrNull { it.text == wanted }?.let(preferredByLabel::add)
        }
        for (hint in nearRowHints.sortedWith(
            compareBy<VisualCharacterHint> { abs(it.normalizedCenterY - selectedGlobalY) }
                .thenByDescending { it.confidence }
                .thenBy { it.normalizedCenterX },
        )) {
            if (preferredByLabel.size >= 12) break
            if (preferredByLabel.none { it.text == hint.text }) preferredByLabel += hint
        }
        if (preferredByLabel.size < 4) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：目标行附近找不到四种不同的 ASCII 源字符。"),
                null,
            )
        }

        // Only scan a local band containing the selected row and possible style
        // references. The main editor still performs its own single full-image
        // replacement scan; FontGPT does not trigger another full-image scan.
        val regionHints = (selected + preferredByLabel).distinctBy { it.id }
        val margin = max(
            64f,
            (regionHints.maxOfOrNull { it.anchorSearchRadiusPx } ?: 24f) * 3f,
        ).coerceAtMost(180f)
        val minAnchorX = regionHints.minOf { it.normalizedCenterX * source.width }
        val maxAnchorX = regionHints.maxOf { it.normalizedCenterX * source.width }
        val minAnchorY = regionHints.minOf { it.normalizedCenterY * source.height }
        val maxAnchorY = regionHints.maxOf { it.normalizedCenterY * source.height }
        val regionLeft = (minAnchorX - margin).toInt().coerceAtLeast(0)
        val regionTop = (minAnchorY - margin).toInt().coerceAtLeast(0)
        val regionRight = (maxAnchorX + margin).toInt().plus(1).coerceAtMost(source.width)
        val regionBottom = (maxAnchorY + margin).toInt().plus(1).coerceAtMost(source.height)
        require(regionRight - regionLeft >= 3 && regionBottom - regionTop >= 3) {
            "FONTGPT_REFERENCE_SCAN_REGION_INVALID"
        }
        // Never turn the optional local-reference pass into a second full-image
        // scan, and never recycle the caller's source if Bitmap.createBitmap
        // can return it unchanged for an immutable full-size crop.
        if (regionLeft == 0 && regionTop == 0 &&
            regionRight == source.width && regionBottom == source.height
        ) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：参考区覆盖整张图片；为避免重复全图分割，本次跳过模型候选。"),
                null,
            )
        }
        val regionBitmap = Bitmap.createBitmap(
            source, regionLeft, regionTop,
            regionRight - regionLeft, regionBottom - regionTop,
        )
        val localHints = regionHints.map { hint ->
            hint.copy(
                normalizedCenterX = (
                    (hint.normalizedCenterX * source.width - regionLeft) /
                        (regionRight - regionLeft)
                    ).coerceIn(0f, 1f),
                normalizedCenterY = (
                    (hint.normalizedCenterY * source.height - regionTop) /
                        (regionBottom - regionTop)
                    ).coerceIn(0f, 1f),
            )
        }

        val diagnostics = mutableListOf<String>()
        val scan = try {
            scanPixelTextAndAssociateVisualHints(
                source = regionBitmap,
                visualHints = localHints,
                diagnostics = diagnostics,
                diagnosticHintIds = selectedIds,
            )
        } catch (failure: Exception) {
            regionBitmap.recycle()
            if (failure is CancellationException) throw failure
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：本地参考字形像素扫描失败：" + (failure.message ?: failure.javaClass.simpleName)),
                null,
            )
        } finally {
            if (!regionBitmap.isRecycled) regionBitmap.recycle()
        }

        val localWidth = regionRight - regionLeft
        val pixelGlyphs = localHints.mapNotNull { hint ->
            val label = scan.batchScan.componentLabelByHintId[hint.id] ?: return@mapNotNull null
            val offset = label * 5
            val stats = scan.batchScan.componentStats
            if (offset + 4 >= stats.size) return@mapNotNull null
            val width = stats[offset + 2]
            val height = stats[offset + 3]
            if (width < 2 || height < 4) return@mapNotNull null
            val left = stats[offset]
            val top = stats[offset + 1]
            val mask = ByteArray(width * height)
            for (y in 0 until height) {
                val rowOffset = (top + y) * localWidth + left
                for (x in 0 until width) {
                    if (scan.batchScan.labels[rowOffset + x] == label) {
                        mask[y * width + x] = 0xff.toByte()
                    }
                }
            }
            PixelGlyph(hint, label, left, top, width, height, mask)
        }
        val reports = diagnostics.toMutableList()
        reports += "FontGPT：只扫描参考行局部像素区 " +
            "${regionRight - regionLeft}×${regionBottom - regionTop}px；" +
            "OCR 仅作中心锚点，字形边界来自局部源像素。"
        if (pixelGlyphs.count { it.hint.id in selectedIds } != selected.size) {
            reports += "FontGPT：所选字符未全部关联到完整源像素组件，跳过模型候选。"
            return FontGptGenerationResult(emptyMap(), reports, null)
        }
        if (pixelGlyphs.size < 4) {
            reports += "FontGPT：完整像素样本少于四个，跳过模型候选。"
            return FontGptGenerationResult(emptyMap(), reports, null)
        }

        val selectedLocalY = localHints
            .filter { it.id in selectedIds }
            .map { it.normalizedCenterY }
            .average().toFloat()
        val selectedHeights = pixelGlyphs
            .filter { it.hint.id in selectedIds }
            .map { it.height.toDouble() }
            .ifEmpty { pixelGlyphs.map { it.height.toDouble() } }
        val targetHeight = median(selectedHeights)
        val localRegionHeight = (regionBottom - regionTop).coerceAtLeast(1).toDouble()
        val rowTolerance = max(4.0 / localRegionHeight, targetHeight / localRegionHeight * 0.35)
        val heightTolerance = max(2.0, targetHeight * 0.18)
        val modelReferencesByTarget = linkedMapOf<Char, List<PixelGlyph>>()
        for (target in targets) {
            val hasNativeDonor = pixelGlyphs.any { glyph ->
                glyph.hint.id !in selectedIds &&
                    glyph.hint.text.singleOrNull() == target &&
                    abs(glyph.hint.normalizedCenterY - selectedLocalY) <= rowTolerance &&
                    abs(glyph.height - targetHeight) <= heightTolerance
            }
            if (hasNativeDonor) {
                reports += "FontGPT $target：原图已有同行、同字号真实像素供体；跳过 ONNX，交由主像素流程复用。"
                continue
            }
            val chosen = chooseReferences(
                glyphs = pixelGlyphs,
                sourceHeight = regionBottom - regionTop,
                targetRowY = selectedLocalY,
                targetHeight = targetHeight,
                target = target,
            )
            if (chosen.size != 4) {
                reports += "FontGPT $target：同行/同字号可用的不同源字符不足四个，跳过模型。"
                continue
            }
            modelReferencesByTarget[target] = chosen
        }
        if (modelReferencesByTarget.isEmpty()) {
            reports += "FontGPT：现有真实像素供体或可用参考字足以走原流程；未加载 ONNX 模型。"
            return FontGptGenerationResult(emptyMap(), reports, null)
        }

        // Cache-aware FP32 inference is the normal mobile path. Legacy full-prefix
        // packages remain supported below with a deliberately smaller token cap.
        reports += "FontGPT：开始实际模型字形生成；权重=${model.name}；缓存解码优先；最多 900 Token/目标（旧版模型 64）；单批推理预算 45 秒。"

        val outputDirectory = File(context.cacheDir, "fontgpt-candidates-" + System.nanoTime())
        check(outputDirectory.mkdirs() || outputDirectory.isDirectory) {
            "FONTGPT_CANDIDATE_DIRECTORY_CREATE_FAILED"
        }

        val codec = try {
            FontGptScribeCodec(metadata.readText(Charsets.UTF_8))
        } catch (failure: Exception) {
            outputDirectory.deleteRecursively()
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：运行时元数据校验失败：" + (failure.message ?: failure.javaClass.simpleName)),
                null,
            )
        }

        // The budget includes ONNX session creation/loading, not only token decoding.
        val generationDeadlineNanos =
            System.nanoTime() + MAX_MODEL_GENERATION_MS * 1_000_000L
        val runtime = try {
            FontGptOnnxRuntime.create(context.applicationContext)
        } catch (failure: Exception) {
            outputDirectory.deleteRecursively()
            if (failure is CancellationException) throw failure
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：ONNX 模型加载失败：" + (failure.message ?: failure.javaClass.simpleName)),
                null,
            )
        }

        val generatedPaths = linkedMapOf<String, List<String>>()
        try {
            for ((target, chosen) in modelReferencesByTarget) {
                try {
                    val remainingMillis =
                        (generationDeadlineNanos - System.nanoTime()) / 1_000_000L
                    if (remainingMillis <= 0L) {
                        reports += "FontGPT：本次 ONNX 总推理时间达到 8 秒上限；剩余字符沿用原像素/字库路径。"
                        break
                    }
                    val referenceHeight = median(chosen.map { it.height.toDouble() })
                    val scale = 0.70 / referenceHeight.coerceAtLeast(1.0)
                    val gap = medianGap(chosen).coerceAtLeast(1.0)
                    val referenceGlyphs = chosen.map { glyph ->
                        extractReferenceGlyph(
                            glyph = glyph,
                            scale = scale,
                            sideBearingPx = gap * 0.5,
                            gapPx = gap,
                        )
                    }
                    // ONNX session.run is synchronous. Keep every token step off
                    // the UI dispatcher so progress animations and cancellation remain responsive.
                    val decoded = withContext(Dispatchers.IO) {
                        codec.generate(
                            runtime = runtime,
                            references = referenceGlyphs,
                            target = target,
                            maxNewTokens = if (runtime.supportsKvCache) {
                                MAX_MODEL_NEW_TOKENS
                            } else {
                                LEGACY_MODEL_NEW_TOKENS
                            },
                            maxDurationMillis = remainingMillis,
                        )
                    }

                    val contourJson = JSONArray()
                    decoded.contours.forEach { contour ->
                        val points = JSONArray()
                        contour.forEach { point ->
                            points.put(JSONArray().put(point.x).put(point.y))
                        }
                        contourJson.put(points)
                    }
                    val spec = JSONObject()
                        .put("character", target.toString())
                        .put("contours", contourJson)
                        .put("advance", decoded.advance)
                    val outputFile = File(
                        outputDirectory,
                        "fontgpt_v26_" + target.code.toString(16) + ".ttf",
                    )
                    Python.getInstance()
                        .getModule("gpt_fontgpt_ttf_builder")
                        .callAttr("write_ttf", spec.toString(), outputFile.absolutePath)
                    check(outputFile.isFile && outputFile.length() > 0L) {
                        "FONTGPT_TTF_BUILD_FAILED"
                    }
                    generatedPaths[target.toString()] = listOf(outputFile.absolutePath)
                    reports += "FontGPT $target：模型生成候选；参考字=" +
                        chosen.joinToString("") { it.hint.text } +
                        "；轮廓=" + decoded.contours.size +
                        "；Token=" + decoded.generatedTokens +
                        "；end=" + decoded.ended +
                        "；advanceStop=" + decoded.stoppedAtAdvance +
                        "；truncated=" + decoded.truncated +
                        "；advance=" + String.format(Locale.ROOT, "%.4f", decoded.advance) + "em。"
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    reports += "FontGPT $target：模型候选生成失败，沿用原路径：" +
                        (failure.message ?: failure.javaClass.simpleName)
                }
            }
        } finally {
            runtime.close()
        }

        if (generatedPaths.isEmpty()) {
            outputDirectory.deleteRecursively()
            reports += "FontGPT：本次没有生成可用字形候选；未改变现有渲染路径。"
            return FontGptGenerationResult(emptyMap(), reports, null)
        }
        reports += "FontGPT：生成 " + generatedPaths.size + "/" + targets.size +
            " 个单字 TTF 候选，交给既有同行风格拟合与最终像素审计。"
        return FontGptGenerationResult(generatedPaths, reports, outputDirectory)
    }

    private fun isPrintableAscii(hint: VisualCharacterHint): Boolean =
        hint.text.singleOrNull()?.code?.let { it in 0x21..0x7e } == true

    private fun isUsableHint(hint: VisualCharacterHint): Boolean {
        val character = hint.text.singleOrNull() ?: return false
        if (character.code !in 0x21..0x7e) return false
        // The scanner's single connected component misses the detached dot in i/j.
        return character != 'i' && character != 'j'
    }

    private fun chooseReferences(
        glyphs: List<PixelGlyph>,
        sourceHeight: Int,
        targetRowY: Float,
        targetHeight: Double,
        target: Char,
    ): List<PixelGlyph> {
        val rowTolerance = max(4.0 / sourceHeight.coerceAtLeast(1), targetHeight / sourceHeight * 0.35)
        val heightTolerance = max(2.0, targetHeight * 0.18)
        val inRow = glyphs.filter {
            isUsableHint(it.hint) &&
                abs(it.hint.normalizedCenterY - targetRowY) <= rowTolerance &&
                abs(it.height - targetHeight) <= heightTolerance &&
                it.hint.text.singleOrNull() != target
        }
        val ranked = inRow.distinctBy { it.hint.text }.sortedWith(
            compareBy<PixelGlyph> { abs(it.hint.normalizedCenterY - targetRowY) }
                .thenBy { abs(it.height - targetHeight) }
                .thenByDescending { it.hint.confidence }
                .thenBy { it.x },
        )
        if (ranked.size >= 4) return ranked.take(4)

        // Sparse rows may use another row only when real measured pixel height matches.
        return glyphs.filter {
            isUsableHint(it.hint) &&
                abs(it.height - targetHeight) <= max(3.0, targetHeight * 0.22) &&
                it.hint.text.singleOrNull() != target
        }.distinctBy { it.hint.text }.sortedWith(
            compareBy<PixelGlyph> { abs(it.hint.normalizedCenterY - targetRowY) }
                .thenBy { abs(it.height - targetHeight) }
                .thenByDescending { it.hint.confidence },
        ).take(4)
    }

    private fun median(values: List<Double>): Double {
        require(values.isNotEmpty()) { "FONTGPT_MEDIAN_EMPTY" }
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) * 0.5
        } else sorted[middle]
    }

    private fun medianGap(glyphs: List<PixelGlyph>): Double {
        val gaps = glyphs.sortedBy { it.x }.zipWithNext().mapNotNull { (left, right) ->
            (right.x - (left.x + left.width)).takeIf { it > 0 }?.toDouble()
        }.sorted()
        return if (gaps.isNotEmpty()) median(gaps)
        else median(glyphs.map { it.width.toDouble() }) * 0.15
    }

    private fun extractReferenceGlyph(
        glyph: PixelGlyph,
        scale: Double,
        sideBearingPx: Double,
        gapPx: Double,
    ): FontGptReferenceGlyph {
        val width = glyph.width
        val height = glyph.height
        val maskBytes = glyph.maskBytes

        val mask = Mat(height, width, CvType.CV_8UC1)
        val input = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            check(mask.put(0, 0, maskBytes) == maskBytes.size) {
                "FONTGPT_REFERENCE_MASK_WRITE_FAILED"
            }
            mask.copyTo(input)
            Imgproc.findContours(
                input, contours, hierarchy,
                Imgproc.RETR_TREE, Imgproc.CHAIN_APPROX_NONE,
            )

            val paths = contours.mapNotNull { contour ->
                val raw = contour.toArray()
                if (raw.size < 3) return@mapNotNull null
                val original = MatOfPoint2f()
                val simplified = MatOfPoint2f()
                try {
                    original.fromArray(*raw)
                    Imgproc.approxPolyDP(original, simplified, 0.35, true)
                    val points = simplified.toArray()
                    if (points.size < 3) return@mapNotNull null
                    val sampled = if (points.size <= MAX_CONTOUR_POINTS) points else {
                        List(MAX_CONTOUR_POINTS) { index ->
                            points[(index.toLong() * points.size / MAX_CONTOUR_POINTS).toInt()]
                        }.toTypedArray()
                    }
                    sampled.map { point ->
                        FontGptPoint(
                            x = (sideBearingPx + point.x) * scale,
                            y = (point.y - height) * scale,
                        )
                    }
                } finally {
                    simplified.release()
                    original.release()
                }
            }.filter { it.size >= 3 }
                .sortedByDescending { abs(signedArea(it)) }
                .take(MAX_CONTOURS)
            require(paths.isNotEmpty()) { "FONTGPT_REFERENCE_CONTOURS_MISSING" }

            val advance = (sideBearingPx + width + gapPx * 0.5) * scale
            return FontGptReferenceGlyph(
                character = glyph.hint.text.single(),
                contours = paths,
                advance = advance,
            )
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            input.release()
            mask.release()
        }
    }

    private fun signedArea(points: List<FontGptPoint>): Double {
        var sum = 0.0
        for (index in points.indices) {
            val next = points[(index + 1) % points.size]
            sum += points[index].x * next.y - next.x * points[index].y
        }
        return sum * 0.5
    }
}
