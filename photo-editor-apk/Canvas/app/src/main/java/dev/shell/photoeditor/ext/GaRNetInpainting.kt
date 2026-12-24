/*
 * GaRNet scene-text inpainting runtime.
 * GaRNet: Copyright 2022-present NAVER Corp.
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
import android.graphics.RectF
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dedicated scene-text removal engine for OCR character replacement.
 *
 * The 512x512 ONNX model is downloaded only when text replacement is first used.
 * It is kept under noBackupFilesDir, so ordinary APK updates do not download it again.
 * Manual brush erasing remains on the separate LaMa engine.
 */
class GaRNetInpaintingEngine private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
) : AutoCloseable {

    companion object {
        private const val INPUT_SIZE = 512
        private const val MODEL_MIN_BYTES = 20_000_000L
        private const val CONTEXT_MARGIN = 160
        private const val MAX_PATCH_PIXELS = 16_000_000L

        private const val MODEL_URL =
            "https://github.com/huaiding230-code/shellsin/releases/download/garnet-onnx-v1/garnet_512.onnx"
        private const val CHECKSUM_URL =
            "https://github.com/huaiding230-code/shellsin/releases/download/garnet-onnx-v1/garnet_512.onnx.sha256"

        suspend fun create(context: Context): GaRNetInpaintingEngine {
            val appContext = context.applicationContext
            val modelFile = withContext(Dispatchers.IO) {
                prepareModel(appContext)
            }

            val environment = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(4)
                setInterOpNumThreads(1)
            }
            val session = try {
                environment.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
            require("input" in session.inputNames) {
                "GaRNet model input is missing"
            }
            require("output" in session.outputNames) {
                "GaRNet model output is missing"
            }
            return GaRNetInpaintingEngine(environment, session)
        }

        private fun prepareModel(context: Context): File {
            val modelDirectory = File(context.noBackupFilesDir, "models/garnet")
            check(modelDirectory.exists() || modelDirectory.mkdirs()) {
                "Unable to create the GaRNet model directory"
            }

            val modelFile = File(modelDirectory, "garnet_512.onnx")
            val checksumFile = File(modelDirectory, "garnet_512.onnx.sha256")
            val cachedChecksum = checksumFile.takeIf { it.isFile }
                ?.readText()
                ?.trim()
                ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }

            if (modelFile.isFile &&
                modelFile.length() >= MODEL_MIN_BYTES &&
                cachedChecksum != null &&
                sha256(modelFile) == cachedChecksum.lowercase()
            ) {
                return modelFile
            }

            val expectedChecksum = readRemoteChecksum()
            val temporary = File(modelDirectory, "garnet_512.onnx.part")
            temporary.delete()

            val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 600_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", "PhotoEditor-GaRNet")
            }

            try {
                connection.inputStream.buffered().use { input ->
                    temporary.outputStream().buffered().use { output ->
                        input.copyTo(output, 256 * 1024)
                    }
                }
            } finally {
                connection.disconnect()
            }

            require(temporary.isFile && temporary.length() >= MODEL_MIN_BYTES) {
                "The downloaded GaRNet model is incomplete"
            }
            val actualChecksum = sha256(temporary)
            require(actualChecksum == expectedChecksum) {
                "GaRNet model checksum mismatch"
            }

            if (modelFile.exists()) modelFile.delete()
            check(temporary.renameTo(modelFile)) {
                "Unable to install the GaRNet model"
            }
            checksumFile.writeText(expectedChecksum)
            return modelFile
        }

        private fun readRemoteChecksum(): String {
            val connection = (URL(CHECKSUM_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", "PhotoEditor-GaRNet")
            }
            return try {
                val content = connection.inputStream.bufferedReader().use { it.readText() }
                val checksum = content.trim().substringBefore(Regex("\\s"))
                require(checksum.matches(Regex("[0-9a-fA-F]{64}"))) {
                    "GaRNet checksum metadata is invalid"
                }
                checksum.lowercase()
            } finally {
                connection.disconnect()
            }
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    /**
     * Reconstructs only OCR-selected character cells. GaRNet receives one RGB image plus
     * a binary text-box mask, exactly as in its reference inference pipeline.
     */
    fun eraseRectangles(
        image: ImageBitmap,
        rectangles: List<IntRect>,
    ): EraserPatch {
        require(rectangles.isNotEmpty()) { "No text regions were selected" }

        val source = image.asAndroidBitmap()
        require(!source.isRecycled && source.width > 0 && source.height > 0) {
            "The source image is invalid"
        }

        val validRectangles = rectangles.mapNotNull { rect ->
            val left = rect.left.coerceIn(0, source.width - 1)
            val top = rect.top.coerceIn(0, source.height - 1)
            val right = rect.right.coerceIn(left + 1, source.width)
            val bottom = rect.bottom.coerceIn(top + 1, source.height)
            if (right > left && bottom > top) IntRect(left, top, right, bottom) else null
        }
        require(validRectangles.isNotEmpty()) { "No valid text regions were selected" }

        val glyphHeight = validRectangles.maxOf { it.height }
        val margin = max(CONTEXT_MARGIN, (glyphHeight * 2f).roundToInt())
        val left = (validRectangles.minOf { it.left } - margin).coerceIn(0, source.width - 1)
        val top = (validRectangles.minOf { it.top } - margin).coerceIn(0, source.height - 1)
        val right = (validRectangles.maxOf { it.right } + margin).coerceIn(left + 1, source.width)
        val bottom = (validRectangles.maxOf { it.bottom } + margin).coerceIn(top + 1, source.height)

        val patchWidth = right - left
        val patchHeight = bottom - top
        require(patchWidth.toLong() * patchHeight.toLong() <= MAX_PATCH_PIXELS) {
            "The selected text area is too large. Select nearby characters and try again."
        }

        val maskBitmap = Bitmap.createBitmap(
            patchWidth,
            patchHeight,
            Bitmap.Config.ARGB_8888,
        )
        var sourceCrop: Bitmap? = null
        var scaledImage: Bitmap? = null
        var scaledMask: Bitmap? = null
        var generatedBitmap: Bitmap? = null
        var fullGeneratedBitmap: Bitmap? = null

        try {
            val maskCanvas = AndroidCanvas(maskBitmap)
            val maskPaint = Paint().apply {
                color = android.graphics.Color.WHITE
                style = Paint.Style.FILL
                isAntiAlias = false
            }
            validRectangles.forEach { rect ->
                maskCanvas.drawRect(
                    RectF(
                        (rect.left - left).toFloat(),
                        (rect.top - top).toFloat(),
                        (rect.right - left).toFloat(),
                        (rect.bottom - top).toFloat(),
                    ),
                    maskPaint,
                )
            }

            val crop = Bitmap.createBitmap(source, left, top, patchWidth, patchHeight)
            sourceCrop = crop
            val inferenceImage = Bitmap.createScaledBitmap(crop, INPUT_SIZE, INPUT_SIZE, true)
            if (inferenceImage !== crop) scaledImage = inferenceImage
            val inferenceMask = Bitmap.createScaledBitmap(maskBitmap, INPUT_SIZE, INPUT_SIZE, false)
            if (inferenceMask !== maskBitmap) scaledMask = inferenceMask

            val inputPixelCount = INPUT_SIZE * INPUT_SIZE
            val planeSize = inputPixelCount
            val imagePixels = IntArray(inputPixelCount)
            val maskPixels = IntArray(inputPixelCount)
            inferenceImage.getPixels(
                imagePixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE,
            )
            inferenceMask.getPixels(
                maskPixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE,
            )

            // GaRNet reference preprocessing: RGB in [-1, 1], followed by a 0/1 mask.
            val input = FloatArray(planeSize * 4)
            for (index in 0 until inputPixelCount) {
                val pixel = imagePixels[index]
                input[index] = (((pixel ushr 16) and 0xFF) / 127.5f) - 1f
                input[planeSize + index] = (((pixel ushr 8) and 0xFF) / 127.5f) - 1f
                input[planeSize * 2 + index] = ((pixel and 0xFF) / 127.5f) - 1f
                input[planeSize * 3 + index] =
                    if ((maskPixels[index] ushr 24) > 127) 1f else 0f
            }

            val inputTensor = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(input),
                longArrayOf(1, 4, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()),
            )
            val result = try {
                session.run(mapOf("input" to inputTensor))
            } finally {
                inputTensor.close()
            }

            val output = try {
                val tensor = result.get("output")
                    .orElseThrow { IllegalStateException("GaRNet output is missing") } as? OnnxTensor
                    ?: error("GaRNet output is not a tensor")
                val buffer = tensor.floatBuffer.duplicate().apply { rewind() }
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            } finally {
                result.close()
            }

            require(output.size >= planeSize * 3) {
                "GaRNet returned an incomplete image"
            }

            val generatedPixels = IntArray(inputPixelCount)
            for (index in 0 until inputPixelCount) {
                val red = (((output[index].coerceIn(-1f, 1f) + 1f) * 127.5f)
                    .roundToInt()).coerceIn(0, 255)
                val green = (((output[planeSize + index].coerceIn(-1f, 1f) + 1f) * 127.5f)
                    .roundToInt()).coerceIn(0, 255)
                val blue = (((output[planeSize * 2 + index].coerceIn(-1f, 1f) + 1f) * 127.5f)
                    .roundToInt()).coerceIn(0, 255)
                generatedPixels[index] = android.graphics.Color.rgb(red, green, blue)
            }

            val generated = Bitmap.createBitmap(
                INPUT_SIZE,
                INPUT_SIZE,
                Bitmap.Config.ARGB_8888,
            )
            generatedBitmap = generated
            generated.setPixels(generatedPixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

            val fullGenerated = Bitmap.createScaledBitmap(
                generated,
                patchWidth,
                patchHeight,
                true,
            )
            if (fullGenerated !== generated) fullGeneratedBitmap = fullGenerated

            val repairedPatch = Bitmap.createBitmap(
                patchWidth,
                patchHeight,
                Bitmap.Config.ARGB_8888,
            )
            val originalRow = IntArray(patchWidth)
            val generatedRow = IntArray(patchWidth)
            val maskRow = IntArray(patchWidth)
            val outputRow = IntArray(patchWidth)

            for (y in 0 until patchHeight) {
                source.getPixels(originalRow, 0, patchWidth, left, top + y, patchWidth, 1)
                fullGenerated.getPixels(generatedRow, 0, patchWidth, 0, y, patchWidth, 1)
                maskBitmap.getPixels(maskRow, 0, patchWidth, 0, y, patchWidth, 1)
                for (x in 0 until patchWidth) {
                    outputRow[x] = if ((maskRow[x] ushr 24) > 127) {
                        generatedRow[x]
                    } else {
                        originalRow[x]
                    }
                }
                repairedPatch.setPixels(outputRow, 0, patchWidth, 0, y, patchWidth, 1)
            }

            return EraserPatch(repairedPatch.asImageBitmap(), IntOffset(left, top))
        } finally {
            sourceCrop?.takeIf { it !== source && !it.isRecycled }?.recycle()
            scaledImage?.takeIf { !it.isRecycled }?.recycle()
            scaledMask?.takeIf { !it.isRecycled }?.recycle()
            generatedBitmap?.takeIf { !it.isRecycled }?.recycle()
            fullGeneratedBitmap?.takeIf { !it.isRecycled }?.recycle()
            if (!maskBitmap.isRecycled) maskBitmap.recycle()
        }
    }

    override fun close() {
        session.close()
    }
}
