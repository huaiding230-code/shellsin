/*
 * SPDX-FileCopyrightText: The Photo Editor Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.models

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Installs verified model files from the separately downloaded GitHub ZIP artifacts.
 * Only explicitly pinned model filenames are extracted; archive paths are never written directly.
 */
object ModelPackageImporter {
    private data class ModelSpec(
        val sha256: String?,
        val minimumBytes: Long,
        val maximumBytes: Long = 160L * 1024L * 1024L,
        val expectedBytes: Long? = null,
    )

    private val modelSpecs = mapOf(
        "ocr_det.onnx" to ModelSpec(
            sha256 = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
            minimumBytes = 5_000_000L,
        ),
        "ocr_rec.onnx" to ModelSpec(
            sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
            minimumBytes = 10_000_000L,
        ),
        "ocr_rec.yml" to ModelSpec(
            sha256 = "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1",
            minimumBytes = 10_000L,
        ),
        "lama_fp16w.onnx" to ModelSpec(
            sha256 = "3000bc2ada170e1a4dc5b1926c9a7cefc3bf66892069cbf7e2a2736cb3ccf84a",
            minimumBytes = 100_000_000L,
            maximumBytes = 110_000_000L,
        ),
        "garnet_512.onnx" to ModelSpec(
            sha256 = "1718dcacb8c3f406c57f617a531f0cbaeeccd7083b7dfabc7df4fd6d077601d0",
            minimumBytes = 20_000_000L,
        ),
        "fontgpt_v2.6_fp32.onnx" to ModelSpec(
            sha256 = "be3dc0b307bde54c6779a8958dd61a0fb3d3c94d22249f639ffd2dfb94dfbc07",
            // GitHub displays this artifact as about 627 MiB; validate exact bytes and SHA-256 below.
            minimumBytes = 1_000_000L,
            maximumBytes = 700_000_000L,
            expectedBytes = 658_333_215L,
        ),
        "fontgpt_v2.6_runtime_metadata.json" to ModelSpec(
            sha256 = null,
            minimumBytes = 10_000L,
            maximumBytes = 2_000_000L,
        ),
    )

    suspend fun importPackages(context: Context, uris: List<Uri>): List<String> =
        withContext(Dispatchers.IO) {
            require(uris.isNotEmpty()) { "没有选择模型压缩包。" }

            val stagingDirectory = File(
                context.cacheDir,
                "model-import-${System.nanoTime()}",
            )
            check(stagingDirectory.mkdirs()) {
                "无法创建模型导入临时目录。"
            }

            try {
                val stagedFiles = linkedMapOf<String, File>()

                for (uri in uris) {
                    val source = context.contentResolver.openInputStream(uri)
                        ?: error("无法读取所选压缩包：$uri")

                    var foundInArchive = 0
                    ZipInputStream(BufferedInputStream(source)).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (!entry.isDirectory) {
                                val normalizedName = entry.name.replace('\\', '/')
                                val fileName = normalizedName.substringAfterLast('/')
                                val spec = modelSpecs[fileName]
                                if (spec != null) {
                                    check(fileName !in stagedFiles) {
                                        "所选压缩包中重复包含模型文件：$fileName"
                                    }

                                    val stagedFile = File(stagingDirectory, fileName)
                                    val digest = MessageDigest.getInstance("SHA-256")
                                    var totalBytes = 0L

                                    BufferedOutputStream(FileOutputStream(stagedFile)).use { output ->
                                        val buffer = ByteArray(256 * 1024)
                                        while (true) {
                                            val count = zip.read(buffer)
                                            if (count < 0) break
                                            totalBytes += count
                                            require(totalBytes <= spec.maximumBytes) {
                                                "$fileName 解压后超过允许大小。"
                                            }
                                            digest.update(buffer, 0, count)
                                            output.write(buffer, 0, count)
                                        }
                                    }

                                    require(totalBytes >= spec.minimumBytes) {
                                        "$fileName 文件不完整：$totalBytes bytes"
                                    }
                                    if (spec.expectedBytes != null) {
                                        require(totalBytes == spec.expectedBytes) {
                                            "$fileName 长度不匹配：实际 $totalBytes bytes，期望 ${spec.expectedBytes} bytes。"
                                        }
                                    }
                                    val actualHash = digest.digest()
                                        .joinToString("") { byte ->
                                            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
                                        }
                                    if (spec.sha256 != null) {
                                        require(actualHash == spec.sha256) {
                                            "$fileName SHA-256 校验失败（实际解压 $totalBytes bytes），文件可能下载不完整或版本不匹配。"
                                        }
                                    }
                                    if (fileName == "fontgpt_v2.6_runtime_metadata.json") {
                                        validateFontGptRuntimeMetadata(stagedFile)
                                    }

                                    stagedFiles[fileName] = stagedFile
                                    foundInArchive++
                                }
                            }
                            zip.closeEntry()
                        }
                    }

                    require(foundInArchive > 0) {
                        "所选压缩包中没有找到支持的模型文件：$uri"
                    }
                }

                val hasFontGptWeights = stagedFiles.containsKey("fontgpt_v2.6_fp32.onnx")
                val hasFontGptMetadata = stagedFiles.containsKey("fontgpt_v2.6_runtime_metadata.json")
                require(hasFontGptWeights == hasFontGptMetadata) {
                    "FontGPT v2.6 必须在同一导入操作中同时包含 ONNX 权重和 runtime metadata。"
                }

                val modelDirectory = ModelStorage.directory(context)

                // All selected entries are verified before replacing anything in the model folder.
                for ((fileName, stagedFile) in stagedFiles) {
                    val destination = File(modelDirectory, fileName)
                    val temporary = File(modelDirectory, ".$fileName.importing")
                    if (temporary.exists()) {
                        check(temporary.delete()) { "无法清理临时文件：${temporary.name}" }
                    }
                    stagedFile.copyTo(temporary, overwrite = true)

                    if (destination.exists()) {
                        val removed = if (destination.isDirectory) {
                            destination.deleteRecursively()
                        } else {
                            destination.delete()
                        }
                        check(removed) {
                            "无法替换旧的同名路径：${destination.absolutePath}"
                        }
                    }
                    check(temporary.renameTo(destination)) {
                        "无法安装模型文件：${destination.absolutePath}"
                    }
                }

                stagedFiles.keys.toList()
            } finally {
                stagingDirectory.deleteRecursively()
            }
        }

    private fun validateFontGptRuntimeMetadata(file: File) {
        val root = JSONObject(file.readText(Charsets.UTF_8))
        require(root.optString("model") == "FontGPT v2.6") {
            "FontGPT runtime metadata 型号不匹配。"
        }
        val config = root.getJSONObject("model_config")
        require(config.getInt("vocab_size") == 1710 &&
            config.getInt("block_size") == 2560
        ) { "FontGPT runtime metadata 的模型维度不匹配。" }

        val app = root.getJSONObject("app_runtime")
        require(app.optInt("schema_version") == 1 &&
            app.optString("tokenizer") == "scribe" &&
            app.optBoolean("pen_hop") &&
            kotlin.math.abs(app.getDouble("grid") - 1.0 / 128.0) < 1e-12 &&
            kotlin.math.abs(app.getDouble("point_quantization_unit") - 0.0005) < 1e-12
        ) { "FontGPT Scribe 运行时参数不匹配。" }

        val hopX = app.getJSONArray("hop_x")
        val hopY = app.getJSONArray("hop_y")
        require(hopX.length() == 2 && hopX.getInt(0) == -192 && hopX.getInt(1) == 447 &&
            hopY.length() == 2 && hopY.getInt(0) == -320 && hopY.getInt(1) == 223
        ) { "FontGPT HOP 坐标范围不匹配。" }

        val directions = app.getJSONArray("directions")
        require(directions.length() == 8) { "FontGPT 方向词表不完整。" }
        val merges = root.getJSONArray("walk_merges")
        require(merges.length() == 512) {
            "FontGPT BPE 合并表不完整：${merges.length()}/512。"
        }
        val tokens = root.getJSONObject("special_tokens")
        require(tokens.getInt("down") == 8 && tokens.getInt("up") == 9 &&
            tokens.getInt("pad") == 1706 && tokens.getInt("end") == 1707 &&
            tokens.getInt("word") == 1708 && tokens.getInt("bos") == 1709
        ) { "FontGPT 特殊 Token ID 不匹配。" }
    }
}
