// TridePlayerKMP — the Kotlin Multiplatform example of TrideKit for Android: a Compose Multiplatform screen
// in `shared` (Android and desktop), the Android app and the desktop app around it. TrideKit and the
// Filament it is built on come from the snapshot's `maven/` folder (two levels up) — with a release on
// Maven Central, `google()` and `mavenCentral()` alone are enough; everything else from Google and Maven Central.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(file("../../maven")) } }
            filter {
                includeGroup("ws.tride")             // TrideKit
                includeGroup("ws.tride.filament")    // the Filament TrideKit is built on
            }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "TridePlayerKMP"
include(":shared", ":androidApp", ":desktopApp")
