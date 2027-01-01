package dev.shell.photoeditor.models

import android.content.Context
import android.graphics.Bitmap
import com.chaquo.python.Python
import dev.shell.photoeditor.ui.PythonReferencePixelScan
import dev.shell.photoeditor.ui.VisualCharacterHint
import dev.shell.photoeditor.ui.scanPixelTextAndAssociateVisualHints
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class FontGptGenerationResult(
    val fontPathsByCharacter: Map<String, List<String>>,
    val reports: List<String>,
    val temporaryDirectory: File?,
)

/**
 * Runs FontGPT v2.6 on source-pixel-derived reference glyphs. The result is a
 * temporary single-glyph TTF candidate; the existing GPT image renderer still
 * performs row fitting, AA/colour calibration, background repair and pixel audit.
 */
internal object FontGptGlyphGenerator {
    private const val MODEL_FILE = "fontgpt_v2.6_fp32.onnx"
    private const val METADATA_FILE = "fontgpt_v2.6_runtime_metadata.json"
    private const val MAX_CONTOUR_POINTS = 144
    private const val MAX_CONTOURS = 48

    private data class PixelGlyph(
        val hint: VisualCharacterHint,
        val label: Int,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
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
        val model = File(modelDirectory, MODEL_FILE)
        if (!model.isFile) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：未安装 v2.6 FP32 模型；本次继续使用原有像素/字体候选流程。"),
                null,
            )
        }
        val metadata = File(modelDirectory, METADATA_FILE)
        if (!metadata.isFile) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：已发现权重，但缺少运行时元数据；请导入包含 ONNX 和 metadata 的完整模型 ZIP。"),
                null,
            )
        }

        val targets = replacements.mapNotNull { it.singleOrNull() }
            .filter { it.code in 0x21..0x7e }
            .distinct()
        if (targets.isEmpty()) {
            return FontGptGenerationResult(emptyMap(), listOf("FontGPT：本次没有可生成的 ASCII 字符。"), null)
        }

        val hints = (references + selected)
            .distinctBy { it.id }
            .filter { isUsableHint(it) }
        if (hints.size < 4) {
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：原图可用的 ASCII 样本不足四个；未伪造供体，保留既有绘制路径。"),
                null,
            )
        }

        val diagnostics = mutableListOf<String>()
        val scan = try {
            scanPixelTextAndAssociateVisualHints(
                source = source,
                visualHints = hints,
                diagnostics = diagnostics,
                diagnosticHintIds = selected.mapTo(mutableSetOf()) { it.id },
            )
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：原图参考字形扫描失败：${failure.message ?: failure.javaClass.simpleName}"),
                null,
            )
        }
        val pixelGlyphs = hints.mapNotNull { hint ->
            val label = scan.batchScan.componentLabelByHintId[hint.id] ?: return@mapNotNull null
            val stats = scan.batchScan.componentStats
            val offset = label * 5
            if (offset + 4 >= stats.size) return@mapNotNull null
            val width = stats[offset + 2]
            val height = stats[offset + 3]
            if (width < 2 || height < 4) return@mapNotNull null
            PixelGlyph(
                hint = hint,
                label = label,
                x = stats[offset],
                y = stats[offset + 1],
                width = width,
                height = height,
            )
        }
        val reports = mutableListOf<String>()
        reports += diagnostics
        if (pixelGlyphs.size < 4) {
            reports += "FontGPT：像素扫描后仅剩 ${pixelGlyphs.size}/4 个完整参考字形；没有使用 OCR 框代替字形轮廓。"
            return FontGptGenerationResult(emptyMap(), reports, null)
        }

        val temporaryDirectory = File(
            context.cacheDir,
            "fontgpt-candidates-${System.nanoTime()}",
        )
        check(temporaryDirectory.mkdirs() || temporaryDirectory.isDirectory) {
            "FONTGPT_CANDIDATE_DIRECTORY_CREATE_FAILED"
        }

        val codec = try {
            FontGptScribeCodec(metadata.readText(Charsets.UTF_8))
        } catch (failure: Throwable) {
            temporaryDirectory.deleteRecursively()
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：运行时元数据无效：${failure.message ?: failure.javaClass.simpleName}"),
                null,
            )
        }

        val fontPaths = linkedMapOf<String, List<String>>()
        val runtime = try {
            FontGptOnnxRuntime.create(context.applicationContext)
        } catch (failure: Throwable) {
            temporaryDirectory.deleteRecursively()
            if (failure is CancellationException) throw failure
            return FontGptGenerationResult(
                emptyMap(),
                listOf("FontGPT：ONNX 模型加载失败：${failure.message ?: failure.javaClass.simpleName}"),
                null,
            )
        }

        try {
            for (target in targets) {
                try {
                    val targetRowY = selected.map { it.normalizedCenterY }.average().toFloat()
                    val selectedPixelHeights = pixelGlyphs
                        .filter { it.hint.id in selected.mapTo(mutableSetOf()) { selectedHint -> selectedHint.id } }
                        .map { it.height }
                    val targetHeight = selectedPixelHeights.sorted().let { values ->
                        if (values.isEmpty()) pixelGlyphs.map { it.height }.sorted()[pixelGlyphs.size / 2]
                        else values[values.size / 2]
                    }
                    val chosen = chooseReferences(
                        glyphs = pixelGlyphs,
                        sourceHeight = source.height,
                        targetRowY = targetRowY,
                        targetHeight = targetHeight.toDouble(),
                        target = target,
                    )
                    if (chosen.size != 4) {
                        reports += "FontGPT $target：同行/同字号完整参考样本仅 ${chosen.size}/4 个，跳过此字符。"
                        continue
                    }

                    val medianHeight = median(chosen.map { it.height.toDouble() })
                    val medianGap = medianGap(chosen).coerceAtLeast(1.0)
                    val scale = 0.70 / medianHeight.coerceAtLeast(1.0)
                    val referenceGlyphs = chosen.map { glyph ->
                        extractReferenceGlyph(
                            source = source,
                            scan = scan,
                            glyph = glyph,
                            scale = scale,
                            sideBearingPx = medianGap * 0.5,
                            gapPx = medianGap,
                        )
                    }
                    val decoded = codec.generate(
                        runtime = runtime,
                        references = referenceGlyphs,
                        target = target,
                        maxNewTokens = 900,
                    )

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
                    val ttfFile = File(
                        temporaryDirectory,
                        "fontgpt_v26_${target.code.toString(16)}.ttf",
                    )
                    Python.getInstance()
                        .getModule("gpt_fontgpt_ttf_builder")
                        .callAttr("write_ttf", spec.toString(), ttfFile.absolutePath)
                    check(ttfFile.isFile && ttfFile.length() > 0L) {
                        "FONTGPT_TTF_BUILD_FAILED: target=$target"
                    }
                    fontPaths[target.toString()] = listOf(ttfFile.absolutePath)
                    reports += "FontGPT $target：已生成候选字形；refs=${chosen.joinToString("") { it.hint.text }}；" +
                        "contours=${decoded.contours.size}；tokens=${decoded.generatedTokens}；" +
                        "end=${decoded.ended}；advanceStop=${decoded.stoppedAtAdvance}；" +
                        "truncated=${decoded.truncated}；advance=${"%.4f".format(java.util.Locale.ROOT, decoded.advance)}em。"
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    reports += "FontGPT $target：生成失败，保留既有候选路径；" +
                        "${failure.message ?: failure.javaClass.simpleName}"
                }
            }
        } finally {
            runtime.close()
        }

        if (fontPaths.isEmpty()) {
            temporaryDirectory.deleteRecursively()
            return FontGptGenerationResult(emptyMap(), reports, null)
        }
        reports += "FontGPT：本次生成 ${fontPaths.size}/${targets.size} 个字形候选；结果交给现有行风格拟合与最终像素审计。"
        return FontGptGenerationResult(fontPaths, reports, temporaryDirectory)
    }

    private fun isUsableHint(hint: VisualCharacterHint): Boolean {
        val character = hint.text.singleOrNull() ?: return false
        if (character.code !in 0x21..0x7e) return false
        // A component-only "i"/"j" loses its detached dot. Do not use an
        // incomplete OCR-associated component as a font-style reference.
        if (character == 'i' || character == 'j') return false
        return true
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
        val inTargetRow = glyphs.filter {
            abs(it.hint.normalizedCenterY - targetRowY) <= rowTolerance &&
                abs(it.height - targetHeight) <= heightTolerance &&
                it.hint.text.singleOrNull() != target
        }
        val unique = inTargetRow
            .distinctBy { it.hint.text }
            .sortedWith(
                compareBy<PixelGlyph> { abs(it.hint.normalizedCenterY - targetRowY) }
                    .thenBy { abs(it.height - targetHeight) }
                    .thenByDescending { it.hint.confidence }
                    .thenBy { it.x },
            )
        if (unique.size >= 4) return unique.take(4)

        // If the selected row is sparse, widen only to source glyphs whose measured
        // cap height remains close to the row. Never read geometry from OCR rectangles.
        return glyphs
            .filter {
                abs(it.height - targetHeight) <= max(3.0, targetHeight * 0.22) &&
                    it.hint.text.singleOrNull() != target
            }
            .distinctBy { it.hint.text }
            .sortedWith(
                compareBy<PixelGlyph> { abs(it.hint.normalizedCenterY - targetRowY) }
                    .thenBy { abs(it.height - targetHeight) }
                    .thenByDescending { it.hint.confidence },
            )
            .take(4)
    }

    private fun median(values: List<Double>): Double {
        require(values.isNotEmpty()) { "FONTGPT_MEDIAN_EMPTY" }
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) * 0.5
        } else {
            sorted[middle]
        }
    }

    private fun medianGap(glyphs: List<PixelGlyph>): Double {
        val gaps = glyphs
            .sortedBy { it.x }
            .zipWithNext()
            .mapNotNull { (left, right) ->
                (right.x - (left.x + left.width)).takeIf { it > 0 }?.toDouble()
            }
        return if (gaps.isEmpty()) {
            median(glyphs.map { it.width.toDouble() }) * 0.15
        } else {
            median(gaps)
        }
    }

    private fun extractReferenceGlyph(
        source: Bitmap,
        scan: PythonReferencePixelScan,
        glyph: PixelGlyph,
        scale: Double,
        sideBearingPx: Double,
        gapPx: Double,
    ): FontGptReferenceGlyph {
        val width = glyph.width
        val height = glyph.height
        val maskBytes = ByteArray(width * height)
        val labels = scan.batchScan.labels
        for (y in 0 until height) {
            val rowOffset = (glyph.y + y) * source.width + glyph.x
            for (x in 0 until width) {
                if (labels[rowOffset + x] == glyph.label) {
                    maskBytes[y * width + x] = 0xff.toByte()
                }
            }
        }

        val mask = Mat(height, width, CvType.CV_8UC1)
        val contourInput = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            check(mask.put(0, 0, maskBytes) == maskBytes.size) {
                "FONTGPT_REFERENCE_MASK_WRITE_FAILED"
            }
            mask.copyTo(contourInput)
            Imgproc.findContours(
                contourInput,
                contours,
                hierarchy,
                Imgproc.RETR_TREE,
                Imgproc.CHAIN_APPROX_NONE,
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
                .take(MAX_CONTOURS)

            require(paths.isNotEmpty()) {
                "FONTGPT_REFERENCE_CONTOURS_MISSING: ${glyph.hint.text}#${glyph.hint.id}"
            }
            val advance = (sideBearingPx + width + gapPx * 0.5) * scale
            return FontGptReferenceGlyph(
                character = glyph.hint.text.single(),
                contours = paths,
                advance = advance,
            )
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            contourInput.release()
            mask.release()
        }
    }
}
