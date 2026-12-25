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

/**
 * Installs verified model files from the separately downloaded GitHub ZIP artifacts.
 * Only the five expected filenames are extracted; archive paths are never written directly.
 */
object ModelPackageImporter {
    private data class ModelSpec(
        val sha256: String,
        val minimumBytes: Long,
        val maximumBytes: Long = 160L * 1024L * 1024L,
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
                                    val actualHash = digest.digest()
                                        .joinToString("") { byte ->
                                            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
                                        }
                                    require(actualHash == spec.sha256) {
                                        "$fileName 校验失败，文件可能损坏或版本不匹配。"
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

                val externalFiles = context.getExternalFilesDir(null)
                    ?: error("应用专属外部存储不可用。")
                val modelDirectory = File(externalFiles, "models")
                check(modelDirectory.isDirectory || modelDirectory.mkdirs()) {
                    "无法创建模型目录：${modelDirectory.absolutePath}"
                }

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
}
