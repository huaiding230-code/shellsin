/*
 * On-device LaMa image inpainting.
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ext

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class EraserPatch(
    val bitmap: ImageBitmap,
    val offset: IntOffset,
)

/** A short-lived ONNX session. It is created only when the eraser is first used. */
class LaMaInpaintingEngine private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
) : AutoCloseable {

    companion object {
        private const val MODEL_SIZE = 102_527_873L
        private const val MAX_INPUT_SIDE = 1536
        private const val MAX_PATCH_PIXELS = 10_000_000L
        private const val CONTEXT_MARGIN = 160

        suspend fun create(context: Context): LaMaInpaintingEngine {
            val appContext = context.applicationContext
            val externalFiles = appContext.getExternalFilesDir(null)
                ?: error("External app storage is unavailable")
            val modelDirectory = File(externalFiles, "models")
            check(modelDirectory.exists() || modelDirectory.mkdirs()) {
                "Unable to access the model folder: ${modelDirectory.absolutePath}"
            }
            val expectedModel = File(modelDirectory, "lama_fp16w.onnx")
            val searchRoot = if (expectedModel.isDirectory) expectedModel else modelDirectory
            val modelFile = if (expectedModel.isFile) {
                expectedModel
            } else {
                searchRoot.walkTopDown()
                    .maxDepth(5)
                    .firstOrNull {
                        it.isFile && it.length() == MODEL_SIZE &&
                            it.extension.equals("onnx", ignoreCase = true) &&
                            !it.name.startsWith("._")
                    }
            } ?: error(
                "LaMa 模型文件未找到或目录内没有有效 ONNX 文件：" +
                    expectedModel.absolutePath
            )
            require(modelFile.length() == MODEL_SIZE) {
                "LaMa model is incomplete: ${modelFile.absolutePath}"
            }

            val environment = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(2)
            }
            val session = try {
                environment.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
            return LaMaInpaintingEngine(environment, session)
        }
    }

    /**
     * Reconstructs a local patch around the drawn stroke. The source crop provides
     * surrounding texture, and only the painted pixels are composited back.
     */
    fun erase(
        image: ImageBitmap,
        points: List<IntOffset>,
        brushSize: Float,
    ): EraserPatch = eraseInternal(image, points, brushSize, null)

    /** Inpaint independent OCR glyph rectangles with one shared model session. */
    fun eraseRectangles(
        image: ImageBitmap,
        rectangles: List<androidx.compose.ui.unit.IntRect>,
    ): EraserPatch = eraseInternal(image, emptyList(), 1f, rectangles)

    private fun eraseInternal(
        image: ImageBitmap,
        points: List<IntOffset>,
        brushSize: Float,
        rectangles: List<androidx.compose.ui.unit.IntRect>?,
    ): EraserPatch {
        require(if (rectangles != null) rectangles.isNotEmpty() else points.isNotEmpty()) {
            "No text regions were selected"
        }

        val source = image.asAndroidBitmap()
        require(!source.isRecycled && source.width > 0 && source.height > 0) {
            "The source image is invalid"
        }

        val strokeWidth = brushSize.coerceAtLeast(1f)
        val margin = max(CONTEXT_MARGIN, (strokeWidth * 3f).roundToInt())
        val minX = rectangles?.minOf { it.left } ?: points.minOf { it.x }
        val minY = rectangles?.minOf { it.top } ?: points.minOf { it.y }
        val maxX = rectangles?.maxOf { it.right } ?: points.maxOf { it.x }
        val maxY = rectangles?.maxOf { it.bottom } ?: points.maxOf { it.y }
        val left = floor(minX - margin.toFloat())
            .toInt().coerceIn(0, source.width - 1)
        val top = floor(minY - margin.toFloat())
            .toInt().coerceIn(0, source.height - 1)
        val right = ceil(maxX + margin.toFloat())
            .toInt().coerceIn(left + 1, source.width)
        val bottom = ceil(maxY + margin.toFloat())
            .toInt().coerceIn(top + 1, source.height)

        val patchWidth = right - left
        val patchHeight = bottom - top
        require(patchWidth.toLong() * patchHeight.toLong() <= MAX_PATCH_PIXELS) {
            "The selected erase area is too large. Erase it in shorter strokes."
        }

        val scale = min(
            1f,
            MAX_INPUT_SIDE.toFloat() / max(patchWidth, patchHeight).toFloat(),
        )
        fun alignedSize(value: Int): Int {
            val scaled = (value * scale).roundToInt().coerceAtLeast(8)
            return ((scaled + 7) / 8 * 8).coerceAtMost(MAX_INPUT_SIDE)
        }
        val inputWidth = alignedSize(patchWidth)
        val inputHeight = alignedSize(patchHeight)
        val pixelCount = inputWidth * inputHeight
        val planeSize = pixelCount

        val maskBitmap = Bitmap.createBitmap(patchWidth, patchHeight, Bitmap.Config.ARGB_8888)
        var sourceCrop: Bitmap? = null
        var scaledImageToRecycle: Bitmap? = null
        var scaledMaskToRecycle: Bitmap? = null
        var modelOutputToRecycle: Bitmap? = null
        var fullOutputToRecycle: Bitmap? = null

        try {
            val maskCanvas = AndroidCanvas(maskBitmap)
            if (rectangles != null) {
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    style = Paint.Style.FILL
                }
                rectangles.forEach { rect ->
                    val clippedLeft = rect.left.coerceIn(left, right)
                    val clippedTop = rect.top.coerceIn(top, bottom)
                    val clippedRight = rect.right.coerceIn(clippedLeft, right)
                    val clippedBottom = rect.bottom.coerceIn(clippedTop, bottom)
                    if (clippedRight > clippedLeft && clippedBottom > clippedTop) {
                        maskCanvas.drawRect(
                            RectF(
                                (clippedLeft - left).toFloat(),
                                (clippedTop - top).toFloat(),
                                (clippedRight - left).toFloat(),
                                (clippedBottom - top).toFloat(),
                            ),
                            fillPaint,
                        )
                    }
                }
            } else {
                val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    style = Paint.Style.STROKE
                    this.strokeWidth = strokeWidth + 8f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                if (points.all { it == points.first() }) {
                    maskCanvas.drawCircle(
                        points.first().x - left.toFloat(),
                        points.first().y - top.toFloat(),
                        (strokeWidth + 8f) / 2f,
                        Paint(maskPaint).apply { style = Paint.Style.FILL },
                    )
                } else {
                    val path = Path().apply {
                        moveTo(points.first().x - left.toFloat(), points.first().y - top.toFloat())
                        points.drop(1).forEach { point ->
                            lineTo(point.x - left.toFloat(), point.y - top.toFloat())
                        }
                    }
                    maskCanvas.drawPath(path, maskPaint)
                }
            }

            val croppedImage = Bitmap.createBitmap(source, left, top, patchWidth, patchHeight)
            if (croppedImage !== source) sourceCrop = croppedImage
            val inferenceImage = Bitmap.createScaledBitmap(
                croppedImage,
                inputWidth,
                inputHeight,
                true,
            )
            if (inferenceImage !== croppedImage) scaledImageToRecycle = inferenceImage

            val inferenceMask = Bitmap.createScaledBitmap(
                maskBitmap,
                inputWidth,
                inputHeight,
                false,
            )
            if (inferenceMask !== maskBitmap) scaledMaskToRecycle = inferenceMask

            val imagePixels = IntArray(pixelCount)
            val maskPixels = IntArray(pixelCount)
            inferenceImage.getPixels(imagePixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
            inferenceMask.getPixels(maskPixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val imageInput = FloatArray(pixelCount * 3)
            val maskInput = FloatArray(pixelCount)
            for (index in 0 until pixelCount) {
                val pixel = imagePixels[index]
                imageInput[index] = ((pixel ushr 16) and 0xFF) / 255f
                imageInput[planeSize + index] = ((pixel ushr 8) and 0xFF) / 255f
                imageInput[planeSize * 2 + index] = (pixel and 0xFF) / 255f
                maskInput[index] = if ((maskPixels[index] ushr 24) > 127) 1f else 0f
            }

            val imageTensor = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(imageInput),
                longArrayOf(1, 3, inputHeight.toLong(), inputWidth.toLong()),
            )
            val maskTensor = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(maskInput),
                longArrayOf(1, 1, inputHeight.toLong(), inputWidth.toLong()),
            )

            val result = try {
                session.run(mapOf("image" to imageTensor, "mask" to maskTensor))
            } finally {
                imageTensor.close()
                maskTensor.close()
            }

            val output = try {
                val outputName = session.outputNames.first()
                val tensor = result.get(outputName)
                    .orElseThrow { IllegalStateException("LaMa output is missing") } as? OnnxTensor
                    ?: error("LaMa output is not a tensor")
                val buffer = tensor.floatBuffer.duplicate().apply { rewind() }
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            } finally {
                result.close()
            }

            require(output.size >= pixelCount * 3) { "LaMa returned an incomplete image" }
            val outputPixels = IntArray(pixelCount)
            for (index in 0 until pixelCount) {
                val red = output[index].roundToInt().coerceIn(0, 255)
                val green = output[planeSize + index].roundToInt().coerceIn(0, 255)
                val blue = output[planeSize * 2 + index].roundToInt().coerceIn(0, 255)
                outputPixels[index] = android.graphics.Color.rgb(red, green, blue)
            }

            val modelOutput = Bitmap.createBitmap(
                inputWidth,
                inputHeight,
                Bitmap.Config.ARGB_8888,
            )
            modelOutputToRecycle = modelOutput
            modelOutput.setPixels(outputPixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val fullOutput = Bitmap.createScaledBitmap(
                modelOutput,
                patchWidth,
                patchHeight,
                true,
            )
            if (fullOutput !== modelOutput) fullOutputToRecycle = fullOutput

            val repairedPatch = Bitmap.createBitmap(
                patchWidth,
                patchHeight,
                Bitmap.Config.ARGB_8888,
            )
            val originalRow = IntArray(patchWidth)
            val repairedRow = IntArray(patchWidth)
            val maskRow = IntArray(patchWidth)
            for (y in 0 until patchHeight) {
                source.getPixels(originalRow, 0, patchWidth, left, top + y, patchWidth, 1)
                fullOutput.getPixels(repairedRow, 0, patchWidth, 0, y, patchWidth, 1)
                maskBitmap.getPixels(maskRow, 0, patchWidth, 0, y, patchWidth, 1)

                for (x in 0 until patchWidth) {
                    val amount = (maskRow[x] ushr 24).coerceIn(0, 255)
                    if (amount == 0) {
                        repairedRow[x] = originalRow[x]
                    } else {
                        val original = originalRow[x]
                        val repaired = repairedRow[x]
                        val inverse = 255 - amount
                        val red = ((((original ushr 16) and 0xFF) * inverse) +
                            (((repaired ushr 16) and 0xFF) * amount) + 127) / 255
                        val green = ((((original ushr 8) and 0xFF) * inverse) +
                            (((repaired ushr 8) and 0xFF) * amount) + 127) / 255
                        val blue = (((original and 0xFF) * inverse) +
                            ((repaired and 0xFF) * amount) + 127) / 255
                        val alpha = (original ushr 24) and 0xFF
                        repairedRow[x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                    }
                }
                repairedPatch.setPixels(repairedRow, 0, patchWidth, 0, y, patchWidth, 1)
            }

            return EraserPatch(repairedPatch.asImageBitmap(), IntOffset(left, top))
        } finally {
            maskBitmap.recycle()
            sourceCrop?.recycle()
            scaledImageToRecycle?.recycle()
            scaledMaskToRecycle?.recycle()
            modelOutputToRecycle?.recycle()
            fullOutputToRecycle?.recycle()
        }
    }

    override fun close() {
        session.close()
    }
}

/** Composite a previously generated AI repair patch into the current image. */
fun ImageBitmap.applyEraserPatch(
    patchBitmap: ImageBitmap,
    patchOffset: IntOffset,
): ImageBitmap {
    val source = asAndroidBitmap()
    val output = source.copy(Bitmap.Config.ARGB_8888, true) ?: Bitmap.createBitmap(
        source.width,
        source.height,
        Bitmap.Config.ARGB_8888,
    ).also { AndroidCanvas(it).drawBitmap(source, 0f, 0f, null) }

    AndroidCanvas(output).drawBitmap(
        patchBitmap.asAndroidBitmap(),
        patchOffset.x.toFloat(),
        patchOffset.y.toFloat(),
        Paint().apply { isFilterBitmap = false },
    )
    return output.asImageBitmap()
}
