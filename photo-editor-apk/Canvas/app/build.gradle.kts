import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseStorePath = providers.gradleProperty("release.storeFile").orNull
val releaseStorePassword = providers.gradleProperty("release.storePassword").orNull
val releaseKeyAlias = providers.gradleProperty("release.keyAlias").orNull
val releaseKeyPassword = providers.gradleProperty("release.keyPassword").orNull
val appVersionCode = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull() ?: 3
val appVersionName = providers.gradleProperty("appVersionName").orNull ?: "1.0.2"

android {
    namespace = "dev.shell.photoeditor"
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }

    signingConfigs {
        create("release") {
            storeFile = releaseStorePath?.let { file(it) }
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    defaultConfig {
        applicationId = "dev.shell.photoeditor"
        minSdk = 36
        targetSdk = 37
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        versionCode = appVersionCode
        versionName = appVersionName
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

        debug {
            applicationIdSuffix = ".dev"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        noCompress += "zip"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":ppocr-sdk"))
    implementation(libs.onnxruntime.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

val downloadLaMaInpaintingModel = tasks.register("downloadLaMaInpaintingModel") {
    val modelFile = layout.projectDirectory.file("src/main/assets/models/inpaint/lama_fp16w.onnx").asFile
    val licenseFile = layout.projectDirectory.file("src/main/assets/licenses/LaMa-APACHE-2.0.txt").asFile
    outputs.files(modelFile, licenseFile)
    outputs.upToDateWhen { false }

    doLast {
        val expectedSize = 102_527_873L
        val expectedSha256 = "3000bc2ada170e1a4dc5b1926c9a7cefc3bf66892069cbf7e2a2736cb3ccf84a"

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

        fun download(url: String, target: File, minimumBytes: Long) {
            target.parentFile.mkdirs()
            val temporary = File(target.parentFile, target.name + ".part")
            temporary.delete()
            val connection = URL(url).openConnection().apply {
                connectTimeout = 30_000
                readTimeout = 300_000
                setRequestProperty("User-Agent", "Canvas-LaMa-Inpainting")
            }
            connection.getInputStream().buffered().use { input ->
                temporary.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            require(temporary.isFile && temporary.length() >= minimumBytes) {
                "Downloaded file is missing or incomplete: ${target.name}"
            }
            if (target.exists()) target.delete()
            check(temporary.renameTo(target)) {
                "Unable to place downloaded file: ${target.name}"
            }
        }

        if (!modelFile.isFile || modelFile.length() != expectedSize || sha256(modelFile) != expectedSha256) {
            download(
                "https://huggingface.co/AUXOUT-TEAM/agit-lama-inpainting/resolve/main/lama_fp16w.onnx?download=true",
                modelFile,
                expectedSize,
            )
            val actual = sha256(modelFile)
            require(actual == expectedSha256) {
                "LaMa model SHA-256 mismatch: $actual"
            }
        }

        if (!licenseFile.isFile || licenseFile.length() < 5000L) {
            download(
                "https://huggingface.co/AUXOUT-TEAM/agit-lama-inpainting/resolve/main/LICENSE?download=true",
                licenseFile,
                5000L,
            )
        }
    }
}


val downloadGenerativeInpaintingModel = tasks.register("downloadGenerativeInpaintingModel") {
    val modelFile = layout.projectDirectory.file(
        "src/main/assets/models/inpaint/AbsoluteReality_qnn2.28_min.zip"
    ).asFile
    outputs.file(modelFile)
    outputs.upToDateWhen {
        if (!modelFile.isFile || modelFile.length() < 900_000_000L) {
            false
        } else {
            runCatching {
                ZipFile(modelFile).use { archive ->
                    val names = mutableSetOf<String>()
                    val entries = archive.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        names += entry.name.substringAfterLast('/')
                    }
                    listOf(
                        "tokenizer.json",
                        "clip_v2.mnn",
                        "pos_emb.bin",
                        "token_emb.bin",
                        "unet.bin",
                        "vae_encoder.bin",
                        "vae_decoder.bin",
                    ).all { it in names }
                }
            }.getOrDefault(false)
        }
    }

    doLast {
        modelFile.parentFile.mkdirs()
        val temporary = File(modelFile.parentFile, modelFile.name + ".part")
        temporary.delete()
        val connection = URL(
            "https://huggingface.co/xororz/sd-qnn/resolve/64d16039e0c3a71d3c5db1faccc090faae93cb28/" +
                "AbsoluteReality_qnn2.28_min.zip?download=true"
        ).openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 900_000
            setRequestProperty("User-Agent", "PhotoEditor-Local-Inpainting")
        }
        connection.getInputStream().buffered().use { input ->
            temporary.outputStream().buffered().use { output ->
                input.copyTo(output)
            }
        }
        require(temporary.isFile && temporary.length() >= 900_000_000L) {
            "SD1.5 NPU model download is incomplete: ${temporary.length()} bytes"
        }
        val valid = ZipFile(temporary).use { archive ->
            val names = mutableSetOf<String>()
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                names += entries.nextElement().name.substringAfterLast('/')
            }
            listOf(
                "tokenizer.json",
                "clip_v2.mnn",
                "pos_emb.bin",
                "token_emb.bin",
                "unet.bin",
                "vae_encoder.bin",
                "vae_decoder.bin",
            ).all { it in names }
        }
        require(valid) { "SD1.5 NPU model archive does not contain the required inpaint files" }
        if (modelFile.exists()) modelFile.delete()
        check(temporary.renameTo(modelFile)) { "Unable to install SD1.5 NPU model asset" }
    }
}

tasks.named("preBuild").configure {
    dependsOn(downloadLaMaInpaintingModel)
    dependsOn(downloadGenerativeInpaintingModel)
}
