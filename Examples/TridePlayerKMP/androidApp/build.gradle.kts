// `:androidApp` — the Android app around `:shared`. `release` is signed with the debug key so it installs
// anywhere; build it for real speed (a debuggable build runs the Kotlin mesh upload several times slower).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.tride.kmp.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.example.tride.kmp"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        // The two ABIs the Tride runtime ships.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs.useLegacyPackaging = false }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.activity:activity-compose:1.10.1")
}
