import java.io.File
import java.net.URL

/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.chaquo.python")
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

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}


chaquopy {
    defaultConfig {
        version = "3.10"
        pip {
            install("numpy")
            install("opencv-python-headless==4.5.1.48")
        }
    }
    sourceSets {
        getByName("main") {
            // Use the same Python source file as the local reference script.
            srcDir("../scripts")
        }
    }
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
    dependsOn(downloadLaMaLicense)
}
