/*
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ext

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import dev.shell.photoeditor.models.TextCharacterSnapshot
import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/**
 * One-shot local background decision for small character edits.
 * Telea is used only when the immediate background is sufficiently uniform;
 * complex/photo-textured regions remain on the GaRNet path.
 */
internal data class TeleaBackgroundAssessment(
    val useTelea: Boolean,
    val diagnostics: List<String>,
)

internal object LocalMaskedTeleaInpainting {
    private const val MAX_ANALYSIS_PIXELS = 1_500_000L
    private const val MAX_REPAIR_PIXELS = 3_000_000L
    private const val MAX_BACKGROUND_STDDEV = 16.0
    private const val MIN_BACKGROUND_RATIO = 0.25
    private const val MIN_FOREGROUND_RATIO = 0.001
    private const val MAX_FOREGROUND_RATIO = 0.30
    private const val THRESHOLD_C = 11.0
    private const val INPAINT_RADIUS = 2.0

    private data class InkBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    private fun findInkBounds(snapshot: TextCharacterSnapshot): InkBounds {
        val width = snapshot.cropWidthPx
        val height = snapshot.cropHeightPx
        require(width > 0 && height > 0) {
            "INVALID_CHARACTER_CROP: crop size is " + width + "x" + height
        }
        require(snapshot.sourceInkMask.size == width * height) {
            "INVALID_INK_MASK_SIZE: expected " + (width * height) +
                " bytes, actual " + snapshot.sourceInkMask.size
        }
        require(snapshot.sourceEdgeCoverage.size == width * height) {
            "INVALID_EDGE_MASK_SIZE: expected " + (width * height) +
                " bytes, actual " + snapshot.sourceEdgeCoverage.size
        }

        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (index in 0 until width * height) {
            val ink = snapshot.sourceInkMask[index].toInt() and 0xFF
            val edge = snapshot.sourceEdgeCoverage[index].toInt() and 0xFF
            if (ink < 128 && edge < 4) continue
            val x = index % width
            val y = index / width
            left = min(left, x)
            top = min(top, y)
            right = max(right, x + 1)
            bottom = max(bottom, y + 1)
        }
        require(right > left && bottom > top) {
            "EMPTY_TARGET_INK_MASK: no solid or antialiased source pixels in the saved character archive"
        }
        return InkBounds(left, top, right, bottom)
    }

    private fun repairRect(
        source: Bitmap,
        snapshot: TextCharacterSnapshot,
        ink: InkBounds,
    ): android.graphics.Rect {
        val horizontal = !snapshot.isVertical
        val alongPadding = max(
            2,
            (max(snapshot.slotWidth, ink.width.toFloat()) * 0.5f).roundToInt() + 2,
        )
        val cellCrossSpan = if (horizontal) {
            snapshot.sourceCellHeightPx
        } else {
            snapshot.sourceCellWidthPx
        }
        val safeCellCrossSpan = cellCrossSpan.takeIf { it.isFinite() && it > 0f }
            ?: if (horizontal) ink.height.toFloat() else ink.width.toFloat()
        val inkCrossSpan = if (horizontal) ink.height.toFloat() else ink.width.toFloat()
        val crossPadding = max(
            2,
            ((safeCellCrossSpan - inkCrossSpan).coerceAtLeast(0f) * 0.5f)
                .roundToInt() + 2,
        )
        val inkLeft = snapshot.cropOffset.x + ink.left
        val inkTop = snapshot.cropOffset.y + ink.top
        val inkRight = snapshot.cropOffset.x + ink.right
        val inkBottom = snapshot.cropOffset.y + ink.bottom
        val left = inkLeft - if (horizontal) alongPadding else crossPadding
        val right = inkRight + if (horizontal) alongPadding else crossPadding
        val top = inkTop - if (horizontal) crossPadding else alongPadding
        val bottom = inkBottom + if (horizontal) crossPadding else alongPadding
        return android.graphics.Rect(
            left.coerceIn(0, source.width - 1),
            top.coerceIn(0, source.height - 1),
            right.coerceIn(1, source.width),
            bottom.coerceIn(1, source.height),
        )
    }

    private fun localAnalysisRect(
        source: Bitmap,
        snapshot: TextCharacterSnapshot,
        ink: InkBounds,
    ): android.graphics.Rect {
        val glyphHeight = max(ink.height, ink.width).coerceAtLeast(8)
        val alongPadding = max(64, glyphHeight * 3)
        val crossPadding = max(28, (glyphHeight * 1.5f).toInt())
        val horizontal = !snapshot.isVertical

        val inkLeft = snapshot.cropOffset.x + ink.left
        val inkTop = snapshot.cropOffset.y + ink.top
        val inkRight = snapshot.cropOffset.x + ink.right
        val inkBottom = snapshot.cropOffset.y + ink.bottom
        val left = if (horizontal) inkLeft - alongPadding else inkLeft - crossPadding
        val right = if (horizontal) inkRight + alongPadding else inkRight + crossPadding
        val top = if (horizontal) inkTop - crossPadding else inkTop - alongPadding
        val bottom = if (horizontal) inkBottom + crossPadding else inkBottom + alongPadding
        return android.graphics.Rect(
            left.coerceIn(0, source.width - 1),
            top.coerceIn(0, source.height - 1),
            right.coerceIn(1, source.width),
            bottom.coerceIn(1, source.height),
        ).also {
            require(it.width() >= 3 && it.height() >= 3) {
                "BACKGROUND_ANALYSIS_ROI_TOO_SMALL: " + it.width() + "x" + it.height()
            }
        }
    }

    /**
     * Assess the paper/background around each target using an adaptive foreground mask.
     * The standard deviation is measured only on pixels classified as local background.
     */
    fun assess(
        image: ImageBitmap,
        snapshots: List<TextCharacterSnapshot>,
    ): TeleaBackgroundAssessment {
        val source = image.asAndroidBitmap()
        require(!source.isRecycled && snapshots.isNotEmpty()) {
            "INVALID_TELEA_ASSESSMENT_INPUT: source recycled or no snapshots"
        }

        val diagnostics = mutableListOf<String>()
        var allSimple = true
        try {
            System.loadLibrary("opencv_java4")
        } catch (failure: Throwable) {
            return TeleaBackgroundAssessment(
                false,
                listOf("Telea 背景判断不可用：OpenCV 加载失败：" +
                    failure.javaClass.name + ": " + failure.message),
            )
        }

        val repairBounds = snapshots.map { snapshot ->
            repairRect(source, snapshot, findInkBounds(snapshot))
        }
        val unionLeft = repairBounds.minOf { it.left }.coerceAtLeast(0)
        val unionTop = repairBounds.minOf { it.top }.coerceAtLeast(0)
        val unionRight = repairBounds.maxOf { it.right }.coerceAtMost(source.width)
        val unionBottom = repairBounds.maxOf { it.bottom }.coerceAtMost(source.height)
        val unionPixels = (unionRight - unionLeft).toLong() * (unionBottom - unionTop)
        if (unionPixels !in 9..MAX_REPAIR_PIXELS) {
            allSimple = false
            diagnostics += "目标掩码合并范围过大：" + unionPixels +
                " 像素，超过 Telea 安全上限 " + MAX_REPAIR_PIXELS + "；改走 GaRNet。"
        }

        snapshots.forEachIndexed { index, snapshot ->
            var crop: Bitmap? = null
            val rgba = Mat()
            val gray = Mat()
            val foreground = Mat()
            val backgroundMask = Mat()
            val mean = MatOfDouble()
            val stddev = MatOfDouble()
            try {
                val ink = findInkBounds(snapshot)
                val rect = localAnalysisRect(source, snapshot, ink)
                val pixels = rect.width().toLong() * rect.height()
                if (pixels !in 9..MAX_ANALYSIS_PIXELS) {
                    allSimple = false
                    diagnostics += "目标 #" + (index + 1) + " 背景判断改走 GaRNet：ROI 像素 " +
                        pixels + " 超出安全范围。"
                    return@forEachIndexed
                }

                crop = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
                Utils.bitmapToMat(crop, rgba)
                when (rgba.channels()) {
                    4 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                    3 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY)
                    else -> error("TELEA_ASSESS_CHANNELS_INVALID: " + rgba.channels())
                }
                var blockSize = min(25, min(rect.width(), rect.height()))
                if (blockSize % 2 == 0) blockSize--
                blockSize = blockSize.coerceAtLeast(3)
                Imgproc.adaptiveThreshold(
                    gray,
                    foreground,
                    255.0,
                    Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                    Imgproc.THRESH_BINARY_INV,
                    blockSize,
                    THRESHOLD_C,
                )
                Core.bitwise_not(foreground, backgroundMask)
                val backgroundSamples = Core.countNonZero(backgroundMask)
                val foregroundSamples = Core.countNonZero(foreground)
                val totalSamples = rect.width().toLong() * rect.height()
                val backgroundRatio = backgroundSamples.toDouble() / totalSamples
                val foregroundRatio = foregroundSamples.toDouble() / totalSamples
                Core.meanStdDev(gray, mean, stddev, backgroundMask)
                val backgroundStdDev = if (stddev.empty()) {
                    Double.POSITIVE_INFINITY
                } else {
                    stddev.toArray().firstOrNull() ?: Double.POSITIVE_INFINITY
                }
                val accepted = backgroundSamples >= totalSamples * MIN_BACKGROUND_RATIO &&
                    backgroundRatio >= MIN_BACKGROUND_RATIO &&
                    foregroundRatio in MIN_FOREGROUND_RATIO..MAX_FOREGROUND_RATIO &&
                    backgroundStdDev.isFinite() &&
                    backgroundStdDev <= MAX_BACKGROUND_STDDEV
                if (!accepted) allSimple = false

                diagnostics += "目标 #" + (index + 1) +
                    " 局部背景：ROI=(" + rect.left + "," + rect.top + "," +
                    rect.width() + "," + rect.height() + ")" +
                    "；背景采样=" + backgroundSamples +
                    "；背景占比=" + String.format(java.util.Locale.ROOT, "%.3f", backgroundRatio) +
                    "；前景占比=" + String.format(java.util.Locale.ROOT, "%.3f", foregroundRatio) +
                    "；背景灰度标准差=" + String.format(java.util.Locale.ROOT, "%.2f", backgroundStdDev) +
                    "；判断=" + if (accepted) "Telea 可用" else "背景复杂，使用 GaRNet"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                allSimple = false
                diagnostics += "目标 #" + (index + 1) + " 背景判断异常：" +
                    failure.javaClass.name + ": " + failure.message +
                    "\\n" + failure.stackTraceToString()
            } finally {
                crop?.takeIf { it !== source && !it.isRecycled }?.recycle()
                rgba.release()
                gray.release()
                foreground.release()
                backgroundMask.release()
                mean.release()
                stddev.release()
            }
        }
        diagnostics += if (allSimple) {
            "背景策略：所有目标局部区域均满足平滑背景条件，使用像素掩码 Telea（半径 2px）。"
        } else {
            "背景策略：至少一个目标区域背景复杂或证据不足，整组回退到 GaRNet，避免混合修复导致不一致。"
        }
        return TeleaBackgroundAssessment(allSimple, diagnostics)
    }

    /**
     * Inpaint only saved source ink/edge pixels plus a one-pixel support.
     * Pixels outside that mask are copied from the original ROI verbatim.
     */
    fun erase(
        image: ImageBitmap,
        snapshots: List<TextCharacterSnapshot>,
    ): EraserPatch {
        val source = image.asAndroidBitmap()
        require(!source.isRecycled && snapshots.isNotEmpty()) {
            "INVALID_TELEA_REPAIR_INPUT: source recycled or no snapshots"
        }
        System.loadLibrary("opencv_java4")

        val inks = snapshots.map(::findInkBounds)
        val repairBounds = snapshots.indices.map { index ->
            repairRect(source, snapshots[index], inks[index])
        }
        val left = repairBounds.minOf { it.left }
        val top = repairBounds.minOf { it.top }
        val right = repairBounds.maxOf { it.right }
        val bottom = repairBounds.maxOf { it.bottom }
        val roiLeft = left.coerceIn(0, source.width - 1)
        val roiTop = top.coerceIn(0, source.height - 1)
        val roiRight = right.coerceIn(roiLeft + 1, source.width)
        val roiBottom = bottom.coerceIn(roiTop + 1, source.height)
        val roiWidth = roiRight - roiLeft
        val roiHeight = roiBottom - roiTop
        val roiPixels = roiWidth.toLong() * roiHeight
        require(roiPixels in 9..MAX_REPAIR_PIXELS) {
            "TELEA_REPAIR_ROI_OUT_OF_RANGE: " + roiWidth + "x" + roiHeight +
                " (" + roiPixels + " pixels)"
        }

        val maskBytes = ByteArray(roiWidth * roiHeight)
        snapshots.forEach { snapshot ->
            val width = snapshot.cropWidthPx
            val height = snapshot.cropHeightPx
            for (index in 0 until width * height) {
                val ink = snapshot.sourceInkMask[index].toInt() and 0xFF
                val edge = snapshot.sourceEdgeCoverage[index].toInt() and 0xFF
                if (ink < 128 && edge < 4) continue
                val x = snapshot.cropOffset.x + index % width - roiLeft
                val y = snapshot.cropOffset.y + index / width - roiTop
                if (x in 0 until roiWidth && y in 0 until roiHeight) {
                    maskBytes[y * roiWidth + x] = 0xFF.toByte()
                }
            }
        }
        val coreMaskPixels = maskBytes.count { (it.toInt() and 0xFF) > 0 }
        require(coreMaskPixels > 0) { "TELEA_EMPTY_REPAIR_MASK: no source ink pixels were recorded" }

        var crop: Bitmap? = null
        var outputBitmap: Bitmap? = null
        val rgba = Mat()
        val rgb = Mat()
        val alphaChannel = Mat()
        val mask = Mat()
        val dilatedMask = Mat()
        val kernel = Mat()
        val repairedRgb = Mat()
        val repairedRgba = Mat()
        try {
            val sourceCrop = Bitmap.createBitmap(source, roiLeft, roiTop, roiWidth, roiHeight)
            crop = sourceCrop
            Utils.bitmapToMat(sourceCrop, rgba)
            when (rgba.channels()) {
                4 -> {
                    Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
                    Core.extractChannel(rgba, alphaChannel, 3)
                }
                3 -> {
                    rgba.copyTo(rgb)
                    alphaChannel.create(roiHeight, roiWidth, CvType.CV_8UC1)
                    alphaChannel.setTo(org.opencv.core.Scalar.all(255.0))
                }
                else -> error("TELEA_REPAIR_CHANNELS_INVALID: " + rgba.channels())
            }

            mask.create(roiHeight, roiWidth, CvType.CV_8UC1)
            mask.put(0, 0, maskBytes)
            kernel.create(3, 3, CvType.CV_8UC1)
            kernel.setTo(org.opencv.core.Scalar.all(1.0))
            Imgproc.dilate(mask, dilatedMask, kernel)
            val dilatedPixels = Core.countNonZero(dilatedMask)
            require(dilatedPixels > 0) { "TELEA_DILATED_MASK_EMPTY" }

            Photo.inpaint(
                rgb,
                dilatedMask,
                repairedRgb,
                INPAINT_RADIUS,
                Photo.INPAINT_TELEA,
            )
            Imgproc.cvtColor(repairedRgb, repairedRgba, Imgproc.COLOR_RGB2RGBA)
            Core.insertChannel(alphaChannel, repairedRgba, 3)

            val repairedBitmap = Bitmap.createBitmap(
                roiWidth,
                roiHeight,
                Bitmap.Config.ARGB_8888,
            )
            outputBitmap = repairedBitmap
            val originalPixels = IntArray(roiWidth * roiHeight)
            val repairedPixels = IntArray(roiWidth * roiHeight)
            val outputPixels = IntArray(roiWidth * roiHeight)
            val writeMask = ByteArray(roiWidth * roiHeight)
            crop.getPixels(originalPixels, 0, roiWidth, 0, 0, roiWidth, roiHeight)
            Utils.matToBitmap(repairedRgba, repairedBitmap)
            repairedBitmap.getPixels(repairedPixels, 0, roiWidth, 0, 0, roiWidth, roiHeight)
            dilatedMask.get(0, 0, writeMask)
            for (index in outputPixels.indices) {
                outputPixels[index] = if ((writeMask[index].toInt() and 0xFF) > 0) {
                    repairedPixels[index]
                } else {
                    originalPixels[index]
                }
            }
            repairedBitmap.setPixels(outputPixels, 0, roiWidth, 0, 0, roiWidth, roiHeight)

            outputBitmap = null // Ownership is transferred to the returned ImageBitmap.
            return EraserPatch(repairedBitmap.asImageBitmap(), IntOffset(roiLeft, roiTop))
        } finally {
            crop?.takeIf { !it.isRecycled }?.recycle()
            outputBitmap?.takeIf { !it.isRecycled }?.recycle()
            rgba.release()
            rgb.release()
            alphaChannel.release()
            mask.release()
            dilatedMask.release()
            kernel.release()
            repairedRgb.release()
            repairedRgba.release()
        }
    }
}
