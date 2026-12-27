/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size as CvSize
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 原图视觉扫描模块：阶段 1–5。
 *
 * 此文件只负责从原始像素产生前景、组件、方向/行列和真实字符格。
 * OCR 框不参与扫描几何；仅在后续语义关联阶段作为文字标签锚点。
 * 这里不生成替换字形、不修复背景，也不执行最终绘制。
 */

private fun Float.formatDiagnostic(decimals: Int = 2): String =
    java.lang.String.format(java.util.Locale.ROOT, "%.${decimals}f", this)

private fun pixelHalfExtentOnAxis(axis: Offset): Float =
    (kotlin.math.abs(axis.x) + kotlin.math.abs(axis.y)) * 0.5f

private fun centerOf(points: List<Offset>): Offset = Offset(
    points.map { it.x }.average().toFloat(),
    points.map { it.y }.average().toFloat(),
)

private fun median(values: List<Float>, fallback: Float): Float {
    if (values.isEmpty()) return fallback
    val sorted = values.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2f
    } else {
        sorted[middle]
    }
}

internal data class GlyphSampleCell(
    val cropBounds: IntRect,
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val minAdvance: Float,
    val maxAdvance: Float,
    val minCross: Float,
    val maxCross: Float,
    val isVertical: Boolean,
    // 首次像素分割确认的原图前景像素，后续统计直接复用，避免小数点被二次阈值漏掉。
    val sourceInkPixelIndices: IntArray,
) {
    fun contains(globalX: Float, globalY: Float): Boolean {
        val along = globalX * advanceAxis.x + globalY * advanceAxis.y
        val across = globalX * crossAxis.x + globalY * crossAxis.y
        return along >= minAdvance && along < maxAdvance &&
            across >= minCross && across < maxCross
    }
}

/**
 * Pixel-derived ink bounds without the extra whitespace used by the editable cell.
 * Donor compatibility must compare actual foreground pixels, not crop padding.
 */
internal fun GlyphSampleCell.sourceInkBounds(imageWidth: Int, imageHeight: Int): IntRect? {
    if (imageWidth <= 0 || imageHeight <= 0) return null
    val pixelCount = imageWidth.toLong() * imageHeight.toLong()
    var left = imageWidth
    var top = imageHeight
    var right = -1
    var bottom = -1
    sourceInkPixelIndices.forEach { index ->
        if (index < 0 || index.toLong() >= pixelCount) return@forEach
        val x = index % imageWidth
        val y = index / imageWidth
        left = min(left, x)
        top = min(top, y)
        right = max(right, x + 1)
        bottom = max(bottom, y + 1)
    }
    return if (right > left && bottom > top) IntRect(left, top, right, bottom) else null
}

internal data class ScannedImageGlyph(
    val cell: GlyphSampleCell,
    val lineId: Int,
    val inkStart: Float,
    val inkEnd: Float,
)

private data class PixelTextComponent(
    val label: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val area: Int,
    val centerX: Float,
    val centerY: Float,
    val minCross: Float,
    val maxCross: Float,
)

internal class IntArrayBuffer(initialCapacity: Int = 256) {
    private var values = IntArray(initialCapacity.coerceAtLeast(8))
    var size: Int = 0
        private set

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(values.size * 2)
        values[size++] = value
    }

    fun toIntArray(): IntArray = values.copyOf(size)
}

/**
 * 只从整张原图像素建立文字行和字符格。OCR 坐标不会传入此函数。
 * 先估计局部背景，再按墨迹连通组件聚合文字行，最后用行内真实空白分割字符。
 */

internal data class TargetLocalPixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val ocrCharacters: List<OcrCharacterRegion>,
)

/**
 * OCR 四边形只用于确定局部搜索邻域；ROI 内的真实字符格仍由原始像素建立。
 * 全图扫描失败时，此路径能独立定位目标所在行/列，不用 OCR 框伪造字形边界。
 */
/**
 * The receipt reference uses adaptive Gaussian foreground extraction (block=25, C=11).
 * Android applies the same local preprocessing, then reuses the common geometric
 * projection/blank-gap segmenter on a binary view. Returned pixel indices still
 * address the original-resolution ROI; later glyph sampling reads the original image.
 */
private fun scanTargetRoiWithAdaptiveGaussianMask(
    source: Bitmap,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    diagnostics: MutableList<String>,
): List<ScannedImageGlyph> {
    require(width >= 3 && height >= 3) {
        "LOCAL_ADAPTIVE_ROI_TOO_SMALL: " + width + "x" + height
    }
    var sourceRoi: Bitmap? = null
    val rgba = Mat()
    val gray = Mat()
    val foreground = Mat()
    try {
        val roiBitmap = Bitmap.createBitmap(source, left, top, width, height)
        sourceRoi = roiBitmap
        Utils.bitmapToMat(roiBitmap, rgba)
        when (rgba.channels()) {
            4 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            3 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY)
            else -> error("LOCAL_ADAPTIVE_CHANNELS_INVALID: " + rgba.channels())
        }
        var blockSize = min(25, min(width, height))
        if (blockSize % 2 == 0) blockSize--
        blockSize = blockSize.coerceAtLeast(3)
        Imgproc.adaptiveThreshold(
            gray,
            foreground,
            255.0,
            Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
            Imgproc.THRESH_BINARY_INV,
            blockSize,
            11.0,
        )
        val foregroundCount = Core.countNonZero(foreground)
        val totalPixels = width.toLong() * height
        val foregroundBytes = ByteArray(width * height)
        val bytesRead = foreground.get(0, 0, foregroundBytes)
        check(bytesRead == foregroundBytes.size) {
            "LOCAL_ADAPTIVE_MASK_READ_SHORT: expected " + foregroundBytes.size +
                " bytes, got " + bytesRead
        }
        diagnostics += "局部前景提取：Adaptive Gaussian；blockSize=" + blockSize +
            "；C=11；前景像素=" + foregroundCount + "/" + totalPixels +
            "（" + (foregroundCount * 100f / totalPixels.toFloat()).formatDiagnostic(2) + "%）。"
        if (foregroundCount == 0) {
            diagnostics += "局部前景提取失败：自适应阈值没有任何前景像素。"
            return emptyList()
        }

        diagnostics += "局部几何分割：直接使用 Adaptive Gaussian 原始掩码，在原尺寸前景像素上执行连通组件、阅读方向、行列投影与真实空白段分析；不重新扫描黑白预览图。"
        return scanWholeImageForGlyphs(roiBitmap, diagnostics, foregroundBytes)
    } finally {
        sourceRoi?.takeIf { !it.isRecycled }?.recycle()
        rgba.release()
        gray.release()
        foreground.release()
    }
}

internal fun scanTargetLocalRoisForGlyphs(
    source: Bitmap,
    selectedCharacters: List<OcrCharacterRegion>,
    allOcrCharacters: List<OcrCharacterRegion>,
    diagnostics: MutableList<String>,
): TargetLocalPixelScan {
    val collectedGlyphs = ArrayList<ScannedImageGlyph>()
    val collectedLabels = LinkedHashMap<Int, OcrCharacterRegion>()
    val maxRoiPixels = 3_000_000L

    selectedCharacters.forEachIndexed { targetIndex, target ->
        val points = target.quadrilateral
        if (points.size != 4) {
            diagnostics += "局部精扫跳过目标 " + target.text + "#" + target.id +
                "：OCR 四边形不是 4 个点。"
            return@forEachIndexed
        }
        val advanceVector = if (target.isVertical) {
            Offset(points[3].x - points[0].x, points[3].y - points[0].y)
        } else {
            Offset(points[1].x - points[0].x, points[1].y - points[0].y)
        }
        val advanceLength = hypot(advanceVector.x, advanceVector.y)
        if (!advanceLength.isFinite() || advanceLength < 1f) {
            diagnostics += "局部精扫跳过目标 " + target.text + "#" + target.id +
                "：推进轴长度无效 " + advanceLength.formatDiagnostic() + "px。"
            return@forEachIndexed
        }
        val advanceAxis = Offset(advanceVector.x / advanceLength, advanceVector.y / advanceLength)
        val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
        fun along(point: Offset) = point.x * advanceAxis.x + point.y * advanceAxis.y
        fun across(point: Offset) = point.x * crossAxis.x + point.y * crossAxis.y

        val alongValues = points.map(::along)
        val crossValues = points.map(::across)
        val minAlong = alongValues.minOrNull() ?: return@forEachIndexed
        val maxAlong = alongValues.maxOrNull() ?: return@forEachIndexed
        val minCross = crossValues.minOrNull() ?: return@forEachIndexed
        val maxCross = crossValues.maxOrNull() ?: return@forEachIndexed
        val crossSpan = (maxCross - minCross).coerceAtLeast(4f)
        val alongPadding = max(120f, crossSpan * 10f)
        val crossPadding = max(18f, crossSpan * 0.85f)

        val roiCorners = listOf(
            Offset(advanceAxis.x * (minAlong - alongPadding) + crossAxis.x * (minCross - crossPadding),
                advanceAxis.y * (minAlong - alongPadding) + crossAxis.y * (minCross - crossPadding)),
            Offset(advanceAxis.x * (maxAlong + alongPadding) + crossAxis.x * (minCross - crossPadding),
                advanceAxis.y * (maxAlong + alongPadding) + crossAxis.y * (minCross - crossPadding)),
            Offset(advanceAxis.x * (maxAlong + alongPadding) + crossAxis.x * (maxCross + crossPadding),
                advanceAxis.y * (maxAlong + alongPadding) + crossAxis.y * (maxCross + crossPadding)),
            Offset(advanceAxis.x * (minAlong - alongPadding) + crossAxis.x * (maxCross + crossPadding),
                advanceAxis.y * (minAlong - alongPadding) + crossAxis.y * (maxCross + crossPadding)),
        )
        val left = kotlin.math.floor(roiCorners.minOf { it.x }).toInt().coerceIn(0, source.width - 1)
        val top = kotlin.math.floor(roiCorners.minOf { it.y }).toInt().coerceIn(0, source.height - 1)
        val right = kotlin.math.ceil(roiCorners.maxOf { it.x }).toInt().coerceIn(left + 1, source.width)
        val bottom = kotlin.math.ceil(roiCorners.maxOf { it.y }).toInt().coerceIn(top + 1, source.height)
        val roiWidth = right - left
        val roiHeight = bottom - top
        val roiPixels = roiWidth.toLong() * roiHeight
        diagnostics += "局部 ROI " + (targetIndex + 1) + "/" + selectedCharacters.size +
            "：目标 " + target.text + "#" + target.id +
            "；范围 (" + left + "," + top + ")–(" + right + "," + bottom + ")" +
            "；尺寸 " + roiWidth + "×" + roiHeight + "px；像素 " + roiPixels + "。"
        if (roiPixels !in 9..maxRoiPixels) {
            diagnostics += "局部 ROI 拒绝：像素数超出 9.." + maxRoiPixels + " 安全范围。"
            return@forEachIndexed
        }

        val localDiagnostics = mutableListOf<String>()
        val localGlyphs = try {
            scanTargetRoiWithAdaptiveGaussianMask(
                source = source,
                left = left,
                top = top,
                width = roiWidth,
                height = roiHeight,
                diagnostics = localDiagnostics,
            )
        } catch (failure: Throwable) {
            diagnostics += "局部 ROI 自适应阈值/扫描异常：" +
                failure.javaClass.name + ": " + failure.message
            diagnostics += "局部异常堆栈：\\n" + failure.stackTraceToString()
            emptyList()
        }
        diagnostics += localDiagnostics.map { "局部扫描：" + it }
        if (localGlyphs.isEmpty()) {
            diagnostics += "局部 ROI 扫描仍为 0 字格；此 ROI 的阶段统计已完整保留。"
            return@forEachIndexed
        }

        val localLabels = allOcrCharacters.filter { label ->
            if (label.quadrilateral.size != 4) return@filter false
            val anchor = centerOf(label.quadrilateral)
            anchor.x >= left && anchor.x < right && anchor.y >= top && anchor.y < bottom
        }
        if (localLabels.none { it.id == target.id }) {
            diagnostics += "局部 ROI 没有包含选中标签 " + target.text + "#" + target.id +
                "；单独保留目标锚点用于关联。"
            collectedLabels[target.id] = target
        }
        localLabels.forEach { collectedLabels[it.id] = it }

        val targetCenter = centerOf(points)
        val targetCross = across(targetCenter)
        val lineToken = (targetCross / 4f).roundToInt() * 100_000
        localGlyphs.forEach { glyph ->
            val cell = glyph.cell
            val advanceOffset = left * cell.advanceAxis.x + top * cell.advanceAxis.y
            val crossOffset = left * cell.crossAxis.x + top * cell.crossAxis.y
            val globalInkIndices = IntArray(cell.sourceInkPixelIndices.size) { index ->
                val localIndex = cell.sourceInkPixelIndices[index]
                val localY = localIndex / roiWidth
                val localX = localIndex - localY * roiWidth
                require(localX in 0 until roiWidth && localY in 0 until roiHeight) {
                    "局部像素索引越界：" + localIndex + "，ROI=" + roiWidth + "x" + roiHeight
                }
                (top + localY) * source.width + left + localX
            }
            val globalCell = cell.copy(
                cropBounds = IntRect(
                    cell.cropBounds.left + left,
                    cell.cropBounds.top + top,
                    cell.cropBounds.right + left,
                    cell.cropBounds.bottom + top,
                ),
                minAdvance = cell.minAdvance + advanceOffset,
                maxAdvance = cell.maxAdvance + advanceOffset,
                minCross = cell.minCross + crossOffset,
                maxCross = cell.maxCross + crossOffset,
                sourceInkPixelIndices = globalInkIndices,
            )
            collectedGlyphs += glyph.copy(
                cell = globalCell,
                lineId = lineToken + glyph.lineId,
                inkStart = glyph.inkStart + advanceOffset,
                inkEnd = glyph.inkEnd + advanceOffset,
            )
        }
        diagnostics += "局部 ROI 成功：像素字符格 " + localGlyphs.size +
            " 个；OCR 标签 " + localLabels.size + " 个；坐标已映射回原图。"
    }

    val uniqueGlyphs = ArrayList<ScannedImageGlyph>()
    collectedGlyphs.forEach { candidate ->
        val candidateCenter = pixelCellCenter(candidate.cell)
        val duplicateIndex = uniqueGlyphs.indexOfFirst { existing ->
            val existingCenter = pixelCellCenter(existing.cell)
            hypot(candidateCenter.x - existingCenter.x, candidateCenter.y - existingCenter.y) < 1.25f &&
                candidate.cell.isVertical == existing.cell.isVertical
        }
        if (duplicateIndex < 0) uniqueGlyphs += candidate
        else if (candidate.cell.sourceInkPixelIndices.size >
            uniqueGlyphs[duplicateIndex].cell.sourceInkPixelIndices.size
        ) uniqueGlyphs[duplicateIndex] = candidate
    }
    diagnostics += "局部精扫汇总：合并前 " + collectedGlyphs.size +
        " 个字符格；去重后 " + uniqueGlyphs.size + " 个；OCR 标签 " +
        collectedLabels.size + " 个。"
    return TargetLocalPixelScan(
        glyphs = uniqueGlyphs.sortedWith(compareBy<ScannedImageGlyph> { it.lineId }.thenBy { it.inkStart }),
        ocrCharacters = collectedLabels.values.toList(),
    )
}

internal fun scanWholeImageForGlyphs(
    source: Bitmap,
    diagnostics: MutableList<String>,
    foregroundMaskOverride: ByteArray? = null,
    pixelLabelImageOut: IntArray? = null,
    protectedComponentStatsOut: IntArray? = null,
    protectedComponentCenterOut: FloatArray? = null,
): List<ScannedImageGlyph> {
    val width = source.width
    val height = source.height
    val pixelCountLong = width.toLong() * height
    if (width < 3 || height < 3 || pixelCountLong !in 1..Int.MAX_VALUE.toLong()) {
        diagnostics += "输入图像尺寸无效：${width}×${height}px。"
        return emptyList()
    }
    val pixelCount = pixelCountLong.toInt()

    try {
        System.loadLibrary("opencv_java4")
    } catch (failure: Throwable) {
        throw IllegalStateException(
            "无法加载 OpenCV 图像分析引擎：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    }

    val rgba = Mat()
    val backgroundFine = Mat()
    val background = Mat()
    val backgroundVeryWide = Mat()
    val deltaFine = Mat()
    val deltaBroad = Mat()
    val deltaVeryWide = Mat()
    val binaryMask = Mat()
    val labels = Mat()
    val stats = Mat()
    val centroids = Mat()

    return try {
        if (foregroundMaskOverride == null) {
        Utils.bitmapToMat(source, rgba)

        // 双尺度 RGB 局部背景：细尺度捕获窄笔画，宽尺度适应渐变、阴影和不均匀纸面。
        val shortSide = min(width, height)
        var fineKernelSize = (shortSide * 0.0075f).roundToInt().coerceIn(5, 31)
        if (fineKernelSize % 2 == 0) fineKernelSize++
        var broadKernelSize = (shortSide * 0.022f).roundToInt().coerceIn(11, 81)
        if (broadKernelSize % 2 == 0) broadKernelSize++
        if (broadKernelSize <= fineKernelSize) broadKernelSize = fineKernelSize + 2
        var veryWideKernelSize = (shortSide * 0.06f).roundToInt().coerceIn(21, 255)
        if (veryWideKernelSize % 2 == 0) veryWideKernelSize++
        if (veryWideKernelSize <= broadKernelSize) veryWideKernelSize = broadKernelSize + 2
        diagnostics += "背景估计核尺寸：细尺度 ${fineKernelSize}px，宽尺度 ${broadKernelSize}px，超宽尺度 ${veryWideKernelSize}px。"

        Imgproc.GaussianBlur(
            rgba,
            backgroundFine,
            CvSize(fineKernelSize.toDouble(), fineKernelSize.toDouble()),
            0.0,
        )
        Imgproc.GaussianBlur(
            rgba,
            background,
            CvSize(broadKernelSize.toDouble(), broadKernelSize.toDouble()),
            0.0,
        )
        Imgproc.GaussianBlur(
            rgba,
            backgroundVeryWide,
            CvSize(veryWideKernelSize.toDouble(), veryWideKernelSize.toDouble()),
            0.0,
        )
        // 三种背景尺度分别保留细笔画、普通字号和超大/粗体笔画的局部 RGB 对比。
        Core.absdiff(backgroundFine, rgba, deltaFine)
        Core.absdiff(background, rgba, deltaBroad)
        Core.absdiff(backgroundVeryWide, rgba, deltaVeryWide)

        val channels = rgba.channels()
        check(channels >= 3) { "原图颜色通道不足，无法执行 RGB 像素分割" }
        val rowBytes = width * channels
        val fineRow = ByteArray(rowBytes)
        val broadRow = ByteArray(rowBytes)
        val veryWideRow = ByteArray(rowBytes)
        val sourceRow = ByteArray(rowBytes)
        // 每个原图像素保留完整 16 位 RGB 对比距离；不因节省内存而降低扫描精度。
        val contrastByPixel = ShortArray(pixelCount)
        val contrastHistogram = IntArray(443)
        for (y in 0 until height) {
            check(deltaFine.get(y, 0, fineRow) > 0)
            check(deltaBroad.get(y, 0, broadRow) > 0)
            check(deltaVeryWide.get(y, 0, veryWideRow) > 0)
            if (channels >= 4) check(rgba.get(y, 0, sourceRow) > 0)
            val rowOffset = y * width
            for (x in 0 until width) {
                val offset = x * channels
                val sourceAlpha = if (channels >= 4) {
                    sourceRow[offset + 3].toInt() and 0xFF
                } else {
                    255
                }
                if (sourceAlpha < 8) {
                    // 透明像素可能保留任意隐藏 RGB；不可见颜色不能成为前景候选。
                    contrastByPixel[rowOffset + x] = 0
                    contrastHistogram[0]++
                    continue
                }
                val fineRed = fineRow[offset].toInt() and 0xFF
                val fineGreen = fineRow[offset + 1].toInt() and 0xFF
                val fineBlue = fineRow[offset + 2].toInt() and 0xFF
                val broadRed = broadRow[offset].toInt() and 0xFF
                val broadGreen = broadRow[offset + 1].toInt() and 0xFF
                val broadBlue = broadRow[offset + 2].toInt() and 0xFF
                val veryWideRed = veryWideRow[offset].toInt() and 0xFF
                val veryWideGreen = veryWideRow[offset + 1].toInt() and 0xFF
                val veryWideBlue = veryWideRow[offset + 2].toInt() and 0xFF
                val fineDistance = sqrt(
                    (fineRed * fineRed + fineGreen * fineGreen + fineBlue * fineBlue).toFloat()
                ).roundToInt()
                val broadDistance = sqrt(
                    (broadRed * broadRed + broadGreen * broadGreen + broadBlue * broadBlue).toFloat()
                ).roundToInt()
                val veryWideDistance = sqrt(
                    (veryWideRed * veryWideRed + veryWideGreen * veryWideGreen +
                        veryWideBlue * veryWideBlue).toFloat()
                ).roundToInt()
                // 细尺度是主要前景证据；宽尺度只补偿粗笔画与渐变背景，
                // 不再直接取三尺度最大值，否则纸纹、虚线和边框会被放大成整片前景。
                val multiscaleContrast = max(
                    fineDistance,
                    max(
                        (broadDistance * 0.35f).roundToInt(),
                        (veryWideDistance * 0.15f).roundToInt(),
                    ),
                )
                val contrast = (multiscaleContrast * sourceAlpha / 255f)
                    .roundToInt()
                    .coerceIn(0, 442)
                contrastByPixel[rowOffset + x] = contrast.toShort()
                contrastHistogram[contrast]++
            }
        }

        // 全图 Otsu 提供统一基准；随后按局部图块分别估计阈值，适应不同区域的对比度。
        fun otsuThreshold(histogram: IntArray, sampleCount: Int): Int {
            if (sampleCount <= 0) return 12
            val totalWeighted = histogram.indices.sumOf { it.toLong() * histogram[it] }
            var backgroundSamples = 0L
            var backgroundWeighted = 0L
            var maximumVariance = -1.0
            var threshold = 12
            for (candidate in histogram.indices) {
                backgroundSamples += histogram[candidate]
                backgroundWeighted += candidate.toLong() * histogram[candidate]
                val foregroundSamples = sampleCount.toLong() - backgroundSamples
                if (backgroundSamples == 0L || foregroundSamples == 0L) continue
                val backgroundMean = backgroundWeighted.toDouble() / backgroundSamples
                val foregroundMean =
                    (totalWeighted - backgroundWeighted).toDouble() / foregroundSamples
                val difference = backgroundMean - foregroundMean
                val variance = backgroundSamples.toDouble() * foregroundSamples *
                    difference * difference
                if (variance > maximumVariance) {
                    maximumVariance = variance
                    threshold = candidate
                }
            }
            return threshold
        }

        val globalContrastFloor = otsuThreshold(contrastHistogram, pixelCount).coerceIn(8, 28)
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.IMAGE_ANALYSIS,
            TextReplacementStageState.PASS,
            "原图 ${width}×${height}px；RGB 通道 ${channels}；三尺度局部背景模型",
            "全局 Otsu=${globalContrastFloor}；背景细/宽/超宽核=${fineKernelSize}/${broadKernelSize}/${veryWideKernelSize}px",
        )
        val thresholdTileSize = (shortSide / 10).coerceIn(64, 256)
        val thresholdColumns = (width + thresholdTileSize - 1) / thresholdTileSize
        val thresholdRows = (height + thresholdTileSize - 1) / thresholdTileSize
        val thresholdGrid = Array(thresholdRows) { IntArray(thresholdColumns) }

        for (tileY in 0 until thresholdRows) {
            val top = tileY * thresholdTileSize
            val bottom = min(height, top + thresholdTileSize)
            for (tileX in 0 until thresholdColumns) {
                val left = tileX * thresholdTileSize
                val right = min(width, left + thresholdTileSize)
                val localHistogram = IntArray(443)
                var localCount = 0
                for (y in top until bottom) {
                    val rowOffset = y * width
                    for (x in left until right) {
                        localHistogram[contrastByPixel[rowOffset + x].toInt() and 0xFFFF]++
                        localCount++
                    }
                }
                val localThreshold = otsuThreshold(localHistogram, localCount).coerceIn(6, 30)
                // 局部数据占多数，全图基准保留稳定性；避免极端纹理让单块阈值跳变。
                thresholdGrid[tileY][tileX] =
                    (globalContrastFloor * 0.35f + localThreshold * 0.65f)
                        .roundToInt()
                        .coerceIn(6, 30)
            }
        }

        // 在阈值图块中心之间双线性插值，消除硬切块边缘造成的字符断裂。
        val localThresholdMap = ByteArray(pixelCount)
        for (y in 0 until height) {
            val gridY = ((y + 0.5f) / thresholdTileSize - 0.5f)
                .coerceIn(0f, (thresholdRows - 1).toFloat())
            val y0 = kotlin.math.floor(gridY).toInt()
            val y1 = min(thresholdRows - 1, y0 + 1)
            val fy = gridY - y0
            val rowOffset = y * width
            for (x in 0 until width) {
                val gridX = ((x + 0.5f) / thresholdTileSize - 0.5f)
                    .coerceIn(0f, (thresholdColumns - 1).toFloat())
                val x0 = kotlin.math.floor(gridX).toInt()
                val x1 = min(thresholdColumns - 1, x0 + 1)
                val fx = gridX - x0
                val topThreshold = thresholdGrid[y0][x0] * (1f - fx) +
                    thresholdGrid[y0][x1] * fx
                val bottomThreshold = thresholdGrid[y1][x0] * (1f - fx) +
                    thresholdGrid[y1][x1] * fx
                val interpolated = topThreshold * (1f - fy) + bottomThreshold * fy
                localThresholdMap[rowOffset + x] = interpolated.roundToInt().toByte()
            }
        }

        val foregroundPixels = ByteArray(pixelCount) { index ->
            val contrast = contrastByPixel[index].toInt() and 0xFFFF
            val threshold = localThresholdMap[index].toInt() and 0xFF
            if (contrast >= threshold) 0xFF.toByte() else 0
        }
        val foregroundPixelCount = foregroundPixels.count { (it.toInt() and 0xFF) > 0 }
        diagnostics += "前景分割：全局 Otsu ${globalContrastFloor}；局部网格 ${thresholdColumns}×${thresholdRows}；前景像素 ${foregroundPixelCount}/${pixelCount}（${(foregroundPixelCount * 100f / pixelCount).formatDiagnostic(2)}%）。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.FOREGROUND_EXTRACTION,
            if (foregroundPixelCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "原图 RGB 对比度与局部阈值图",
            "前景像素 ${foregroundPixelCount}/${pixelCount}",
        )

        // 生成单通道二值掩码供连通组件分析；原图与颜色对比数据不被改写。
        binaryMask.create(height, width, CvType.CV_8UC1)
        binaryMask.put(0, 0, foregroundPixels)
        } else {
            require(foregroundMaskOverride.size == pixelCount) {
                "FOREGROUND_MASK_SIZE_MISMATCH: expected " + pixelCount +
                    " bytes, got " + foregroundMaskOverride.size
            }
            val foregroundCount = foregroundMaskOverride.count {
                (it.toInt() and 0xFF) > 0
            }
            diagnostics += "前景分割：直接使用局部 Adaptive Gaussian 原始掩码；前景像素 " +
                foregroundCount + "/" + pixelCount + "（" +
                (foregroundCount * 100f / pixelCount.toFloat()).formatDiagnostic(2) + "%）；未进行二次 RGB 阈值化。"
            TextReplacementStageTrace.record(
                diagnostics,
                TextReplacementStage.IMAGE_ANALYSIS,
                TextReplacementStageState.PASS,
                "局部 ROI 原始像素；Adaptive Gaussian block/C 已在前序局部预处理完成",
                "局部灰度矩阵 ${width}×${height}px",
            )
            TextReplacementStageTrace.record(
                diagnostics,
                TextReplacementStage.FOREGROUND_EXTRACTION,
                if (foregroundCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                "Adaptive Gaussian 原始掩码",
                "前景像素 ${foregroundCount}/${pixelCount}",
            )
            binaryMask.create(height, width, CvType.CV_8UC1)
            binaryMask.put(0, 0, foregroundMaskOverride)
        }
        deltaFine.release()
        deltaBroad.release()
        deltaVeryWide.release()
        backgroundFine.release()
        background.release()
        backgroundVeryWide.release()
        Imgproc.connectedComponentsWithStats(
            binaryMask,
            labels,
            stats,
            centroids,
            8,
            CvType.CV_32S,
        )
        val labelCount = stats.rows()
        diagnostics += "连通组件：${(labelCount - 1).coerceAtLeast(0)} 个前景组件。"
        if (labelCount <= 1) return emptyList()

        val components = ArrayList<PixelTextComponent>(labelCount - 1)
        // connectedComponentsWithStats 的统计矩阵是 CV_32S，必须用 IntArray 读取。
        val statValues = IntArray(5)
        var unreadableStatsRows = 0
        var invalidStatsRows = 0
        var excludedGlobalBackgroundComponents = 0
        var fallbackComponentCenters = 0
        var unreadableCentroidRows = 0
        for (label in 1 until labelCount) {
            if (stats.get(label, 0, statValues) <= 0) {
                unreadableStatsRows++
                continue
            }
            val left = statValues[Imgproc.CC_STAT_LEFT]
            val top = statValues[Imgproc.CC_STAT_TOP]
            val componentWidth = statValues[Imgproc.CC_STAT_WIDTH]
            val componentHeight = statValues[Imgproc.CC_STAT_HEIGHT]
            val area = statValues[Imgproc.CC_STAT_AREA]
            if (componentWidth <= 0 || componentHeight <= 0 || area <= 0) {
                invalidStatsRows++
                continue
            }

            // 该稀疏整幅背景/页面边框保护只适用于全图扫描。
            // 局部 ROI 已经是围绕目标截取的有效搜索区域，不能再把覆盖 ROI 的真实文字行当背景删掉。
            val componentDensity = area.toFloat() /
                (componentWidth.toLong() * componentHeight).coerceAtLeast(1L)
            val coversWholeImage =
                componentWidth >= (width * 0.90f) &&
                componentHeight >= (height * 0.90f) &&
                componentDensity < 0.12f
            if (coversWholeImage && foregroundMaskOverride == null) {
                excludedGlobalBackgroundComponents++
                continue
            }

            // centroids 是 CV_64FC1 的 N×2 矩阵。无数组参数的 get(row, col)
            // 只会按单通道返回一个 Double，不能同时取得 X/Y；这里明确读取同一行两个值。
            val centerCoordinates = DoubleArray(2)
            val centerValuesRead = centroids.get(label, 0, centerCoordinates)
            val centerX = centerCoordinates.getOrNull(0)
                ?.takeIf { centerValuesRead >= 2 && it.isFinite() }
                ?.toFloat()
            val centerY = centerCoordinates.getOrNull(1)
                ?.takeIf { centerValuesRead >= 2 && it.isFinite() }
                ?.toFloat()
            val componentCenterX: Float
            val componentCenterY: Float
            if (centerX != null && centerY != null) {
                componentCenterX = centerX
                componentCenterY = centerY
            } else {
                fallbackComponentCenters++
                if (centerValuesRead < 2) unreadableCentroidRows++
                componentCenterX = left + componentWidth * 0.5f
                componentCenterY = top + componentHeight * 0.5f
            }
            components += PixelTextComponent(
                label = label,
                left = left,
                top = top,
                width = componentWidth,
                height = componentHeight,
                area = area,
                centerX = componentCenterX,
                centerY = componentCenterY,
                minCross = 0f,
                maxCross = 0f,
            )
        }
        diagnostics += "组件元数据：有效 ${components.size}；统计读取失败 ${unreadableStatsRows}；统计值无效 ${invalidStatsRows}；质心坐标读取失败 ${unreadableCentroidRows}；全图背景组件排除 ${excludedGlobalBackgroundComponents}；包围盒中心回退 ${fallbackComponentCenters}。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CONNECTED_COMPONENTS,
            if (components.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "二值前景掩码；连通性=8 邻域",
            "有效组件 ${components.size}；标签组件 ${(labelCount - 1).coerceAtLeast(0)}",
            "统计读取失败=${unreadableStatsRows}；无效统计=${invalidStatsRows}；质心读取失败=${unreadableCentroidRows}；全图背景排除=${excludedGlobalBackgroundComponents}；质心回退=${fallbackComponentCenters}",
        )
        if (components.isEmpty()) {
            diagnostics += if (foregroundMaskOverride != null) {
                "局部掩码已有前景连通标签，但组件统计均无效；保留组件元数据计数用于诊断。"
            } else {
                "全图背景/透明像素过滤后没有可用前景组件。"
            }
            return emptyList()
        }

        // 方向候选只使用有一定面积的主体组件；小数点、标点仍保留在 components，
        // 但不让单像素噪点参与方向估计。
        val initialDirectionComponents = components.filter {
            it.area >= 2 && max(it.width, it.height) >= 2
        }
        val bodyScaleSamples = initialDirectionComponents
            .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
            .map { max(it.width, it.height).toFloat() }
        val componentScale = median(
            bodyScaleSamples.ifEmpty {
                initialDirectionComponents.map { max(it.width, it.height).toFloat() }
            },
            6f,
        ).coerceAtLeast(2f)

        // 长度远超主体字号、厚度又极小的连通组件更像分隔线/边框，而非字符笔画。
        // 仅排除极端长细装饰线；大字号字符、宽字形和粘连文字仍保留。
        val decorativeLineLabels = initialDirectionComponents
            .filter { component ->
                val major = max(component.width, component.height).toFloat()
                val minor = min(component.width, component.height).toFloat()
                val aspectRatio = major / minor.coerceAtLeast(1f)
                major >= max(componentScale * 8f, width * 0.24f) &&
                    minor <= max(3f, componentScale * 1.05f) &&
                    aspectRatio >= 12f
            }
            .mapTo(mutableSetOf()) { it.label }
        val textComponents = components.filter { it.label !in decorativeLineLabels }
        val directionComponents = initialDirectionComponents.filter {
            it.label !in decorativeLineLabels
        }
        diagnostics += "组件筛选：主体组件 ${initialDirectionComponents.size}；装饰线/边框排除 ${decorativeLineLabels.size}；方向估计组件 ${directionComponents.size}。"

        // 允许任意倾斜角度，而不是只在“横向 ±38° / 纵向 ±38°”之间二选一。
        // 同时把两张相互独立的文字方向分开处理，例如横排正文旁边的竖排注释。
        data class NeighborPair(
            val firstLabel: Int,
            val secondLabel: Int,
            val angleDegrees: Float,
            val scale: Float,
        )
        val pairByLabels = LinkedHashMap<Long, NeighborPair>()

        fun addDirectionPair(first: PixelTextComponent, second: PixelTextComponent) {
            if (first.label == second.label) return
            val firstScale = max(first.width, first.height).toFloat().coerceAtLeast(2f)
            val secondScale = max(second.width, second.height).toFloat().coerceAtLeast(2f)
            val sizeRatio = max(firstScale, secondScale) / min(firstScale, secondScale)
            if (sizeRatio > 3.5f) return

            val pairScale = sqrt(firstScale * secondScale).coerceAtLeast(2f)
            val dx = second.centerX - first.centerX
            val dy = second.centerY - first.centerY
            val distance = hypot(dx, dy)
            if (distance < pairScale * 0.45f || distance > pairScale * 4.5f) return

            // 文字行方向按 180° 轴向归一化，正反方向视为同一方向。
            val rawAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            val angle = ((rawAngle % 180f) + 180f) % 180f
            val lowLabel = min(first.label, second.label)
            val highLabel = max(first.label, second.label)
            val key = (lowLabel.toLong() shl 32) or (highLabel.toLong() and 0xFFFFFFFFL)
            pairByLabels.putIfAbsent(
                key,
                NeighborPair(lowLabel, highLabel, angle, pairScale),
            )
        }

        // 从横向、纵向两个空间排序中收集局部邻居，再用标签对去重。
        // 不用固定的全局距离门槛，以免不同字号互相挤掉邻接关系。
        val byX = directionComponents.sortedWith(compareBy<PixelTextComponent> { it.centerX }
            .thenBy { it.centerY })
        for (i in byX.indices) {
            val first = byX[i]
            for (j in i + 1 until min(byX.size, i + 25)) {
                addDirectionPair(first, byX[j])
            }
        }
        val byY = directionComponents.sortedWith(compareBy<PixelTextComponent> { it.centerY }
            .thenBy { it.centerX })
        for (i in byY.indices) {
            val first = byY[i]
            for (j in i + 1 until min(byY.size, i + 25)) {
                addDirectionPair(first, byY[j])
            }
        }
        val directionPairs = pairByLabels.values.toList()

        fun axialAngleDistance(first: Float, second: Float): Float {
            val difference = abs(first - second) % 180f
            return min(difference, 180f - difference)
        }

        data class DirectionMode(
            val components: List<PixelTextComponent>,
            val advanceAxis: Offset,
            val isVertical: Boolean,
        )

        // 用 5° 方向直方图找峰值，再对峰值附近的实际邻接角取轴向平均。
        // 方向峰至少需要 4 条邻接证据；低票数纹理方向不会单独形成文字行。
        val directionHistogram = IntArray(36)
        directionPairs.forEach { pair ->
            val bin = (pair.angleDegrees / 5f).roundToInt().coerceIn(0, 35)
            directionHistogram[bin]++
        }

        fun directionPeakScore(bin: Int): Int {
            var score = 0
            for (offset in -1..1) {
                score += directionHistogram[(bin + offset + 36) % 36]
            }
            return score
        }

        fun directionAxis(angleDegrees: Float): Offset {
            val normalized = if (angleDegrees > 90f) angleDegrees - 180f else angleDegrees
            val radians = Math.toRadians(normalized.toDouble())
            return Offset(cos(radians).toFloat(), sin(radians).toFloat())
        }

        val selectedDirectionAngles = mutableListOf<Float>()
        for (attempt in 0 until 3) {
            val peak = (0 until 36)
                .filter { bin ->
                    selectedDirectionAngles.all { selected ->
                        axialAngleDistance(bin * 5f, selected) >= 25f
                    }
                }
                .maxByOrNull(::directionPeakScore)
                ?: break
            val peakCenter = peak * 5f
            val inliers = directionPairs.filter {
                axialAngleDistance(it.angleDegrees, peakCenter) <= 12f
            }
            val minimumSupport = if (selectedDirectionAngles.isEmpty()) {
                4
            } else {
                max(4, (directionPairs.count {
                    axialAngleDistance(it.angleDegrees, selectedDirectionAngles.first()) <= 12f
                } * 0.60f).roundToInt())
            }
            if (inliers.size < minimumSupport) break

            // 轴向角平均使用双角度，避免 1° 与 179° 被错误平均成 90°。
            val doubleAngles = inliers.map {
                Math.toRadians(it.angleDegrees.toDouble() * 2.0)
            }
            val meanCos = doubleAngles.map(::cos).average()
            val meanSin = doubleAngles.map(::sin).average()
            val angle = (
                Math.toDegrees(atan2(meanSin, meanCos)) * 0.5
            ).let { value -> if (value < 0.0) (value + 180.0).toFloat() else value.toFloat() }

            if (selectedDirectionAngles.none { axialAngleDistance(it, angle) < 25f }) {
                selectedDirectionAngles += angle
            } else {
                break
            }
        }

        // 没有足够邻接证据时，不猜方向，按水平默认轴继续扫描；之后仍要求 OCR 标签
        // 能唯一落到像素字符格，否则停止替换，不会回退使用 OCR 框画字符。
        if (selectedDirectionAngles.isEmpty()) selectedDirectionAngles += 0f

        val supportsByLabel = Array(directionComponents.size) { IntArray(selectedDirectionAngles.size) }
        val directionComponentIndex = directionComponents.withIndex().associate { it.value.label to it.index }
        directionPairs.forEach { pair ->
            selectedDirectionAngles.forEachIndexed { modeIndex, angle ->
                if (axialAngleDistance(pair.angleDegrees, angle) <= 12f) {
                    directionComponentIndex[pair.firstLabel]?.let { supportsByLabel[it][modeIndex]++ }
                    directionComponentIndex[pair.secondLabel]?.let { supportsByLabel[it][modeIndex]++ }
                }
            }
        }

        val modeComponentLists = Array(selectedDirectionAngles.size) { mutableListOf<PixelTextComponent>() }
        val undecidedComponents = mutableListOf<PixelTextComponent>()
        directionComponents.forEachIndexed { index, component ->
            val scores = supportsByLabel[index]
            val highest = scores.maxOrNull() ?: 0
            val bestModes = scores.indices.filter { scores[it] == highest && highest > 0 }
            if (bestModes.size == 1) {
                modeComponentLists[bestModes.single()] += component
            } else {
                undecidedComponents += component
            }
        }

        // 标点/小数点等没有方向邻居的组件，按像素距离并入最近的已确认文字方向。
        undecidedComponents.forEach { component ->
            val nearestMode = modeComponentLists.indices.mapNotNull { modeIndex ->
                val peers = modeComponentLists[modeIndex]
                val nearest = peers.minOfOrNull { peer ->
                    hypot(peer.centerX - component.centerX, peer.centerY - component.centerY)
                } ?: return@mapNotNull null
                modeIndex to nearest
            }.minByOrNull { it.second }
            if (nearestMode != null && nearestMode.second <= componentScale * 5f) {
                modeComponentLists[nearestMode.first] += component
            } else {
                val fallback = selectedDirectionAngles.indices.maxByOrNull { modeIndex ->
                    modeComponentLists[modeIndex].size
                } ?: 0
                modeComponentLists[fallback] += component
            }
        }

        // 极小组件（例如单像素点）不能参加方向投票，但若紧邻真实文字，
        // 仍可能是低分辨率小数点或标点；只在近邻范围内保留，远处孤立噪点丢弃。
        val directionalLabels = directionComponentIndex.keys
        textComponents.filter {
            it.label !in directionalLabels && it.label !in decorativeLineLabels
        }.forEach { component ->
            val nearestMode = modeComponentLists.indices.mapNotNull { modeIndex ->
                val nearest = modeComponentLists[modeIndex].minOfOrNull { peer ->
                    hypot(peer.centerX - component.centerX, peer.centerY - component.centerY)
                } ?: return@mapNotNull null
                modeIndex to nearest
            }.minByOrNull { it.second }
            if (nearestMode != null &&
                nearestMode.second <= max(4f, componentScale * 2.5f)
            ) {
                modeComponentLists[nearestMode.first] += component
            }
        }

        diagnostics += "方向主峰：${selectedDirectionAngles.joinToString { "${it.formatDiagnostic(1)}°" }.ifBlank { "无（水平保守回退）" }}。"

        // 方向相邻关系可能来自表格列对齐，不代表真实竖排文字。
        // 用每个连通字形包围框在候选 advance/cross 轴上的延展比例作独立校验。
        fun modeGlyphElongation(component: PixelTextComponent, axis: Offset): Float {
            val cross = Offset(-axis.y, axis.x)
            val corners = arrayOf(
                Offset(component.left.toFloat(), component.top.toFloat()),
                Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                Offset(
                    (component.left + component.width).toFloat(),
                    (component.top + component.height).toFloat(),
                ),
                Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
            )
            val advanceSpan = corners.maxOf { it.x * axis.x + it.y * axis.y } -
                corners.minOf { it.x * axis.x + it.y * axis.y }
            val crossSpan = corners.maxOf { it.x * cross.x + it.y * cross.y } -
                corners.minOf { it.x * cross.x + it.y * cross.y }
            return advanceSpan / crossSpan.coerceAtLeast(1f)
        }

        val modeElongation = selectedDirectionAngles.mapIndexed { index, angle ->
            val axis = directionAxis(angle)
            val samples = modeComponentLists[index]
                .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                .map { modeGlyphElongation(it, axis) }
                .filter { it.isFinite() && it > 0f }
            median(samples, 0f)
        }
        val minimumModeElongation = 0.85f
        val geometricallyValidModes = selectedDirectionAngles.indices.filter { index ->
            modeComponentLists[index].size >= 2 &&
                modeElongation[index] >= minimumModeElongation
        }
        val primaryValidMode = geometricallyValidModes.maxByOrNull { index ->
            modeComponentLists[index].size * modeElongation[index]
        } ?: selectedDirectionAngles.indices.maxByOrNull { modeIndex ->
            modeComponentLists[modeIndex].size
        } ?: 0
        val rejectedModeComponents = selectedDirectionAngles.indices
            .filter { it !in geometricallyValidModes || modeComponentLists[it].size < 2 }
            .flatMap { modeComponentLists[it] }
        val acceptedModeIndices = geometricallyValidModes.ifEmpty { listOf(primaryValidMode) }
        val effectiveModeLists = acceptedModeIndices.map { modeComponentLists[it].toMutableList() }
        val primaryAcceptedIndex = acceptedModeIndices.indexOf(primaryValidMode)
            .takeIf { it >= 0 } ?: 0
        effectiveModeLists[primaryAcceptedIndex].addAll(
            rejectedModeComponents.filter { rejected ->
                effectiveModeLists.none { accepted -> accepted.any { it.label == rejected.label } }
            },
        )
        diagnostics += "方向几何复核：候选 ${selectedDirectionAngles.mapIndexed { i, angle -> "${angle.formatDiagnostic(1)}°=${modeComponentLists[i].size} 组件、形状延展比 ${modeElongation[i].formatDiagnostic(2)}" }.joinToString("；")}；保留 ${acceptedModeIndices.size} 个真实阅读方向；将 ${rejectedModeComponents.size} 个列对齐/弱方向组件合并回主方向。"

        val orientationModes = acceptedModeIndices.mapIndexed { acceptedIndex, modeIndex ->
            val angle = selectedDirectionAngles[modeIndex]
            val axis = directionAxis(angle)
            DirectionMode(
                components = effectiveModeLists[acceptedIndex],
                advanceAxis = axis,
                isVertical = abs(axis.y) > abs(axis.x),
            )
        }.ifEmpty {
            val axis = directionAxis(selectedDirectionAngles[primaryValidMode])
            listOf(
                DirectionMode(
                    components = (modeComponentLists[primaryValidMode] + rejectedModeComponents)
                        .distinctBy { it.label },
                    advanceAxis = axis,
                    isVertical = abs(axis.y) > abs(axis.x),
                )
            )
        }

        // 每个方向独立建立行/列带，允许一张图片同时包含横排和竖排文字。
        data class PixelLineDraft(
            val components: MutableList<PixelTextComponent>,
            var minCross: Float,
            var maxCross: Float,
            var anchorCross: Float,
            var advanceAxis: Offset,
            var crossAxis: Offset,
            var isVertical: Boolean,
        )
        val lineDrafts = ArrayList<PixelLineDraft>()
        var baselineEdgeFitCount = 0
        var correctedBaselineLineCount = 0
        var maxBaselineEdgeCorrectionDegrees = 0f
        val baselineEdgeFitExamples = ArrayList<String>(8)

        fun appendDirectionLines(mode: DirectionMode) {
            val advanceAxis = mode.advanceAxis
            val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
            fun across(x: Float, y: Float): Float = x * crossAxis.x + y * crossAxis.y

            fun componentCrossBounds(component: PixelTextComponent): Pair<Float, Float> {
                val corners = arrayOf(
                    Offset(component.left.toFloat(), component.top.toFloat()),
                    Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                    Offset(
                        (component.left + component.width).toFloat(),
                        (component.top + component.height).toFloat(),
                    ),
                    Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
                )
                return corners.minOf { across(it.x, it.y) } to
                    corners.maxOf { across(it.x, it.y) }
            }

            val projectedComponents = mode.components.map { component ->
                val bounds = componentCrossBounds(component)
                component.copy(minCross = bounds.first, maxCross = bounds.second)
            }.sortedBy { it.minCross }

            val bodyCrossSpans = projectedComponents
                .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                .map { (it.maxCross - it.minCross).coerceAtLeast(1f) }
            // 背景碎点数量可能远超文字组件；行宽度以主体笔画统计，避免噪点把行间合并距离压成 1–2px。
            val typicalCrossSpan = median(
                bodyCrossSpans.ifEmpty {
                    projectedComponents.map { (it.maxCross - it.minCross).coerceAtLeast(1f) }
                },
                componentScale,
            ).coerceAtLeast(2f)
            // 先用主体笔画建立所有稳定行带，再把小标点分配给最近且沿文字轴对齐的行。
            // 两阶段处理避免第二行主体尚未出现时，小数点提前被吸收到上一行。
            val typicalBodyArea = median(
                projectedComponents
                    .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                    .map { it.area.toFloat() },
                8f,
            ).coerceAtLeast(4f)
            val bodyAreaFloor = max(6f, typicalBodyArea * 0.12f)
            val bodyCrossFloor = max(2f, typicalCrossSpan * 0.45f)
            val bodyComponents = projectedComponents.filter { component ->
                val crossSpan = (component.maxCross - component.minCross).coerceAtLeast(1f)
                crossSpan >= bodyCrossFloor || component.area >= bodyAreaFloor
            }
            val markComponents = projectedComponents.filter { it !in bodyComponents }

            // 横排字符以真实墨迹下边缘作为行锚点；竖排字符以横截中心作为列锚点。
            // 不使用不断扩张的 min/max 区间做匹配，避免相邻行通过重叠框逐步串成一行。
            fun componentLineAnchor(component: PixelTextComponent, vertical: Boolean): Float =
                if (vertical) {
                    (component.minCross + component.maxCross) * 0.5f
                } else {
                    component.maxCross
                }

            val bodyJoinGap = max(3f, typicalCrossSpan * 0.45f)
            val markJoinGap = max(4f, typicalCrossSpan * 0.70f)
            val modeLines = ArrayList<PixelLineDraft>()

            // 第一阶段：主体组件按固定基线/列锚点聚合；新增组件只微调中位锚点，
            // 不会因行框向外扩张而吸收下一行。
            for (component in bodyComponents) {
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val match = modeLines
                    .filter { line ->
                        abs(componentAnchor - line.anchorCross) <= bodyJoinGap
                    }
                    .minByOrNull { line ->
                        abs(componentAnchor - line.anchorCross)
                    }

                if (match == null) {
                    val line = PixelLineDraft(
                        components = mutableListOf(component),
                        minCross = component.minCross,
                        maxCross = component.maxCross,
                        anchorCross = componentAnchor,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        isVertical = mode.isVertical,
                    )
                    modeLines += line
                } else {
                    match.components += component
                    match.minCross = min(match.minCross, component.minCross)
                    match.maxCross = max(match.maxCross, component.maxCross)
                    match.anchorCross = median(
                        match.components.map {
                            componentLineAnchor(it, match.isVertical)
                        },
                        componentAnchor,
                    )
                }
            }

            // 第二阶段：所有主体行已存在，小点画可以在相邻行之间选择真正最近的一行。
            val unattachedMarks = ArrayList<PixelTextComponent>()
            val alignmentLimit = max(4f, typicalCrossSpan * 0.80f)
            markComponents.forEach { component ->
                val componentAlong = component.centerX * advanceAxis.x +
                    component.centerY * advanceAxis.y
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val lineMatch = modeLines.mapNotNull { line ->
                    val anchorDistance = abs(componentAnchor - line.anchorCross)
                    if (anchorDistance > markJoinGap) return@mapNotNull null

                    val nearestAlong = line.components.minOfOrNull { peer ->
                        val peerAlong = peer.centerX * advanceAxis.x +
                            peer.centerY * advanceAxis.y
                        abs(componentAlong - peerAlong)
                    } ?: return@mapNotNull null
                    if (nearestAlong > alignmentLimit) return@mapNotNull null

                    val score = anchorDistance / markJoinGap +
                        nearestAlong / alignmentLimit * 0.25f
                    line to score
                }.minByOrNull { it.second }?.first

                if (lineMatch != null) {
                    lineMatch.components += component
                    lineMatch.minCross = min(lineMatch.minCross, component.minCross)
                    lineMatch.maxCross = max(lineMatch.maxCross, component.maxCross)
                    lineMatch.anchorCross = median(
                        lineMatch.components.map {
                            componentLineAnchor(it, lineMatch.isVertical)
                        },
                        lineMatch.anchorCross,
                    )
                } else {
                    unattachedMarks += component
                }
            }

            // 没有可依附主体行的相邻小点画仍可互相组成一行（例如冒号上下两点）；
            // 远离文字的孤立小噪点保留在独立候选行，不强行并入最大文字行。
            val markOnlyLines = ArrayList<PixelLineDraft>()
            unattachedMarks.sortedBy {
                componentLineAnchor(it, mode.isVertical)
            }.forEach { component ->
                val componentAlong = component.centerX * advanceAxis.x +
                    component.centerY * advanceAxis.y
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val match = markOnlyLines
                    .filter { line ->
                        val anchorDistance = abs(componentAnchor - line.anchorCross)
                        val nearestAlong = line.components.minOfOrNull { peer ->
                            val peerAlong = peer.centerX * advanceAxis.x +
                                peer.centerY * advanceAxis.y
                            abs(componentAlong - peerAlong)
                        } ?: Float.POSITIVE_INFINITY
                        anchorDistance <= markJoinGap && nearestAlong <= alignmentLimit
                    }
                    .minByOrNull { line ->
                        abs(componentAnchor - line.anchorCross)
                    }

                if (match == null) {
                    val line = PixelLineDraft(
                        components = mutableListOf(component),
                        minCross = component.minCross,
                        maxCross = component.maxCross,
                        anchorCross = componentAnchor,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        isVertical = mode.isVertical,
                    )
                    markOnlyLines += line
                } else {
                    match.components += component
                    match.minCross = min(match.minCross, component.minCross)
                    match.maxCross = max(match.maxCross, component.maxCross)
                    match.anchorCross = median(
                        match.components.map {
                            componentLineAnchor(it, match.isVertical)
                        },
                        match.anchorCross,
                    )
                }
            }
            lineDrafts += markOnlyLines

            // 不同文字行可能有轻微透视或拍摄倾斜差异；每条行带再用主体组件中心 PCA
            // 做一次初始局部方向拟合。之后另用同行字符下边缘稳健校正，避免字形墨迹重心偏移方向。
            modeLines.forEachIndexed { lineIndex, line ->
                val bodyComponents = line.components.filter {
                    it.area >= 3 && max(it.width, it.height) >= 3
                }
                val fittedComponents = if (bodyComponents.size >= 3) {
                    bodyComponents
                } else {
                    line.components
                }
                val centers = fittedComponents.map {
                    Offset(it.centerX, it.centerY)
                }
                if (centers.size >= 3) {
                    val meanX = centers.map { it.x }.average().toFloat()
                    val meanY = centers.map { it.y }.average().toFloat()
                    var covarianceXX = 0f
                    var covarianceYY = 0f
                    var covarianceXY = 0f
                    centers.forEach { point ->
                        val dx = point.x - meanX
                        val dy = point.y - meanY
                        covarianceXX += dx * dx
                        covarianceYY += dy * dy
                        covarianceXY += dx * dy
                    }
                    val eigenDifference = hypot(
                        covarianceXX - covarianceYY,
                        2f * covarianceXY,
                    )
                    val majorVariance = (covarianceXX + covarianceYY + eigenDifference) * 0.5f
                    val minorVariance = (covarianceXX + covarianceYY - eigenDifference) * 0.5f
                    if (majorVariance > max(1f, minorVariance) * 1.35f) {
                        val angle = 0.5 * atan2(
                            (2f * covarianceXY).toDouble(),
                            (covarianceXX - covarianceYY).toDouble(),
                        )
                        var fittedAxis = Offset(cos(angle).toFloat(), sin(angle).toFloat())
                        if (fittedAxis.x * advanceAxis.x + fittedAxis.y * advanceAxis.y < 0f) {
                            fittedAxis = Offset(-fittedAxis.x, -fittedAxis.y)
                        }
                        val alignment = (
                            fittedAxis.x * advanceAxis.x + fittedAxis.y * advanceAxis.y
                        ).coerceIn(-1f, 1f)
                        val deviation = Math.toDegrees(kotlin.math.acos(alignment.toDouble()))
                        if (deviation <= 15.0) {
                            line.advanceAxis = fittedAxis
                            line.crossAxis = Offset(-fittedAxis.y, fittedAxis.x)
                            line.isVertical = abs(fittedAxis.y) > abs(fittedAxis.x)

                            var refinedMinCross = Float.POSITIVE_INFINITY
                            var refinedMaxCross = Float.NEGATIVE_INFINITY
                            line.components.indices.forEach { index ->
                                val component = line.components[index]
                                val corners = arrayOf(
                                    Offset(component.left.toFloat(), component.top.toFloat()),
                                    Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                                    Offset(
                                        (component.left + component.width).toFloat(),
                                        (component.top + component.height).toFloat(),
                                    ),
                                    Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
                                )
                                val minimum = corners.minOf {
                                    it.x * line.crossAxis.x + it.y * line.crossAxis.y
                                }
                                val maximum = corners.maxOf {
                                    it.x * line.crossAxis.x + it.y * line.crossAxis.y
                                }
                                line.components[index] = component.copy(
                                    minCross = minimum,
                                    maxCross = maximum,
                                )
                                refinedMinCross = min(refinedMinCross, minimum)
                                refinedMaxCross = max(refinedMaxCross, maximum)
                            }
                            line.minCross = refinedMinCross
                            line.maxCross = refinedMaxCross
                            line.anchorCross = median(
                                line.components.map { component ->
                                    if (line.isVertical) {
                                        (component.minCross + component.maxCross) * 0.5f
                                    } else {
                                        component.maxCross
                                    }
                                },
                                line.anchorCross,
                            )
                        }
                    }
                }
            // 使用同一行主体字符的真实下边缘估计基线方向。
            // 字形墨迹中心会因 1/2/3/6 等形状不同而上下偏移，直接做中心 PCA 会把形状差异误当成行倾斜。
            // 横排取包围盒下边缘中心；竖排取包围盒横截中心。只有足够样本且拟合残差低时才校正。
            val baselineBodyComponents = line.components.filter {
                it.area >= 4 && max(it.width, it.height) >= 3
            }
            val baselineCrossSpans = baselineBodyComponents.map {
                if (line.isVertical) it.width.toFloat() else it.height.toFloat()
            }
            val typicalBaselineCrossSpan = median(baselineCrossSpans, 0f)
            val stableBaselineComponents = baselineBodyComponents.filter { component ->
                val span = if (line.isVertical) component.width.toFloat()
                    else component.height.toFloat()
                typicalBaselineCrossSpan > 0f &&
                    span >= typicalBaselineCrossSpan * 0.55f &&
                    span <= typicalBaselineCrossSpan * 1.45f
            }
            if (stableBaselineComponents.size >= 6) {
                val fitAxis = line.advanceAxis
                val fitCross = line.crossAxis
                val baselineSamples = stableBaselineComponents.map { component ->
                    val corners = arrayOf(
                        Offset(component.left.toFloat(), component.top.toFloat()),
                        Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                        Offset(
                            (component.left + component.width).toFloat(),
                            (component.top + component.height).toFloat(),
                        ),
                        Offset(
                            component.left.toFloat(),
                            (component.top + component.height).toFloat(),
                        ),
                    )
                    val crossValues = corners.map {
                        it.x * fitCross.x + it.y * fitCross.y
                    }
                    val minCross = crossValues.minOrNull() ?: 0f
                    val maxCross = crossValues.maxOrNull() ?: 0f
                    // maxCross 含有包围盒沿 cross 轴的宽度投影；减掉半个横向宽度后，
                    // 得到包围盒下边缘（横排）或中心（竖排）的投影。
                    val baselineAnchor = if (line.isVertical) {
                        (minCross + maxCross) * 0.5f
                    } else {
                        maxCross - abs(fitCross.x) * component.width * 0.5f
                    }
                    val centerX = component.left + component.width * 0.5f
                    val centerY = component.top + component.height * 0.5f
                    val along = centerX * fitAxis.x + centerY * fitAxis.y
                    along to baselineAnchor
                }
                val minimumPairDistance = max(4f, typicalBaselineCrossSpan * 0.5f)
                val baselineSlopes = ArrayList<Float>()
                for (firstIndex in baselineSamples.indices) {
                    val first = baselineSamples[firstIndex]
                    for (secondIndex in firstIndex + 1 until baselineSamples.size) {
                        val second = baselineSamples[secondIndex]
                        val alongDelta = second.first - first.first
                        if (abs(alongDelta) < minimumPairDistance) continue
                        val slope = (second.second - first.second) / alongDelta
                        if (slope.isFinite() && abs(slope) <= 0.25f) {
                            baselineSlopes += slope
                        }
                    }
                }
                val minimumSlopeVotes = stableBaselineComponents.size * 2
                if (baselineSlopes.size >= minimumSlopeVotes) {
                    val medianSlope = median(baselineSlopes, 0f)
                    val correctionRadians = kotlin.math.atan(medianSlope.toDouble())
                    val correctionDegrees = Math.toDegrees(correctionRadians).toFloat()
                    val alongValues = baselineSamples.map { it.first }
                    val alongSpan = (alongValues.maxOrNull() ?: 0f) -
                        (alongValues.minOrNull() ?: 0f)
                    val intercept = median(
                        baselineSamples.map { it.second - medianSlope * it.first },
                        0f,
                    )
                    val residuals = baselineSamples.map { sample ->
                        abs(sample.second - (medianSlope * sample.first + intercept))
                    }
                    val medianResidual = median(residuals, Float.POSITIVE_INFINITY)
                    val maximumResidual = residuals.maxOrNull() ?: Float.POSITIVE_INFINITY
                    val fitAccepted = alongSpan >= typicalBaselineCrossSpan * 3f &&
                        correctionDegrees.isFinite() &&
                        abs(correctionDegrees) <= 2f &&
                        medianResidual <= max(0.75f, typicalBaselineCrossSpan * 0.045f) &&
                        maximumResidual <= max(4f, typicalBaselineCrossSpan * 0.16f)
                    if (fitAccepted) {
                        baselineEdgeFitCount++
                        val oldAngle = atan2(
                            line.advanceAxis.y.toDouble(),
                            line.advanceAxis.x.toDouble(),
                        )
                        val refinedAngle = oldAngle + correctionRadians
                        var refinedAxis = Offset(
                            cos(refinedAngle).toFloat(),
                            sin(refinedAngle).toFloat(),
                        )
                        if (
                            refinedAxis.x * line.advanceAxis.x +
                                refinedAxis.y * line.advanceAxis.y < 0f
                        ) {
                            refinedAxis = Offset(-refinedAxis.x, -refinedAxis.y)
                        }
                        if (abs(correctionDegrees) >= 0.025f) {
                            correctedBaselineLineCount++
                            maxBaselineEdgeCorrectionDegrees = max(
                                maxBaselineEdgeCorrectionDegrees,
                                abs(correctionDegrees),
                            )
                            if (baselineEdgeFitExamples.size < 8) {
                                val newAngleDegrees = Math.toDegrees(
                                    atan2(refinedAxis.y.toDouble(), refinedAxis.x.toDouble()),
                                ).toFloat()
                                baselineEdgeFitExamples +=
                                    "行带 ${lineIndex + 1}：${line.components.size} 个组件，" +
                                        "${Math.toDegrees(oldAngle)}°→${newAngleDegrees}°，残差 ${medianResidual}px"
                            }
                        }
                        line.advanceAxis = refinedAxis
                        line.crossAxis = Offset(-refinedAxis.y, refinedAxis.x)
                        line.isVertical = abs(refinedAxis.y) > abs(refinedAxis.x)

                        var refinedMinCross = Float.POSITIVE_INFINITY
                        var refinedMaxCross = Float.NEGATIVE_INFINITY
                        line.components.indices.forEach { componentIndex ->
                            val component = line.components[componentIndex]
                            val corners = arrayOf(
                                Offset(component.left.toFloat(), component.top.toFloat()),
                                Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                                Offset(
                                    (component.left + component.width).toFloat(),
                                    (component.top + component.height).toFloat(),
                                ),
                                Offset(
                                    component.left.toFloat(),
                                    (component.top + component.height).toFloat(),
                                ),
                            )
                            val crossValues = corners.map {
                                it.x * line.crossAxis.x + it.y * line.crossAxis.y
                            }
                            val minimum = crossValues.minOrNull() ?: 0f
                            val maximum = crossValues.maxOrNull() ?: 0f
                            line.components[componentIndex] = component.copy(
                                minCross = minimum,
                                maxCross = maximum,
                            )
                            refinedMinCross = min(refinedMinCross, minimum)
                            refinedMaxCross = max(refinedMaxCross, maximum)
                        }
                        line.minCross = refinedMinCross
                        line.maxCross = refinedMaxCross
                        line.anchorCross = median(
                            line.components.map { component ->
                                if (line.isVertical) {
                                    (component.minCross + component.maxCross) * 0.5f
                                } else {
                                    component.maxCross -
                                        abs(line.crossAxis.x) * component.width * 0.5f
                                }
                            },
                            line.anchorCross,
                        )
                    }
                }
            }
            }
            lineDrafts += modeLines
        }

        orientationModes.forEach(::appendDirectionLines)
        val usableLines = lineDrafts
            .filter { line ->
                line.components.size >= 2 || line.components.sumOf { it.area } >= 8
            }
        diagnostics += "文字行/列：候选带 ${lineDrafts.size} 个，有效带 ${usableLines.size} 个；方向模式 ${orientationModes.size} 组；候选组件 ${lineDrafts.sumOf { it.components.size }} 个。"
        diagnostics += "同行边缘基线拟合：通过 ${baselineEdgeFitCount} 条；实际校正 ${correctedBaselineLineCount} 条；最大修正 ${maxBaselineEdgeCorrectionDegrees.formatDiagnostic(3)}°" +
            (if (baselineEdgeFitExamples.isEmpty()) "。" else "；示例：" + baselineEdgeFitExamples.joinToString("；"))
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.ORIENTATION_AND_LINES,
            if (usableLines.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "真实连通组件中心、尺寸与相邻方向证据",
            "方向模式 ${orientationModes.size}；候选行列 ${lineDrafts.size}；有效行列 ${usableLines.size}",
            "同行边缘拟合通过=${baselineEdgeFitCount}；方向校正=${correctedBaselineLineCount}；最大校正=${maxBaselineEdgeCorrectionDegrees.formatDiagnostic(3)}°",
        )
        if (usableLines.isEmpty()) {
            diagnostics += "行分组失败：没有任何方向带满足最少字符/像素面积条件。"
            return emptyList()
        }

        val lineByLabel = IntArray(labelCount) { -1 }
        usableLines.forEachIndexed { lineId, line ->
            line.components.forEach { component -> lineByLabel[component.label] = lineId }
        }
        val linePixels = Array(usableLines.size) { IntArrayBuffer() }
        // 按行读取 OpenCV 标签矩阵，只保存真实文字像素索引，避免复制整幅 CV_32S 标签图。
        val labelRow = IntArray(width)
        for (y in 0 until height) {
            check(labels.get(y, 0, labelRow) > 0)
            val rowOffset = y * width
            for (x in 0 until width) {
                val label = labelRow[x]
                if (label <= 0 || label >= lineByLabel.size) continue
                val lineId = lineByLabel[label]
                if (lineId >= 0) linePixels[lineId].add(rowOffset + x)
            }
        }

        val projectionScale = 4f
        val result = ArrayList<ScannedImageGlyph>()
        var emptyPixelLines = 0
        var emptyProjectionLines = 0
        var oversizedProjectionLines = 0
        var emptyRunLines = 0
        var projectedLinePixelCount = 0L
        var occupiedProjectionBinCount = 0L
        var blankRunCount = 0
        usableLines.forEachIndexed { lineId, line ->
            val advanceAxis = line.advanceAxis
            val crossAxis = line.crossAxis
            val vertical = line.isVertical
            fun along(x: Float, y: Float): Float =
                x * advanceAxis.x + y * advanceAxis.y
            fun across(x: Float, y: Float): Float =
                x * crossAxis.x + y * crossAxis.y
            val indices = linePixels[lineId].toIntArray()
            if (indices.isEmpty()) {
                emptyPixelLines++
                return@forEachIndexed
            }
            projectedLinePixelCount += indices.size

            // 投影后的像素外沿随方向变化；45° 时半像素方格投影大于 0.5px。
            val lineCrossPadding = pixelHalfExtentOnAxis(crossAxis)
            val lineMinCross = line.minCross - lineCrossPadding
            val lineMaxCross = line.maxCross + lineCrossPadding
            var minimumAlong = Float.POSITIVE_INFINITY
            var maximumAlong = Float.NEGATIVE_INFINITY
            for (index in indices) {
                val x = index % width + 0.5f
                val y = index / width + 0.5f
                val cross = across(x, y)
                if (cross < lineMinCross || cross >= lineMaxCross) continue
                val value = along(x, y)
                minimumAlong = min(minimumAlong, value)
                maximumAlong = max(maximumAlong, value)
            }
            if (!minimumAlong.isFinite() || !maximumAlong.isFinite()) {
                emptyProjectionLines++
                return@forEachIndexed
            }

            // 每个像素是一个有面积的方格，不是 0.25px 的单点。
            // 投影到前进轴后，它会覆盖 pixelHalfExtentOnAxis 个像素长度。
            // 原逻辑只点亮像素中心所在的一个 0.25px bin，相邻像素之间因此被人为
            // 制造出三个空 bin，导致笔画被拆成大量碎片。
            val halfAdvanceExtent = pixelHalfExtentOnAxis(advanceAxis)
            val axisOrigin = kotlin.math.floor(
                (minimumAlong - halfAdvanceExtent) * projectionScale
            ) / projectionScale
            val maximumAlongEdge = maximumAlong + halfAdvanceExtent
            val binCount = (
                kotlin.math.ceil((maximumAlongEdge - axisOrigin) * projectionScale).toInt() + 1
            ).coerceAtLeast(1)
            if (binCount > max(width, height) * 8) {
                oversizedProjectionLines++
                diagnostics += "行 ${lineId} 投影范围异常：${binCount} 个 bin，超过安全上限 ${max(width, height) * 8}；行组件 ${line.components.size} 个。"
                return@forEachIndexed
            }
            val occupied = BooleanArray(binCount)
            val columnInkCounts = IntArray(binCount)
            // pixelBins 保存真实像素中心所在 bin；用于分段结束后回收原始像素。
            val pixelBins = IntArray(indices.size) { -1 }
            for (position in indices.indices) {
                val index = indices[position]
                val x = index % width + 0.5f
                val y = index / width + 0.5f
                val cross = across(x, y)
                if (cross < lineMinCross || cross >= lineMaxCross) continue

                val centerAlong = along(x, y)
                val centerBin = kotlin.math.floor(
                    (centerAlong - axisOrigin) * projectionScale
                ).toInt()
                val firstCoveredBin = kotlin.math.floor(
                    (centerAlong - halfAdvanceExtent - axisOrigin) * projectionScale
                ).toInt().coerceAtLeast(0)
                val endCoveredBin = kotlin.math.ceil(
                    (centerAlong + halfAdvanceExtent - axisOrigin) * projectionScale
                ).toInt().coerceAtMost(binCount)
                if (firstCoveredBin >= endCoveredBin) continue
                for (bin in firstCoveredBin until endCoveredBin) {
                    occupied[bin] = true
                    columnInkCounts[bin]++
                }
                if (centerBin in occupied.indices) pixelBins[position] = centerBin
            }

            data class PixelRun(val firstBin: Int, val endBin: Int)

            // 先按真实留白建立字符段；最多合并 0.5 像素的投影断裂，不吞掉可见间隔。
            val blankSeparatedRuns = ArrayList<PixelRun>()
            var cursor = 0
            while (cursor < occupied.size) {
                if (!occupied[cursor]) {
                    cursor++
                    continue
                }
                val startBin = cursor
                while (cursor < occupied.size && occupied[cursor]) cursor++
                var endBin = cursor
                while (cursor < occupied.size) {
                    var next = cursor
                    while (next < occupied.size && !occupied[next]) next++
                    if (next >= occupied.size || next - cursor > 2) break
                    cursor = next
                    while (cursor < occupied.size && occupied[cursor]) cursor++
                    endBin = cursor
                }
                blankSeparatedRuns += PixelRun(startBin, endBin)
            }
            if (blankSeparatedRuns.isEmpty()) {
                emptyRunLines++
                return@forEachIndexed
            }
            blankRunCount += blankSeparatedRuns.size
            occupiedProjectionBinCount += occupied.count { it }.toLong()

            val typicalCrossSpan = (lineMaxCross - lineMinCross).coerceAtLeast(1f)
            val separatedAdvanceWidths = blankSeparatedRuns
                .map { (it.endBin - it.firstBin) / projectionScale }
                .filter { it >= typicalCrossSpan * 0.28f }
            // 只有一个连续长段时，它可能已经包含多个粘连字符，不能把整段宽度当作单字宽度。
            val typicalAdvance = if (separatedAdvanceWidths.size >= 2) {
                median(separatedAdvanceWidths, typicalCrossSpan * 0.82f)
            } else {
                typicalCrossSpan * 0.82f
            }.coerceIn(1.5f, typicalCrossSpan * 2.5f)
            val minimumCutSeparation = max(2, (typicalAdvance * 0.42f * projectionScale).roundToInt())
            val valleySearchRadius = max(
                minimumCutSeparation * 2,
                (typicalAdvance * 0.72f * projectionScale).roundToInt(),
            )

            fun smoothedColumnInk(bin: Int): Float {
                val left = columnInkCounts.getOrElse(bin - 1) { 0 }
                val center = columnInkCounts.getOrElse(bin) { 0 }
                val right = columnInkCounts.getOrElse(bin + 1) { 0 }
                return (left + center * 2f + right) * 0.25f
            }

            // 若两个字符粘连导致投影没有完全断开，再寻找“低墨迹谷”。
            // 只在两侧都有明显笔画峰值、谷底低于两侧较弱峰值的 18% 时切分；
            // 不满足条件就保留原段，宁可报无法唯一匹配，也不凭字数平均切开字形。
            val runs = ArrayList<PixelRun>()
            blankSeparatedRuns.forEach { run ->
                val runWidthPx = (run.endBin - run.firstBin) / projectionScale
                if (runWidthPx < typicalAdvance * 1.55f) {
                    runs += run
                    return@forEach
                }

                data class ValleyCandidate(
                    val bin: Int,
                    val ratio: Float,
                )
                val candidates = ArrayList<ValleyCandidate>()
                val firstCandidate = run.firstBin + minimumCutSeparation
                val lastCandidate = run.endBin - minimumCutSeparation - 1
                for (bin in firstCandidate..lastCandidate) {
                    val valley = smoothedColumnInk(bin)
                    val leftStart = max(run.firstBin, bin - valleySearchRadius)
                    val rightEnd = min(run.endBin, bin + valleySearchRadius + 1)
                    var leftPeak = 0f
                    var rightPeak = 0f
                    for (sample in leftStart until bin - minimumCutSeparation / 2) {
                        leftPeak = max(leftPeak, smoothedColumnInk(sample))
                    }
                    for (sample in bin + minimumCutSeparation / 2 + 1 until rightEnd) {
                        rightPeak = max(rightPeak, smoothedColumnInk(sample))
                    }
                    val weakerPeak = min(leftPeak, rightPeak)
                    if (weakerPeak < 2f) continue
                    val ratio = valley / weakerPeak.coerceAtLeast(1f)
                    if (ratio <= 0.18f) candidates += ValleyCandidate(bin, ratio)
                }

                // 同一个宽谷可能连续很多个投影 bin 都低于阈值；
                // 先把相邻低谷合并成一个候选，再选择谷底中心，不能在同一谷重复切割。
                val valleyClusters = ArrayList<MutableList<ValleyCandidate>>()
                val clusterJoinDistance = max(2, minimumCutSeparation / 3)
                candidates.sortedBy { it.bin }.forEach { candidate ->
                    val current = valleyClusters.lastOrNull()
                    if (current != null &&
                        candidate.bin - current.last().bin <= clusterJoinDistance
                    ) {
                        current += candidate
                    } else {
                        valleyClusters += mutableListOf(candidate)
                    }
                }
                val representativeValleys = valleyClusters.map { cluster ->
                    val bestRatio = cluster.minOf { it.ratio }
                    val nearBest = cluster.filter { it.ratio <= bestRatio + 0.015f }
                    nearBest[nearBest.size / 2]
                }

                val maximumCuts = (
                    runWidthPx / (typicalAdvance * 0.78f)
                ).toInt().coerceAtLeast(1).coerceAtMost(8)
                val selectedCuts = ArrayList<Int>()
                representativeValleys.sortedBy { it.ratio }.forEach { candidate ->
                    if (selectedCuts.size >= maximumCuts) return@forEach
                    if (selectedCuts.all {
                        abs(candidate.bin - it) >= minimumCutSeparation
                    }) {
                        selectedCuts += candidate.bin
                    }
                }
                val orderedCuts = selectedCuts.sorted()
                if (orderedCuts.isEmpty()) {
                    runs += run
                } else {
                    val proposedSegments = ArrayList<PixelRun>()
                    var segmentStart = run.firstBin
                    orderedCuts.forEach { cut ->
                        if (cut + 1 - segmentStart >= minimumCutSeparation) {
                            proposedSegments += PixelRun(segmentStart, cut + 1)
                            segmentStart = cut + 1
                        }
                    }
                    if (run.endBin - segmentStart > 0) {
                        proposedSegments += PixelRun(segmentStart, run.endBin)
                    }

                    val runInkCount = columnInkCounts
                        .slice(run.firstBin until run.endBin)
                        .sum()
                    val minimumSegmentInk = max(2, (runInkCount * 0.15f).roundToInt())
                    val minimumSegmentWidth = max(1.5f, typicalAdvance * 0.30f)
                    val splitHasEnoughEvidence = proposedSegments.size >= 2 &&
                        proposedSegments.all { segment ->
                            val segmentInk = columnInkCounts
                                .slice(segment.firstBin until segment.endBin)
                                .sum()
                            val segmentWidth = (segment.endBin - segment.firstBin) / projectionScale
                            segmentInk >= minimumSegmentInk &&
                                segmentWidth >= minimumSegmentWidth
                        }

                    // 防止把 M、W、8 等单个宽字形内部的细腰误判成字符边界；
                    // 每一段都必须有足够的真实墨迹和合理宽度，否则保留原始连通段。
                    if (splitHasEnoughEvidence) {
                        runs += proposedSegments
                    } else {
                        runs += run
                    }
                }
            }

            runs.forEach { run ->
                val inkIndices = IntArrayBuffer()
                var inkStartCenter = Float.POSITIVE_INFINITY
                var inkEndCenter = Float.NEGATIVE_INFINITY
                for (position in indices.indices) {
                    val bin = pixelBins[position]
                    if (bin !in run.firstBin until run.endBin) continue
                    val index = indices[position]
                    val x = index % width + 0.5f
                    val y = index / width + 0.5f
                    val alongValue = along(x, y)
                    inkIndices.add(index)
                    inkStartCenter = min(inkStartCenter, alongValue)
                    inkEndCenter = max(inkEndCenter, alongValue)
                }
                val sourceInkIndices = inkIndices.toIntArray()
                if (sourceInkIndices.isEmpty() || !inkStartCenter.isFinite() ||
                    !inkEndCenter.isFinite()
                ) return@forEach

                val inkStart = inkStartCenter - halfAdvanceExtent
                val inkEnd = inkEndCenter + halfAdvanceExtent
                val cropBounds = pixelCellCropBounds(
                    minAdvance = inkStart,
                    maxAdvance = inkEnd,
                    minCross = lineMinCross,
                    maxCross = lineMaxCross,
                    advanceAxis = advanceAxis,
                    crossAxis = crossAxis,
                    imageWidth = width,
                    imageHeight = height,
                )
                result += ScannedImageGlyph(
                    cell = GlyphSampleCell(
                        cropBounds = cropBounds,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        minAdvance = inkStart,
                        maxAdvance = inkEnd,
                        minCross = lineMinCross,
                        maxCross = lineMaxCross,
                        isVertical = vertical,
                        sourceInkPixelIndices = sourceInkIndices,
                    ),
                    lineId = lineId,
                    inkStart = inkStart,
                    inkEnd = inkEnd,
                )
            }
        }
        diagnostics += "字符投影汇总：参与投影 ${usableLines.size} 行；有墨迹像素 ${projectedLinePixelCount}；占用 bin ${occupiedProjectionBinCount}；独立留白段 ${blankRunCount}；无像素行 ${emptyPixelLines}；无有效投影行 ${emptyProjectionLines}；超限行 ${oversizedProjectionLines}；无留白段行 ${emptyRunLines}。"
        val sortedResult = result.sortedWith(
            compareBy<ScannedImageGlyph> { it.lineId }.thenBy { it.inkStart }
        )
        val lineGlyphCounts = sortedResult.groupingBy { it.lineId }.eachCount().values
        val medianGlyphsPerLine = if (lineGlyphCounts.isEmpty()) 0f else median(
            lineGlyphCounts.map { it.toFloat() },
            0f,
        )
        val copiedInkPixels = sortedResult.sumOf { it.cell.sourceInkPixelIndices.size }
        val averageInkPixels = if (sortedResult.isEmpty()) 0f
            else copiedInkPixels.toFloat() / sortedResult.size
        diagnostics += "字符像素格：${sortedResult.size} 个；原图墨迹像素 ${copiedInkPixels} 个；平均 ${averageInkPixels.formatDiagnostic(1)} 像素/格；每行字符格中位数 ${medianGlyphsPerLine.formatDiagnostic(1)}。"

        require((protectedComponentStatsOut == null) == (protectedComponentCenterOut == null)) {
            "PIXEL_SCAN_PROTECTED_OUTPUT_ARRAYS_MUST_BE_PAIRED"
        }
        if (pixelLabelImageOut != null) {
            require(pixelLabelImageOut.size == pixelCount) {
                "PIXEL_SCAN_LABEL_OUTPUT_SIZE_MISMATCH: expected=$pixelCount actual=${pixelLabelImageOut.size}"
            }
            pixelLabelImageOut.fill(0)
            sortedResult.forEachIndexed { glyphIndex, glyph ->
                val componentLabel = glyphIndex + 1
                glyph.cell.sourceInkPixelIndices.forEach { sourceIndex ->
                    check(sourceIndex in pixelLabelImageOut.indices) {
                        "PIXEL_SCAN_LABEL_SOURCE_INDEX_OUT_OF_RANGE: " + sourceIndex
                    }
                    check(pixelLabelImageOut[sourceIndex] == 0) {
                        "PIXEL_SCAN_LABEL_SOURCE_PIXEL_OWNED_TWICE: " + sourceIndex
                    }
                    pixelLabelImageOut[sourceIndex] = componentLabel
                }
            }
            if (protectedComponentStatsOut != null && protectedComponentCenterOut != null) {
                require(protectedComponentStatsOut.size >= 5 && protectedComponentCenterOut.size >= 2) {
                    "PIXEL_SCAN_PROTECTED_OUTPUT_ARRAYS_TOO_SMALL"
                }
                protectedComponentStatsOut.fill(0)
                protectedComponentCenterOut.fill(0f)
                val protectedLabel = sortedResult.size + 1
                val componentRow = IntArray(width)
                var left = width
                var top = height
                var right = -1
                var bottom = -1
                var count = 0
                var sumX = 0.0
                var sumY = 0.0
                for (y in 0 until height) {
                    check(labels.get(y, 0, componentRow) > 0)
                    val rowOffset = y * width
                    for (x in 0 until width) {
                        if (componentRow[x] <= 0) continue
                        val index = rowOffset + x
                        if (pixelLabelImageOut[index] != 0) continue
                        pixelLabelImageOut[index] = protectedLabel
                        left = min(left, x)
                        top = min(top, y)
                        right = max(right, x + 1)
                        bottom = max(bottom, y + 1)
                        sumX += x + 0.5
                        sumY += y + 0.5
                        count++
                    }
                }
                if (count > 0) {
                    protectedComponentStatsOut[0] = left
                    protectedComponentStatsOut[1] = top
                    protectedComponentStatsOut[2] = right - left
                    protectedComponentStatsOut[3] = bottom - top
                    protectedComponentStatsOut[4] = count
                    protectedComponentCenterOut[0] = (sumX / count).toFloat()
                    protectedComponentCenterOut[1] = (sumY / count).toFloat()
                }
                diagnostics += "原图前景保护像素：未归入编辑字形的原始前景像素=$count；" +
                    "作为独立保护区保留，不参与 OCR 标签、供体或字符几何。"
            }
        }
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CHARACTER_SEGMENTATION,
            if (sortedResult.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "已确认方向与有效文字行列；行列投影及真实空白/谷值",
            "真实像素字符格 ${sortedResult.size}；墨迹像素 ${copiedInkPixels}",
        )
        sortedResult
    } catch (failure: Exception) {
        diagnostics += "整图扫描异常：${failure.message ?: failure.javaClass.simpleName}。"
        throw IllegalStateException(
            "整张原图像素扫描失败：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    } finally {
        rgba.release()
        backgroundFine.release()
        background.release()
        backgroundVeryWide.release()
        deltaFine.release()
        deltaBroad.release()
        deltaVeryWide.release()
        binaryMask.release()
        labels.release()
        stats.release()
        centroids.release()
    }
}

internal fun pixelCellCropBounds(
    minAdvance: Float,
    maxAdvance: Float,
    minCross: Float,
    maxCross: Float,
    advanceAxis: Offset,
    crossAxis: Offset,
    imageWidth: Int,
    imageHeight: Int,
): IntRect {
    fun pointAt(along: Float, across: Float) = Offset(
        advanceAxis.x * along + crossAxis.x * across,
        advanceAxis.y * along + crossAxis.y * across,
    )
    val padding = 2f
    val corners = listOf(
        pointAt(minAdvance - padding, minCross - padding),
        pointAt(maxAdvance + padding, minCross - padding),
        pointAt(maxAdvance + padding, maxCross + padding),
        pointAt(minAdvance - padding, maxCross + padding),
    )
    val left = kotlin.math.floor(corners.minOf { it.x }).toInt().coerceIn(0, imageWidth - 1)
    val top = kotlin.math.floor(corners.minOf { it.y }).toInt().coerceIn(0, imageHeight - 1)
    val right = kotlin.math.ceil(corners.maxOf { it.x }).toInt().coerceIn(left + 1, imageWidth)
    val bottom = kotlin.math.ceil(corners.maxOf { it.y }).toInt().coerceIn(top + 1, imageHeight)
    return IntRect(left, top, right, bottom)
}

internal fun pixelCellQuadrilateral(cell: GlyphSampleCell): List<Offset> {
    fun pointAt(along: Float, across: Float) = Offset(
        cell.advanceAxis.x * along + cell.crossAxis.x * across,
        cell.advanceAxis.y * along + cell.crossAxis.y * across,
    )
    return listOf(
        pointAt(cell.minAdvance, cell.minCross),
        pointAt(cell.maxAdvance, cell.minCross),
        pointAt(cell.maxAdvance, cell.maxCross),
        pointAt(cell.minAdvance, cell.maxCross),
    )
}

private fun pixelCellCenter(cell: GlyphSampleCell): Offset =
    Offset(
        cell.advanceAxis.x * ((cell.minAdvance + cell.maxAdvance) * 0.5f) +
            cell.crossAxis.x * ((cell.minCross + cell.maxCross) * 0.5f),
        cell.advanceAxis.y * ((cell.minAdvance + cell.maxAdvance) * 0.5f) +
            cell.crossAxis.y * ((cell.minCross + cell.maxCross) * 0.5f),
    )

internal fun ocrAnchorDistanceToPixelCell(anchor: Offset, cell: GlyphSampleCell): Float {
    val along = anchor.x * cell.advanceAxis.x + anchor.y * cell.advanceAxis.y
    val across = anchor.x * cell.crossAxis.x + anchor.y * cell.crossAxis.y
    val alongDistance = when {
        along < cell.minAdvance -> cell.minAdvance - along
        along > cell.maxAdvance -> along - cell.maxAdvance
        else -> 0f
    }
    val crossDistance = when {
        across < cell.minCross -> cell.minCross - across
        across > cell.maxCross -> across - cell.maxCross
        else -> 0f
    }
    return hypot(alongDistance, crossDistance)
}

/** OCR 只给像素字符贴文字标签；一个 OCR 标签最多关联一个全图像素字符。 */
