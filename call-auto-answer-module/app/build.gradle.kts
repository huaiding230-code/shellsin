plugins {
    id("com.android.application")
}

val moduleBuildNumber = providers.gradleProperty("buildNumber").orElse("1").get().toInt()
val releaseStorePath = providers.gradleProperty("release.storeFile").orNull
val releaseStorePassword = providers.gradleProperty("release.storePassword").orNull
val releaseKeyAlias = providers.gradleProperty("release.keyAlias").orNull
val releaseKeyPassword = providers.gradleProperty("release.keyPassword").orNull

android {
    namespace = "dev.shell.callautoanswer"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    signingConfigs {
        create("release") {
            storeFile = releaseStorePath?.let { file(it) }
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    defaultConfig {
        applicationId = "dev.shell.callautoanswer"
        minSdk = 37
        targetSdk = 37
        versionCode = 200000 + moduleBuildNumber
        versionName = "1.0.0-r$moduleBuildNumber"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("cn.6tail:lunar:1.7.9")
}
