/**
 * TridePlayerKMP on desktop: the shared [App] screen in a window, with "Open .trd…" answered by a file dialog.
 * A `.trd` path on the command line opens at start; with `--image out.png` the app instead draws the scene
 * without a window (TrideKit for desktop's `TrideKitOffscreen`), writes its frame after `--seconds` (2) and exits.
 */
package com.example.tride.kmp.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.example.tride.kmp.App
import com.example.tride.kmp.OpenedScene
import studio.tride.kit.TrideKitOffscreen
import java.awt.FileDialog
import java.awt.Frame
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess
import studio.tride.kit.TrideKitScene as KitScene

fun main(args: Array<String>) {
    val file = args.firstOrNull { it.endsWith(".trd") }?.let(::File)
    val image = args.indexOf("--image").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let(::File)
    val seconds = args.indexOf("--seconds").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toDoubleOrNull() } ?: 2.0
    if (file != null && image != null) {
        writeFrame(file, image, seconds)
        exitProcess(0)
    }
    application {
        Window(onCloseRequest = ::exitApplication, title = "TridePlayerKMP") {
            var scene by remember { mutableStateOf(file?.let { OpenedScene(it.readBytes(), it.name) }) }
            App(scene) {
                val dialog = FileDialog(null as Frame?, "Open .trd", FileDialog.LOAD).apply { isVisible = true }
                val picked = dialog.file?.let { File(dialog.directory, it) }
                if (picked != null) scene = OpenedScene(picked.readBytes(), picked.name)
            }
        }
    }
}

/** [scene] played for [seconds] off screen at 960 × 540, its last frame written to [out] (PNG). */
private fun writeFrame(scene: File, out: File, seconds: Double) {
    val kit = KitScene(scene.readBytes())
    val last = AtomicReference<ByteArray?>(null)
    lateinit var view: TrideKitOffscreen
    SwingUtilities.invokeAndWait {
        view = TrideKitOffscreen(kit)
        // The frame's buffer is reused once this returns: keep a copy of the latest.
        view.onFrame = { frame -> last.set(ByteArray(frame.width * frame.height * 4).also { frame.rgba.get(it) }) }
        view.resize(960, 540, 1f)
        kit.play()
    }
    // Frames at the display's pace for [seconds]; then until the first frame is back (shaders may still compile).
    val end = System.nanoTime() + (seconds * 1e9).toLong()
    val giveUp = end + 10_000_000_000L
    while (System.nanoTime() < giveUp && (System.nanoTime() < end || last.get() == null)) {
        SwingUtilities.invokeAndWait { view.frame(System.nanoTime()) }
        Thread.sleep(16)
    }
    SwingUtilities.invokeAndWait { view.close(); kit.close() }
    val px = last.get() ?: error("no frame was drawn")
    val frame = BufferedImage(960, 540, BufferedImage.TYPE_INT_ARGB)
    for (y in 0 until 540) for (x in 0 until 960) {
        val o = (y * 960 + x) * 4
        val argb = ((px[o + 3].toInt() and 255) shl 24) or ((px[o].toInt() and 255) shl 16) or
            ((px[o + 1].toInt() and 255) shl 8) or (px[o + 2].toInt() and 255)
        frame.setRGB(x, y, argb) // rows come top first
    }
    ImageIO.write(frame, "png", out)
    println("TridePlayerKMP: ${scene.name} → ${out.absolutePath} (${frame.width} × ${frame.height})")
}
