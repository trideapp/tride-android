// `:shared` — the screen both apps show, written once (Compose Multiplatform). TrideKit Multiplatform gives
// the scene and its view to common code: Android draws with TrideKit, desktop with TrideKit for desktop (the app
// adds its platform's runtime jar, desktopApp/build.gradle.kts).
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    android {
        namespace = "com.example.tride.kmp.shared"
        compileSdk = 37
        minSdk = 24
    }
    // The desktop app runs on JDK 17 and later, whichever JDK builds it.
    jvm("desktop") { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
            implementation("org.jetbrains.compose.foundation:foundation:1.11.1")
            implementation("org.jetbrains.compose.ui:ui:1.11.1")
            implementation("ws.tride:tridekit-multiplatform:0.22.0")
        }
    }
}
