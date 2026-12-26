/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import androidx.compose.ui.unit.IntRect
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class TeleaGlyphAlphaRecoveryResult(
    val edgeCoverage: ByteArray,
    val diagnostics: String,
)

/**
 * Reproduces the proven receipt prototype's per-pixel alpha recovery:
 * Telea-inpaint the one-pixel-expanded source glyph to obtain B(x,y), estimate
 * F from the darkest 25% of real glyph pixels, then project (B-I) onto (B-F).
 *
 * The returned map is edge coverage only. Solid source pixels remain governed
 * by the original source ink mask, and source bitmap alpha is kept separately.
 */
internal object TeleaGlyphAlphaRecovery {
    private const val INPAINT_RADIUS = 2.0
    private const val MAX_MEDIAN_RECONSTRUCTION_RESIDUAL = 12f
    private const val MAX_P95_RECONSTRUCTION_RESIDUAL = 32f

    fun recover(
        source: Bitmap,
        cropBounds: IntRect,
        sourceInkMask: ByteArray,
        glyphSampleCell: GlyphSampleCell,
    ): TeleaGlyphAlphaRecoveryResult? {
        val width = cropBounds.width
        val height = cropBounds.height
        require(width > 0 && height > 0 && sourceInkMask.size == width * height) {
            "TELEA_ALPHA_INVALID_GLYPH_MASK"
        }

        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        var coreCount = 0
        for (index in sourceInkMask.indices) {
            if ((sourceInkMask[index].toInt() and 0xFF) < 128) continue
            val x = index % width
            val y = index / width
            minX = min(minX, x)
            minY = min(minY, y)
            maxX = max(maxX, x + 1)
            maxY = max(maxY, y + 1)
            coreCount++
        }
        if (coreCount < 3 || maxX <= minX || maxY <= minY) return null

        // Tight connected-glyph crop plus exactly one real source-pixel margin.
        val cropLeft = (cropBounds.left + minX - 1).coerceAtLeast(0)
        val cropTop = (cropBounds.top + minY - 1).coerceAtLeast(0)
        val cropRight = (cropBounds.left + maxX + 1).coerceAtMost(source.width)
        val cropBottom = (cropBounds.top + maxY + 1).coerceAtMost(source.height)
        val cropWidth = cropRight - cropLeft
        val cropHeight = cropBottom - cropTop
        require(cropWidth >= 3 && cropHeight >= 3 &&
            cropWidth.toLong() * cropHeight <= 1_000_000L
        ) { "TELEA_ALPHA_CROP_OUT_OF_RANGE:${cropWidth}x${cropHeight}" }

        val crop = Bitmap.createBitmap(source, cropLeft, cropTop, cropWidth, cropHeight)
        val rgba = Mat()
        val rgb = Mat()
        val coreMask = Mat()
        val supportMask = Mat()
        val kernel = Mat()
        val backgroundRgb = Mat()
        val backgroundRgba = Mat()
        var backgroundBitmap: Bitmap? = null
        try {
            Utils.bitmapToMat(crop, rgba)
            when (rgba.channels()) {
                4 -> Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
                3 -> rgba.copyTo(rgb)
                else -> error("TELEA_ALPHA_UNSUPPORTED_CHANNELS:${rgba.channels()}")
            }

            val coreBytes = ByteArray(cropWidth * cropHeight)
            for (index in sourceInkMask.indices) {
                if ((sourceInkMask[index].toInt() and 0xFF) < 128) continue
                val globalX = cropBounds.left + index % width
                val globalY = cropBounds.top + index / width
                val x = globalX - cropLeft
                val y = globalY - cropTop
                if (x in 0 until cropWidth && y in 0 until cropHeight) {
                    coreBytes[y * cropWidth + x] = 0xFF.toByte()
                }
            }
            coreMask.create(cropHeight, cropWidth, CvType.CV_8UC1)
            coreMask.put(0, 0, coreBytes)
            kernel.create(3, 3, CvType.CV_8UC1)
            kernel.setTo(Scalar.all(1.0))
            Imgproc.dilate(coreMask, supportMask, kernel)

            Photo.inpaint(
                rgb,
                supportMask,
                backgroundRgb,
                INPAINT_RADIUS,
                Photo.INPAINT_TELEA,
            )
            Imgproc.cvtColor(backgroundRgb, backgroundRgba, Imgproc.COLOR_RGB2RGBA)
            val repairedBitmap = Bitmap.createBitmap(
                cropWidth,
                cropHeight,
                Bitmap.Config.ARGB_8888,
            )
            backgroundBitmap = repairedBitmap
            Utils.matToBitmap(backgroundRgba, repairedBitmap)

            val observed = IntArray(cropWidth * cropHeight)
            val background = IntArray(cropWidth * cropHeight)
            crop.getPixels(observed, 0, cropWidth, 0, 0, cropWidth, cropHeight)
            repairedBitmap.getPixels(background, 0, cropWidth, 0, 0, cropWidth, cropHeight)
            // Transparent-source pixels have separate alpha semantics; retain the existing
            // source-alpha-aware fallback instead of fitting them as opaque RGB coverage.
            if (observed.any { ((it ushr 24) and 0xFF) < 255 }) return null

            fun luminance(pixel: Int): Float {
                val red = (pixel ushr 16) and 0xFF
                val green = (pixel ushr 8) and 0xFF
                val blue = pixel and 0xFF
                // OpenCV COLOR_BGR2GRAY coefficients, expressed for Android ARGB pixels.
                return 0.299f * red + 0.587f * green + 0.114f * blue
            }

            val corePixels = ArrayList<Int>(coreCount)
            for (index in observed.indices) {
                if ((coreBytes[index].toInt() and 0xFF) > 0) corePixels += observed[index]
            }
            if (corePixels.size < 3) return null
            val sortedLuminance = corePixels.map(::luminance).sorted()
            val percentilePosition = (sortedLuminance.size - 1) * 0.25f
            val lower = floor(percentilePosition).toInt()
            val upper = ceil(percentilePosition).toInt()
            val foregroundThreshold = sortedLuminance[lower] +
                (sortedLuminance[upper] - sortedLuminance[lower]) *
                (percentilePosition - lower)

            val darkestPixels = corePixels.filter { luminance(it) <= foregroundThreshold }
            if (darkestPixels.isEmpty()) return null

            fun medianChannel(selector: (Int) -> Int): Float {
                val values = darkestPixels.map(selector).sorted()
                val middle = values.size / 2
                return if (values.size % 2 == 0) {
                    (values[middle - 1] + values[middle]) * 0.5f
                } else {
                    values[middle].toFloat()
                }
            }
            val foregroundRed = medianChannel { (it ushr 16) and 0xFF }
            val foregroundGreen = medianChannel { (it ushr 8) and 0xFF }
            val foregroundBlue = medianChannel { it and 0xFF }

            val edgeCoverage = ByteArray(width * height)
            val supportBytes = ByteArray(cropWidth * cropHeight)
            supportMask.get(0, 0, supportBytes)
            var validEdgePixels = 0
            var nonzeroAlphaPixels = 0
            val reconstructionResiduals = ArrayList<Float>()
            for (y in 0 until cropHeight) {
                for (x in 0 until cropWidth) {
                    val localIndex = y * cropWidth + x
                    if ((supportBytes[localIndex].toInt() and 0xFF) == 0 ||
                        (coreBytes[localIndex].toInt() and 0xFF) > 0
                    ) continue

                    val observedPixel = observed[localIndex]
                    val backgroundPixel = background[localIndex]
                    val backgroundRed = ((backgroundPixel ushr 16) and 0xFF).toFloat()
                    val backgroundGreen = ((backgroundPixel ushr 8) and 0xFF).toFloat()
                    val backgroundBlue = (backgroundPixel and 0xFF).toFloat()
                    val observedRed = ((observedPixel ushr 16) and 0xFF).toFloat()
                    val observedGreen = ((observedPixel ushr 8) and 0xFF).toFloat()
                    val observedBlue = (observedPixel and 0xFF).toFloat()

                    val vectorRed = backgroundRed - foregroundRed
                    val vectorGreen = backgroundGreen - foregroundGreen
                    val vectorBlue = backgroundBlue - foregroundBlue
                    val denominator = vectorRed * vectorRed +
                        vectorGreen * vectorGreen + vectorBlue * vectorBlue
                    if (denominator <= 25f) continue

                    val numerator =
                        (backgroundRed - observedRed) * vectorRed +
                            (backgroundGreen - observedGreen) * vectorGreen +
                            (backgroundBlue - observedBlue) * vectorBlue
                    val alpha = (numerator / denominator).coerceIn(0f, 1f)
                    val globalX = cropLeft + x
                    val globalY = cropTop + y
                    // 倾斜/旋转字符只在真实扫描字符格内恢复边缘，不能侵入邻字或邻行。
                    if (!glyphSampleCell.contains(globalX + 0.5f, globalY + 0.5f)) continue
                    val fittedRed = alpha * foregroundRed + (1f - alpha) * backgroundRed
                    val fittedGreen = alpha * foregroundGreen + (1f - alpha) * backgroundGreen
                    val fittedBlue = alpha * foregroundBlue + (1f - alpha) * backgroundBlue
                    val residualRed = observedRed - fittedRed
                    val residualGreen = observedGreen - fittedGreen
                    val residualBlue = observedBlue - fittedBlue
                    reconstructionResiduals += sqrt(
                        residualRed * residualRed +
                            residualGreen * residualGreen +
                            residualBlue * residualBlue
                    )
                    val targetX = globalX - cropBounds.left
                    val targetY = globalY - cropBounds.top
                    if (targetX !in 0 until width || targetY !in 0 until height) continue
                    // Python/NumPy reference uses ties-to-even for uint8 conversion.
                    val coverage = Math.rint(alpha.toDouble() * 255.0).toInt().coerceIn(0, 255)
                    edgeCoverage[targetY * width + targetX] = coverage.toByte()
                    validEdgePixels++
                    if (coverage > 0) nonzeroAlphaPixels++
                }
            }
            if (validEdgePixels == 0 || nonzeroAlphaPixels == 0 ||
                reconstructionResiduals.isEmpty()
            ) return null
            val sortedResiduals = reconstructionResiduals.sorted()
            val medianResidual = sortedResiduals[sortedResiduals.size / 2]
            val p95Residual = sortedResiduals[
                ceil((sortedResiduals.size - 1) * 0.95f).toInt()
                    .coerceIn(0, sortedResiduals.lastIndex)
            ]
            if (medianResidual > MAX_MEDIAN_RECONSTRUCTION_RESIDUAL ||
                p95Residual > MAX_P95_RECONSTRUCTION_RESIDUAL
            ) return null
            val medianResidualText = String.format(java.util.Locale.ROOT, "%.2f", medianResidual)
            val p95ResidualText = String.format(java.util.Locale.ROOT, "%.2f", p95Residual)

            return TeleaGlyphAlphaRecoveryResult(
                edgeCoverage = edgeCoverage,
                diagnostics = "Telea逐像素背景恢复；前景采用最深25%真实墨迹中位色；核心=$coreCount；有效边缘=$validEdgePixels；非零alpha=$nonzeroAlphaPixels；重建残差中位数=$medianResidualText，P95=$p95ResidualText；背景ROI=$cropWidth×$cropHeight；radius=2px。",
            )
        } finally {
            backgroundBitmap?.recycle()
            crop.recycle()
            rgba.release()
            rgb.release()
            coreMask.release()
            supportMask.release()
            kernel.release()
            backgroundRgb.release()
            backgroundRgba.release()
        }
    }
}
