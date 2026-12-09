// `:desktopApp` — the desktop app around `:shared` (Compose Desktop): `./gradlew :desktopApp:run`
// (`--args="scene.trd"` opens a file at start; `--args="scene.trd --image out.png"` writes a frame without a window).
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

// TrideKit for desktop draws through one native library per platform, in its runtime jar — the jar of the
// platform this build is for, as `compose.desktop.currentOs` picks Compose's own (Windows x64, macOS arm64).
val tridePlatform: String? = System.getProperty("os.name").let { os ->
    when {
        os.startsWith("Windows") -> "windows-x64"
        os.startsWith("Mac") -> "macos-arm64"
        else -> null
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    tridePlatform?.let { implementation("ws.tride:tridekit-jvm-runtime-$it:0.24.0") }
    // TrideKit for desktop itself, for the frame drawn without a window (`--image`, Main.kt).
    implementation("ws.tride:tridekit-jvm:0.24.0")
}

// Runs on JDK 17 and later, whichever JDK builds it.
java { targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

compose.desktop {
    application { mainClass = "com.example.tride.kmp.desktop.MainKt" }
}
