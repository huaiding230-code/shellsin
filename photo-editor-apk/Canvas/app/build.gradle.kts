import java.io.File
import java.net.URL
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.util.Base64


/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.chaquo.python")
}

abstract class AssembleGptReferencePayloadsTask : DefaultTask() {
    @get:InputDirectory
    abstract val partsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun assemble() {
        val parts = partsDir.get().asFile
        val output = outputDir.get().asFile
        output.deleteRecursively()
        check(output.mkdirs() || output.isDirectory)

        fun assembleAsset(prefix: String, count: Int, fileName: String) {
            val encoded = buildString {
                repeat(count) { index ->
                    val part = parts.resolve("${prefix}${index.toString().padStart(2, '0')}.b64")
                    check(part.isFile && part.length() > 0L) {
                        "GPT reference payload part is missing: $part"
                    }
                    append(part.readText(Charsets.US_ASCII).trim())
                }
            }
            val bytes = Base64.getDecoder().decode(encoded)
            check(bytes.isNotEmpty()) { "GPT reference payload is empty: $fileName" }
            output.resolve(fileName).writeBytes(bytes)
        }

        assembleAsset("engine_", 7, "gpt_style_redraw_engine.py.xz")
        val generatedFontBundle = project.file("src/main/assets/gpt_style_fonts_v044_subset.zip")
        if (generatedFontBundle.isFile && generatedFontBundle.length() > 0L) {
            generatedFontBundle.copyTo(output.resolve("gpt_style_fonts_v044_subset.zip"), overwrite = true)
        } else {
            assembleAsset("fonts_", 6, "gpt_style_fonts_v044_subset.zip")
        }
        assembleAsset("adapter_", 1, "gpt_android_reference_adapter.py.xz")
    }
}

abstract class PrepareChaquopyLibcxxTask : DefaultTask() {
    @get:InputDirectory
    abstract val requirementsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copyRuntime() {
        val requirements = requirementsDir.get().asFile
        val output = outputDir.get().asFile
        output.deleteRecursively()
        for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
            val source = requirements.resolve("$abi/chaquopy/lib/libc++_shared.so")
            check(source.isFile && source.length() > 0L) {
                "Chaquopy libc++ runtime is missing for $abi: $source"
            }
            val destination = output.resolve("$abi/libc++_shared.so")
            check(destination.parentFile.mkdirs() || destination.parentFile.isDirectory)
            source.copyTo(destination, overwrite = true)
        }
    }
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
            if (providers.gradleProperty("includeX86TestAbi").orNull == "true") {
                abiFilters += "x86_64"
            }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    packaging {
        jniLibs {
            // The generated Chaquopy runtime copy must win over the older OpenCV AAR copy.
            pickFirsts += "**/libc++_shared.so"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2/",
            )
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central")
        }
    }
}

val assembleGptReferencePayloads = tasks.register<AssembleGptReferencePayloadsTask>(
    "assembleGptReferencePayloads",
) {
    partsDir.set(layout.projectDirectory.dir("src/main/assets/gpt_reference_parts"))
    outputDir.set(layout.buildDirectory.dir("generated/gpt-reference-assets"))
}


chaquopy {
    defaultConfig {
        version = "3.10"
        pip {
            install("numpy")
            install("opencv-python-headless==4.5.1.48")
            install("Pillow==10.4.0")
        }
    }
    sourceSets {
        getByName("main") {
            // Use the same Python source file as the local reference script.
            srcDir("../scripts")
        }
    }
}

// The OpenCV AAR bundles an older libc++_shared.so which lacks symbols required by
// Chaquopy's cv2 wheel. Package Chaquopy's matching runtime as the app-level copy.
androidComponents.onVariants { variant ->
    val variantName = variant.name
    val capitalizedVariant = variantName.replaceFirstChar { it.uppercase() }
    val copyChaquopyLibcxx = tasks.register<PrepareChaquopyLibcxxTask>(
        "prepare${capitalizedVariant}ChaquopyLibcxx",
    ) {
        dependsOn("install${capitalizedVariant}PythonRequirements")
        requirementsDir.set(layout.buildDirectory.dir("python/pip/$variantName"))
        outputDir.set(layout.buildDirectory.dir("generated/chaquopy-libcxx/$variantName"))
    }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
        copyChaquopyLibcxx,
        PrepareChaquopyLibcxxTask::outputDir,
    )
    variant.sources.assets?.addGeneratedSourceDirectory(
        assembleGptReferencePayloads,
        AssembleGptReferencePayloadsTask::outputDir,
    )
}

dependencies {
    implementation(project(":ppocr-sdk"))
    implementation(libs.opencv.android)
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

val downloadLaMaLicense = tasks.register("downloadLaMaLicense") {
    val licenseFile = layout.projectDirectory.file("src/main/assets/licenses/LaMa-APACHE-2.0.txt").asFile
    outputs.file(licenseFile)
    outputs.upToDateWhen { licenseFile.isFile && licenseFile.length() >= 5000L }

    doLast {
        if (!licenseFile.isFile || licenseFile.length() < 5000L) {
            licenseFile.parentFile.mkdirs()
            val temporary = File(licenseFile.parentFile, licenseFile.name + ".part")
            temporary.delete()
            URL("https://huggingface.co/AUXOUT-TEAM/agit-lama-inpainting/resolve/main/LICENSE?download=true")
                .openConnection().apply {
                    connectTimeout = 30_000
                    readTimeout = 300_000
                    setRequestProperty("User-Agent", "Canvas-LaMa-License")
                }.getInputStream().buffered().use { input ->
                    temporary.outputStream().buffered().use { output -> input.copyTo(output) }
                }
            require(temporary.isFile && temporary.length() >= 5000L) {
                "Downloaded LaMa license is missing or incomplete"
            }
            licenseFile.delete()
            check(temporary.renameTo(licenseFile)) {
                "Unable to place the LaMa license file"
            }
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(downloadLaMaLicense, assembleGptReferencePayloads)
}
