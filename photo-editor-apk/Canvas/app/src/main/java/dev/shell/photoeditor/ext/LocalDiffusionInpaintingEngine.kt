/*
 * Local SD1.5 NPU inpainting adapter.
 * The native executable and QNN runtime are packaged by build-photo-editor.yml
 * from Local Dream; only the inpainting request path is exposed to the editor.
 */

package dev.shell.photoeditor.ext

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect as AndroidRect
import android.graphics.RectF
import android.os.StatFs
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import dev.shell.photoeditor.models.TextCharacterSnapshot
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import org.json.JSONObject

data class GeneratedInpaintingPatch(
    val bitmap: ImageBitmap,
    val offset: IntOffset,
)

/**
 * Starts the bundled SD1.5 QNN backend only for an explicit replacement action.
 * One backend process serves the whole selected-character batch and is destroyed
 * by close(); nothing is kept alive while the editor is idle.
 */
class LocalDiffusionInpaintingEngine private constructor(
    private val process: Process,
    private val port: Int,
    private val logFile: File,
) : Closeable {

    suspend fun inpaintCharacters(
        sourceImage: ImageBitmap,
        snapshots: List<TextCharacterSnapshot>,
        replacements: List<String>,
        onProgress: suspend (String) -> Unit = {},
    ): GeneratedInpaintingPatch {
        require(snapshots.isNotEmpty()) { "No characters selected" }
        require(snapshots.size == replacements.size) { "Replacement count mismatch" }

        val source = sourceImage.asAndroidBitmap()
        val unionLeft = snapshots.minOf { it.bounds.left }.coerceIn(0, source.width - 1)
        val unionTop = snapshots.minOf { it.bounds.top }.coerceIn(0, source.height - 1)
        val unionRight = snapshots.maxOf { it.bounds.right }.coerceIn(unionLeft + 1, source.width)
        val unionBottom = snapshots.maxOf { it.bounds.bottom }.coerceIn(unionTop + 1, source.height)
        val patchWidth = unionRight - unionLeft
        val patchHeight = unionBottom - unionTop
        val patch = Bitmap.createBitmap(patchWidth, patchHeight, Bitmap.Config.ARGB_8888)
        val patchCanvas = Canvas(patch)
        val sourcePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        patchCanvas.drawBitmap(
            source,
            AndroidRect(unionLeft, unionTop, unionRight, unionBottom),
            AndroidRect(0, 0, patchWidth, patchHeight),
            sourcePaint,
        )

        try {
            snapshots.forEachIndexed { index, snapshot ->
                onProgress("正在生成第 ${index + 1}/${snapshots.size} 个字符…")
                val target = AndroidRect(
                    snapshot.bounds.left.coerceIn(0, source.width - 1),
                    snapshot.bounds.top.coerceIn(0, source.height - 1),
                    snapshot.bounds.right.coerceIn(1, source.width),
                    snapshot.bounds.bottom.coerceIn(1, source.height),
                )
                require(target.width() > 0 && target.height() > 0) { "Selected character area is empty" }

                val cropSide = minOf(
                    source.width,
                    source.height,
                    maxOf(256, maxOf(target.width(), target.height()) * 7),
                )
                require(cropSide >= maxOf(target.width(), target.height())) {
                    "所选字符范围大于当前图像可用的局部重绘区域"
                }
                val centerX = (target.left + target.right) / 2
                val centerY = (target.top + target.bottom) / 2
                val cropLeft = (centerX - cropSide / 2).coerceIn(0, source.width - cropSide)
                val cropTop = (centerY - cropSide / 2).coerceIn(0, source.height - cropSide)

                val inputBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
                val maskBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
                var generatedBitmap: Bitmap? = null
                try {
                    Canvas(inputBitmap).drawBitmap(
                        source,
                        AndroidRect(cropLeft, cropTop, cropLeft + cropSide, cropTop + cropSide),
                        AndroidRect(0, 0, INPUT_SIZE, INPUT_SIZE),
                        sourcePaint,
                    )
                    maskBitmap.eraseColor(android.graphics.Color.BLACK)
                    val scale = INPUT_SIZE.toFloat() / cropSide
                    val maskRect = RectF(
                        (target.left - cropLeft) * scale,
                        (target.top - cropTop) * scale,
                        (target.right - cropLeft) * scale,
                        (target.bottom - cropTop) * scale,
                    )
                    Canvas(maskBitmap).drawRect(
                        maskRect,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = android.graphics.Color.WHITE
                            style = Paint.Style.FILL
                        },
                    )

                    val prompt = buildCharacterPrompt(snapshot, replacements[index])
                    generatedBitmap = requestInpaint(inputBitmap, maskBitmap, prompt)

                    // Apply generated pixels strictly inside the selected character cell.
                    // The surrounding source pixels, including adjacent glyphs, are never drawn over.
                    val save = patchCanvas.save()
                    patchCanvas.clipRect(
                        target.left - unionLeft,
                        target.top - unionTop,
                        target.right - unionLeft,
                        target.bottom - unionTop,
                    )
                    patchCanvas.drawBitmap(
                        generatedBitmap,
                        null,
                        RectF(
                            cropLeft - unionLeft.toFloat(),
                            cropTop - unionTop.toFloat(),
                            cropLeft + cropSide - unionLeft.toFloat(),
                            cropTop + cropSide - unionTop.toFloat(),
                        ),
                        Paint(Paint.FILTER_BITMAP_FLAG),
                    )
                    patchCanvas.restoreToCount(save)
                } finally {
                    inputBitmap.recycle()
                    maskBitmap.recycle()
                    generatedBitmap?.recycle()
                }
            }

            onProgress("字符生成完成")
            return GeneratedInpaintingPatch(patch.asImageBitmap(), IntOffset(unionLeft, unionTop))
        } catch (error: Throwable) {
            patch.recycle()
            throw error
        }
    }

    private fun requestInpaint(image: Bitmap, mask: Bitmap, prompt: String): Bitmap {
        val imageBytes = ByteArrayOutputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Unable to encode source crop" }
            output.toByteArray()
        }
        val maskBytes = ByteArrayOutputStream().use { output ->
            check(mask.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Unable to encode character mask" }
            output.toByteArray()
        }

        val request = JSONObject().apply {
            put("prompt", prompt)
            put(
                "negative_prompt",
                "extra characters, multiple characters, unreadable text, misspelled text, " +
                    "handwriting, calligraphy, watermark, text outside the selected area",
            )
            put("width", INPUT_SIZE)
            put("height", INPUT_SIZE)
            put("steps", 20)
            put("cfg", 7.0)
            put("scheduler", "dpm")
            put("denoise_strength", 1.0)
            put("image", Base64.encodeToString(imageBytes, Base64.NO_WRAP))
            put("mask", Base64.encodeToString(maskBytes, Base64.NO_WRAP))
            put("output_format", "png")
        }

        val connection = (URL("http://127.0.0.1:$port/generate").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30_000
            readTimeout = 900_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
        }

        try {
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(request.toString()) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = (connection.errorStream ?: connection.inputStream)
                    .bufferedReader().use { it.readText().take(1200) }
                throw IllegalStateException("本地重绘引擎请求失败 ($status): $detail")
            }

            var resultImage: String? = null
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.substringAfter("data:").trim()
                    if (payload.isEmpty()) continue
                    val event = JSONObject(payload)
                    when (event.optString("type")) {
                        "complete" -> {
                            resultImage = event.optString("image").takeIf { it.isNotBlank() }
                            break
                        }
                        "error" -> throw IllegalStateException(
                            event.optString("message", "本地生成模型返回错误"),
                        )
                    }
                }
            }

            val encoded = resultImage ?: error("本地重绘引擎没有返回生成图像")
            val decoded = Base64.decode(encoded, Base64.DEFAULT)
            return BitmapFactoryCompat.decode(decoded)
                ?: error("无法解码本地生成结果")
        } finally {
            connection.disconnect()
        }
    }

    override fun close() {
        runCatching {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
        }
        runCatching { logFile.delete() }
    }

    private fun buildCharacterPrompt(snapshot: TextCharacterSnapshot, replacement: String): String {
        val argb = snapshot.textColor.toArgb()
        val red = ((argb shr 16) and 0xFF).toInt()
        val green = ((argb shr 8) and 0xFF).toInt()
        val blue = (argb and 0xFF).toInt()
        val color = "#%02X%02X%02X".format(red, green, blue)
        val weight = if (snapshot.typefaceStyle and android.graphics.Typeface.BOLD != 0) {
            "bold"
        } else {
            "regular"
        }
        val family = snapshot.fontFamily.ifBlank { "the same font as neighboring characters" }
        return "Inpaint exactly one printed text character. The new character must read exactly " +
            "\"$replacement\". Replace the old character \"${snapshot.originalText}\" only. " +
            "Match the unmasked neighboring printed characters: font family $family, $weight weight, " +
            "ink color $color, similar stroke thickness, size and baseline. Preserve the same paper, " +
            "texture, lighting and document layout. Do not add any other marks or characters."
    }

    companion object {
        private const val INPUT_SIZE = 512
        private const val MODEL_ASSET = "models/inpaint/AbsoluteReality_qnn2.28_min.zip"
        private const val MODEL_VERSION = "absolute-reality-qnn2.28-min-v1"
        private val MODEL_FILES = listOf(
            "tokenizer.json",
            "clip_v2.mnn",
            "pos_emb.bin",
            "token_emb.bin",
            "unet.bin",
            "vae_encoder.bin",
            "vae_decoder.bin",
        )

        suspend fun create(context: Context): LocalDiffusionInpaintingEngine =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val app = context.applicationContext
                val nativeDir = File(app.applicationInfo.nativeLibraryDir)
                val executable = File(nativeDir, "libstable_diffusion_core.so")
                check(executable.isFile) { "APK 缺少 SD1.5 NPU 推理引擎" }
                executable.setExecutable(true, false)

                val modelDir = File(app.filesDir, "generative_inpaint/absolute_reality")
                prepareModel(app, modelDir)
                val runtimeDir = prepareQnnRuntime(app)

                val port = ServerSocket(0).use { it.localPort }
                val logFile = File(app.cacheDir, "local-inpaint-backend.log")
                logFile.delete()
                val command = listOf(
                    executable.absolutePath,
                    "--type",
                    "sd15npu",
                    "--model_dir",
                    modelDir.absolutePath,
                    "--lib_dir",
                    runtimeDir.absolutePath,
                    "--port",
                    port.toString(),
                )
                val environment = mapOf(
                    "LD_LIBRARY_PATH" to listOf(
                        runtimeDir.absolutePath,
                        nativeDir.absolutePath,
                        "/system/lib64",
                        "/vendor/lib64",
                        "/vendor/lib64/egl",
                    ).joinToString(":"),
                    "DSP_LIBRARY_PATH" to runtimeDir.absolutePath,
                )
                val process = ProcessBuilder(command).apply {
                    directory(nativeDir)
                    redirectErrorStream(true)
                    redirectOutput(logFile)
                    environment().putAll(environment)
                }.start()

                try {
                    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
                    var ready = false
                    while (System.nanoTime() < deadline) {
                        check(process.isAlive) {
                            "本地 NPU 引擎启动失败：${readLogTail(logFile)}"
                        }
                        val connection = runCatching {
                            (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection)
                                .apply {
                                    connectTimeout = 800
                                    readTimeout = 800
                                }
                        }.getOrNull()
                        if (connection != null) {
                            ready = try {
                                connection.responseCode == 200
                            } catch (_: Exception) {
                                false
                            } finally {
                                connection.disconnect()
                            }
                        }
                        if (ready) break
                        Thread.sleep(400)
                    }
                    check(ready) {
                        "本地 NPU 引擎启动超时：${readLogTail(logFile)}"
                    }
                    LocalDiffusionInpaintingEngine(process, port, logFile)
                } catch (error: Throwable) {
                    runCatching {
                        process.destroy()
                        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
                    }
                    logFile.delete()
                    throw error
                }
            }

        private fun prepareModel(context: Context, destination: File) {
            val marker = File(destination, ".installed")
            if (marker.isFile && marker.readText() == MODEL_VERSION &&
                MODEL_FILES.all { File(destination, it).let { file -> file.isFile && file.length() > 0L } }
            ) return

            val requiredSpace = 1_400_000_000L
            val available = StatFs(context.filesDir.absolutePath).availableBytes
            check(available >= requiredSpace) {
                "首次解压本地生成模型至少需要约 1.4 GB 可用空间"
            }

            destination.deleteRecursively()
            check(destination.mkdirs()) { "无法创建本地模型目录" }
            try {
                context.assets.open(MODEL_ASSET).buffered().use { raw ->
                    ZipInputStream(raw).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (!entry.isDirectory) {
                                val name = entry.name.substringAfterLast('/')
                                if (name in MODEL_FILES) {
                                    val output = File(destination, name)
                                    output.outputStream().buffered().use { stream ->
                                        zip.copyTo(stream)
                                    }
                                }
                            }
                            zip.closeEntry()
                        }
                    }
                }
                val missing = MODEL_FILES.filter {
                    !File(destination, it).let { file -> file.isFile && file.length() > 0L }
                }
                check(missing.isEmpty()) {
                    "APK 内模型文件不完整：${missing.joinToString()}"
                }
                marker.writeText(MODEL_VERSION)
            } catch (error: Throwable) {
                destination.deleteRecursively()
                throw error
            }
        }

        private fun prepareQnnRuntime(context: Context): File {
            val runtime = File(context.filesDir, "generative_inpaint/qnn_runtime")
            val marker = File(runtime, ".runtime-v2.51")
            val assets = context.assets.list("inpaint/qnnlibs").orEmpty()
            check(assets.isNotEmpty()) { "APK 缺少 Qualcomm QNN 运行库" }

            if (marker.isFile && assets.all { File(runtime, it).isFile && File(runtime, it).length() > 0L }) {
                return runtime
            }
            runtime.deleteRecursively()
            check(runtime.mkdirs()) { "无法创建 QNN 运行库目录" }
            assets.forEach { name ->
                context.assets.open("inpaint/qnnlibs/$name").buffered().use { input ->
                    File(runtime, name).outputStream().buffered().use { output ->
                        input.copyTo(output)
                    }
                }
                File(runtime, name).setReadable(true, true)
                File(runtime, name).setExecutable(true, true)
            }
            marker.writeText("2.51.0.260929")
            return runtime
        }

        private fun readLogTail(file: File): String =
            runCatching {
                file.readLines().takeLast(18).joinToString("\n").takeLast(1800)
            }.getOrDefault("无引擎日志")

        private object BitmapFactoryCompat {
            fun decode(bytes: ByteArray): Bitmap? =
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }
}
