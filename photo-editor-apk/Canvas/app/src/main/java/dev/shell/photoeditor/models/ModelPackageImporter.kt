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
import java.util.zip.CRC32
import java.util.zip.ZipFile
import org.json.JSONObject

/**
 * Installs model files from the separately downloaded GitHub ZIP artifacts.
 * Only allowlisted model filenames are extracted; archive paths are never written directly.
 */
object ModelPackageImporter {
    private data class ModelSpec(
        val minimumBytes: Long,
        val maximumBytes: Long = 160L * 1024L * 1024L,
    )

    private val modelSpecs = mapOf(
        "ocr_det.onnx" to ModelSpec(
            minimumBytes = 5_000_000L,
        ),
        "ocr_rec.onnx" to ModelSpec(
            minimumBytes = 10_000_000L,
        ),
        "ocr_rec.yml" to ModelSpec(
            minimumBytes = 10_000L,
        ),
        "lama_fp16w.onnx" to ModelSpec(
            minimumBytes = 100_000_000L,
            maximumBytes = 110_000_000L,
        ),
        "garnet_512.onnx" to ModelSpec(
            minimumBytes = 20_000_000L,
        ),
        "fontgpt_v2.6_fp32.onnx" to ModelSpec(
            // No build-specific file-size threshold: ZIP size and CRC are checked against this archive.
            minimumBytes = 1L,
            maximumBytes = 700_000_000L,
        ),
        "fontgpt_v2.6_fp32_prefill.onnx" to ModelSpec(
            minimumBytes = 1L,
            maximumBytes = 256_000_000L,
        ),
        "fontgpt_v2.6_fp32_decode.onnx" to ModelSpec(
            minimumBytes = 1L,
            maximumBytes = 256_000_000L,
        ),
        "fontgpt_v2.6_fp32.weights" to ModelSpec(
            minimumBytes = 400_000_000L,
            maximumBytes = 700_000_000L,
        ),
        "fontgpt_v2.6_runtime_metadata.json" to ModelSpec(
            minimumBytes = 1L,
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

                for ((archiveIndex, uri) in uris.withIndex()) {
                    // Stage the complete ZIP first, then use its central directory to read each
                    // large model entry. This avoids relying on sequential entry-boundary handling
                    // for a 627 MiB FontGPT file.
                    val archiveFile = File(stagingDirectory, "selected-package-$archiveIndex.zip")
                    val source = context.contentResolver.openInputStream(uri)
                        ?: error("无法读取所选压缩包：$uri")
                    source.use { input ->
                        BufferedOutputStream(FileOutputStream(archiveFile)).use { output ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count > 0) output.write(buffer, 0, count)
                            }
                        }
                    }
                    require(archiveFile.isFile && archiveFile.length() > 0L) {
                        "所选模型压缩包为空：$uri"
                    }

                    var foundInArchive = 0
                    ZipFile(archiveFile).use { zip ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            if (!entry.isDirectory) {
                                val normalizedName = entry.name.replace('\\', '/')
                                val fileName = normalizedName.substringAfterLast('/')
                                val spec = modelSpecs[fileName]
                                if (spec != null) {
                                    check(fileName !in stagedFiles) {
                                        "所选压缩包中重复包含模型文件：$fileName"
                                    }

                                    val stagedFile = File(stagingDirectory, fileName)
                                    val crc = CRC32()
                                    var totalBytes = 0L

                                    zip.getInputStream(entry).use { input ->
                                        BufferedOutputStream(FileOutputStream(stagedFile)).use { output ->
                                            val buffer = ByteArray(1024 * 1024)
                                            while (true) {
                                                val count = input.read(buffer)
                                                if (count < 0) break
                                                if (count == 0) continue
                                                totalBytes += count
                                                require(totalBytes <= spec.maximumBytes) {
                                                    "$fileName 解压后超过允许大小。"
                                                }
                                                crc.update(buffer, 0, count)
                                                output.write(buffer, 0, count)
                                            }
                                        }
                                    }

                                    // Validate against this ZIP's own central-directory record,
                                    // not a SHA pinned to a previous model build.
                                    if (entry.size >= 0L) {
                                        require(totalBytes == entry.size) {
                                            "$fileName ZIP 条目长度不匹配：目录记录 " + entry.size + " bytes，实际读取 " + totalBytes + " bytes。"
                                        }
                                    }
                                    if (entry.crc >= 0L) {
                                        require(crc.value == entry.crc) {
                                            "$fileName ZIP CRC 校验失败，压缩包数据不完整。"
                                        }
                                    }
                                    require(totalBytes >= spec.minimumBytes) {
                                        "$fileName 文件为空。"
                                    }
                                    if (fileName == "fontgpt_v2.6_runtime_metadata.json") {
                                        validateFontGptRuntimeMetadata(stagedFile)
                                    }

                                    stagedFiles[fileName] = stagedFile
                                    foundInArchive++
                                }
                            }
                        }
                    }
                    check(archiveFile.delete()) {
                        "无法清理模型压缩包临时文件：" + archiveFile.name
                    }

                    require(foundInArchive > 0) {
                        "所选压缩包中没有找到支持的模型文件：$uri"
                    }
                }

                val cacheModelFiles = setOf(
                    "fontgpt_v2.6_fp32_prefill.onnx",
                    "fontgpt_v2.6_fp32_decode.onnx",
                    "fontgpt_v2.6_fp32.weights",
                )
                val presentCacheFiles = cacheModelFiles.count(stagedFiles::containsKey)
                require(presentCacheFiles == 0 || presentCacheFiles == cacheModelFiles.size) {
                    "FontGPT v2.6 KV-cache 模型包不完整：必须同时包含 prefill、decode 和共享权重文件。"
                }
                val hasFontGptWeights =
                    stagedFiles.containsKey("fontgpt_v2.6_fp32.onnx") ||
                        presentCacheFiles == cacheModelFiles.size
                val hasFontGptMetadata = stagedFiles.containsKey("fontgpt_v2.6_runtime_metadata.json")
                require(hasFontGptWeights == hasFontGptMetadata) {
                    "FontGPT v2.6 必须在同一导入操作中包含完整模型权重（KV-cache 文件组或旧版 FP32 图）和 runtime metadata。"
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
