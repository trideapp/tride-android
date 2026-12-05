/**
 * The view on desktop (step 1: a copy of each frame): TrideKit draws the scene off screen (`TrideKitOffscreen`) and each
 * read-back frame is drawn as a Skia image inside Compose — so Compose UI lays over and under it like any
 * content. Frames come with Compose's own frame clock; a finger (mouse button) goes to the scene in dp.
 *
 * Non-obvious constraints:
 *   - The frame is one or two display frames behind the scene (the read-back); its rows come top first
 *     (`TrideKitFrame`) and are drawn as they come.
 *   - [pixelScale] = drawable pixels per dp (`null` = the window's own density); [preferredFps] = frames Filament
 *     draws a second (`TrideKitOffscreen.preferredFps`, Android's rule), its pace on the default screen's refresh
 *     rate. Compose's frame clock still asks for every display frame while the scene plays, so the window redraws
 *     that often; the saving is Filament's frames.
 *   - One Skia bitmap per frame size, its pixels replaced each frame (no native image per frame); a still scene
 *     asks Compose for no frames (`TrideKitOffscreen.wantsFrames`) until it wakes (`onWake`).
 *   - The view is released with the composable; the scene stays the caller's.
 */
package studio.tride.kit.multiplatform

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import studio.tride.kit.TrideKitFrame
import studio.tride.kit.TrideKitOffscreen
import kotlin.coroutines.resume
import studio.tride.core.TridePointerPhase as CorePointerPhase

@Composable
public actual fun TrideSceneView(scene: TrideKitScene, modifier: Modifier, pixelScale: Float?, preferredFps: Int?) {
    val kit = (scene.platform as KitPlatformScene).kit
    val density = LocalDensity.current.density
    val offscreen = remember(kit) { TrideKitOffscreen(kit) }
    var image by remember(kit) { mutableStateOf<ImageBitmap?>(null) }
    // The bitmap is the same object frame after frame: the count tells Compose to draw again.
    var shown by remember(kit) { mutableLongStateOf(0L) }
    SideEffect {
        offscreen.displayRefreshRate = screenRefreshRate()
        offscreen.preferredFps = preferredFps
    }
    DisposableEffect(offscreen) {
        val pixels = FramePixels()
        offscreen.onFrame = { frame -> image = pixels.image(frame); shown++ }
        onDispose {
            offscreen.close()
            pixels.close()
        }
    }
    LaunchedEffect(offscreen) {
        while (true) {
            if (offscreen.wantsFrames) {
                withFrameNanos { offscreen.frame(it) }
            } else {
                // Nothing due: no frame requests (Compose would redraw the window each one) until the scene wakes.
                suspendCancellableCoroutine<Unit> { waiting ->
                    offscreen.onWake = {
                        offscreen.onWake = null
                        if (waiting.isActive) waiting.resume(Unit)
                    }
                    waiting.invokeOnCancellation { offscreen.onWake = null }
                }
            }
        }
    }
    Canvas(
        modifier
            .onSizeChanged { size ->
                val scale = pixelScale ?: density
                offscreen.resize((size.width * scale / density).toInt(), (size.height * scale / density).toInt(), scale)
            }
            .pointerInput(kit) {
                var down = false
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val at = event.changes.firstOrNull()?.position ?: continue
                        val phase = when (event.type) {
                            PointerEventType.Press -> CorePointerPhase.DOWN.also { down = true }
                            PointerEventType.Move -> if (down) CorePointerPhase.MOVE else null
                            PointerEventType.Release -> if (down) CorePointerPhase.UP.also { down = false } else null
                            PointerEventType.Exit -> if (down) CorePointerPhase.CANCEL.also { down = false } else null
                            else -> null
                        } ?: continue
                        kit.pointer(phase, at.x / density, at.y / density)
                    }
                }
            },
    ) {
        if (shown < 0) return@Canvas
        val img = image ?: return@Canvas
        // Stretched over the view (the buffer may be smaller: pixelScale).
        drawImage(img, srcSize = IntSize(img.width, img.height), dstOffset = IntOffset.Zero, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
    }
}

/** A frame's pixels in one Skia bitmap per size (its pixels replaced each frame); [close] lets the last one go. */
private class FramePixels : AutoCloseable {
    private var bytes = ByteArray(0)
    private var bitmap: Bitmap? = null
    private var composeBitmap: ImageBitmap? = null

    fun image(frame: TrideKitFrame): ImageBitmap {
        val n = frame.width * frame.height * 4
        if (bytes.size != n) bytes = ByteArray(n)
        frame.rgba.position(0)
        frame.rgba.get(bytes, 0, n)
        val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
        val reused = bitmap?.takeIf { it.width == frame.width && it.height == frame.height }
        val target = reused ?: Bitmap().also {
            close()
            bitmap = it
        }
        check(target.installPixels(info, bytes, frame.width * 4)) { "Skia refused a ${frame.width} x ${frame.height} frame" }
        return composeBitmap.takeIf { reused != null } ?: target.asComposeImageBitmap().also { composeBitmap = it }
    }

    override fun close() {
        bitmap?.close()
        bitmap = null
        composeBitmap = null
    }
}

/** The default screen's refresh rate (60 when AWT does not know it, or headless). */
private fun screenRefreshRate(): Float = try {
    val rate = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode.refreshRate
    if (rate > 0) rate.toFloat() else 60f
} catch (e: java.awt.HeadlessException) {
    60f
}
