/*
 * PaddleOCR Android inference SDK.
 * SDK source is pinned to PaddleOCR commit 5cf92330404ea5860077b488557bdce2268e980e.
 * PP-OCRv6 Small ONNX weights are downloaded at build time from pinned model revisions.
 */

import java.io.File
import java.net.URL
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
}

val modelAssetsDir = layout.projectDirectory.dir("src/main/assets")
val downloadPpOcrModels = tasks.register("downloadPpOcrModels") {
    outputs.dir(modelAssetsDir)

    doLast {
        val root = modelAssetsDir.asFile

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun download(
            relativePath: String,
            url: String,
            minBytes: Long,
            expectedSha256: String? = null,
        ) {
            val target = File(root, relativePath)
            target.parentFile.mkdirs()

            if (target.isFile && target.length() >= minBytes) {
                val valid = expectedSha256 == null || sha256(target) == expectedSha256
                if (valid) return
                target.delete()
            }

            val temporary = File(target.parentFile, target.name + ".part")
            temporary.delete()
            val connection = URL(url).openConnection().apply {
                connectTimeout = 30_000
                readTimeout = 180_000
                setRequestProperty("User-Agent", "PhotoEditor-PP-OCRv6")
            }
            connection.getInputStream().buffered().use { input ->
                temporary.outputStream().buffered().use { output ->
                    input.copyTo(output)
                }
            }

            require(temporary.isFile && temporary.length() >= minBytes) {
                "Downloaded OCR model is missing or incomplete: $relativePath"
            }
            if (expectedSha256 != null) {
                val actual = sha256(temporary)
                require(actual == expectedSha256) {
                    "SHA-256 mismatch for $relativePath: $actual"
                }
            }
            check(temporary.renameTo(target)) {
                "Unable to place OCR model: $relativePath"
            }
        }

        download(
            "models/det/inference.onnx",
            "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det_onnx/resolve/28fe5895c24fd108c19eb3e8479f4ab385fbfc62/inference.onnx",
            minBytes = 5_000_000L,
            expectedSha256 = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
        )
        download(
            "models/rec/inference.onnx",
            "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.onnx",
            minBytes = 10_000_000L,
            expectedSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
        )
        download(
            "models/rec/inference.yml",
            "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.yml",
            minBytes = 10_000L,
            expectedSha256 = "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1",
        )
    }
}

android {
    namespace = "com.paddle.ocr"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    implementation(libs.onnxruntime.android)
    implementation(libs.opencv.android)
    implementation(libs.kotlinx.coroutines.android)
}

tasks.named("preBuild").configure {
    dependsOn(downloadPpOcrModels)
}
