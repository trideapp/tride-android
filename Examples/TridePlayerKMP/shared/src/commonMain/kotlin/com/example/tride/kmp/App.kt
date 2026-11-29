/**
 * The screen of both apps: the scene under everything and an "Open .trd…" button. Opening a file is the
 * platform's job (the app passes [onOpen]); the scene is TrideKit Multiplatform's, written once.
 *
 * Lifecycle: a scene is closed only after the view that drew it is released. Compose disposes a group's
 * effects and views in reverse order, so `DisposableEffect(scene)` stands BEFORE `TrideSceneView`.
 * A target that does not draw scenes (`TrideKitPlatform.isSupported` false: Linux, an Intel Mac, Windows without
 * Vulkan) and a file TrideKit refuses show their reason instead.
 */
package com.example.tride.kmp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.tride.kit.multiplatform.TrideKitPlatform
import studio.tride.kit.multiplatform.TrideKitScene
import studio.tride.kit.multiplatform.TrideSceneView

/** The `.trd` the user opened: its bytes and file name. */
class OpenedScene(val bytes: ByteArray, val name: String)

@Composable
fun App(opened: OpenedScene?, onOpen: () -> Unit) {
    val loaded = remember(opened) { opened?.let { runCatching { TrideKitScene(it.bytes).also { s -> s.play() } } } }
    val scene = loaded?.getOrNull()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (scene != null) {
            DisposableEffect(scene) { onDispose { scene.close() } }
            TrideSceneView(scene, Modifier.fillMaxSize())
        }
        // Clear of the status bar: on Android 15 the app draws edge to edge.
        Column(Modifier.safeDrawingPadding().padding(24.dp)) {
            BasicText(
                text = opened?.name ?: "Open .trd…",
                style = TextStyle(color = Color.White, fontSize = 16.sp),
                modifier = Modifier.clickable(onClick = onOpen),
            )
            val problem = when {
                !TrideKitPlatform.isSupported -> "This release of TrideKit does not draw scenes on this platform."
                else -> loaded?.exceptionOrNull()?.let { it.message ?: "The scene did not load" }
            }
            if (problem != null) BasicText(problem, Modifier.padding(top = 16.dp), TextStyle(color = Color.White))
        }
    }
}
