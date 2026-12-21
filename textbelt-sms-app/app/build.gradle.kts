plugins { id("com.android.application") }
android {
    namespace = "dev.shell.textbelt"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    defaultConfig { applicationId = "dev.shell.textbelt"; minSdk = 26; targetSdk = 37; versionCode = 1; versionName = "1.0.0" }
    buildTypes { debug { isMinifyEnabled = false }; release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
}
