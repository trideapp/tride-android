/**
 * `TrideKitOffscreen` — a scene drawn without a window on the desktop JVM (step 1: a copy of each frame): Filament draws
 * into a headless swap chain, each frame is read back (`readPixels`) and handed to the app, which shows it in its
 * own UI (Compose Desktop: a Skia image in a `DrawScope`). The desktop's counterpart of Android's
 * `FilamentSurfaceView`: the same bridge, the same frame rule, no window of its own.
 *
 * Public API: `TrideKitOffscreen(scene)`, `resize(widthPx, heightPx, pixelsPerDp)`, `frame(frameTimeNanos)` (any
 * monotonic clock: only its differences step the scene) →
 * whether a frame was drawn, `onFrame` (the read-back pixels, `TrideKitFrame`), `wantsFrames` / `onWake` (a frame
 * loop may stand while the scene is still), `close()`; `TrideKitFrame`
 * (`width`, `height`, `rgba` — premultiplied RGBA8, sRGB, rows from the TOP).
 *
 * Non-obvious constraints:
 *   - Main thread only (Compose Desktop's: the AWT event thread), as the scene requires.
 *   - Up to two frames are being read back at once; a frame due while both are out is drawn again later (the
 *     scene still ticks). `onFrame` runs on the main thread; its frame's buffer is reused once it returns.
 *   - The frame rule is Android's: a playing scene (or TAA's jitter) draws every frame, a still one only when
 *     something changed (`needsRender`). While `wantsFrames` is `false` the app need not call `frame` at all;
 *     `onWake` says when to start again (a change to draw, `play()`, a new size — the first one too).
 *   - Rows come top first: Metal and Vulkan read back the top row first (Filament's `readPixels` counts only its
 *     offsets from the bottom left; OpenGL alone would give the bottom row first, and the desktop does not use it).
 *   - The scene is the caller's: `close()` lets go of the view, never of the scene.
 */
package studio.tride.kit

import com.google.android.filament.SwapChainFlags
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/** One read-back frame: premultiplied RGBA8 in sRGB, `width × height`, rows from the top. */
public class TrideKitFrame internal constructor(public val width: Int, public val height: Int, public val rgba: ByteBuffer)

/** [scene] drawn off screen; frames reach [onFrame]. */
public class TrideKitOffscreen(private val scene: TrideKitScene) : AutoCloseable {
    // Before the bridge below: a call from another thread makes no engine.
    init { check(isMainThread()) { "TrideKitOffscreen belongs to the main thread" } }

    private val bridge = FilamentSceneBridge(desktopBackend)
    private val pacer = FramePacer()
    private var width = 0
    private var height = 0
    private var closed = false
    private val slots = ArrayList<ByteBuffer>(2)
    private val busy = BooleanArray(2)
    /** Bumped with every new swap chain: a read-back of an older one is not shown, whatever its size. */
    private var swapChain = 0L

    /** The read-back frames, on the main thread; `null` = drop them. */
    public var onFrame: ((TrideKitFrame) -> Unit)? = null

    /**
     * The next `frame` may draw or step the scene: it plays, something changed, TAA's jitter, or a read-back is still
     * out. `false` = the app's frame loop may stand until [onWake].
     */
    public val wantsFrames: Boolean
        get() = !closed && !scene.isClosed && width > 0 &&
            (scene.isPlaying || bridge.needsRender || bridge.temporalAntiAliasing || busy.any { it })

    /** On the main thread when [wantsFrames] may have turned `true`: a change to draw, `play()` or a new size. */
    public var onWake: (() -> Unit)?
        get() = bridge.onWake
        set(value) { bridge.onWake = value }

    /** Frames drawn (checks). */
    public var framesDrawn: Long = 0L
        private set

    init {
        bridge.readBack = { renderer -> readBack(renderer) }
        try {
            scene.attach(bridge, ResourceKitAssets(bridge.engine.backend))
        } catch (e: Exception) {
            scene.detach(bridge)
            bridge.dispose()
            throw e
        }
    }

    /** The frame is [widthPx] × [heightPx] pixels, [pixelsPerDp] of them a dp (the scene's unit). */
    public fun resize(widthPx: Int, heightPx: Int, pixelsPerDp: Float) {
        if (closed || widthPx <= 0 || heightPx <= 0) return
        if (widthPx == width && heightPx == height) return
        width = widthPx
        height = heightPx
        // A swap chain is made at its size: a new size is a new one (the old one leaves in the engine's order).
        val flags = SwapChainFlags.CONFIG_READABLE or (if (scene.drawsTransparent()) SwapChainFlags.CONFIG_TRANSPARENT else 0L)
        bridge.attachHeadless(widthPx, heightPx, flags)
        swapChain++
        bridge.resize(widthPx, heightPx, pixelsPerDp)
        slots.clear()
        busy.fill(false)
        repeat(2) { slots += ByteBuffer.allocateDirect(widthPx * heightPx * 4).order(ByteOrder.nativeOrder()) }
        if (!scene.isClosed) scene.setViewport(widthPx / pixelsPerDp, heightPx / pixelsPerDp)
        // The size is this view's own input to `wantsFrames` (none before the first): the bridge wakes only when its
        // `needsRender` turns on, and a view never drawn has it on from the start.
        onWake?.invoke()
    }

    /** One display frame at [frameTimeNanos]: the scene steps, and draws when due; `true` = a frame was drawn. */
    public fun frame(frameTimeNanos: Long): Boolean {
        if (closed || scene.isClosed || width == 0) return false
        if (!pacer.admit(frameTimeNanos)) return false
        scene.onFrame(frameTimeNanos, pacer.maxStepMs)
        val due = bridge.needsRender || scene.isPlaying || bridge.temporalAntiAliasing
        if (!due || busy.all { it }) return false
        // Filament paces by its steady clock; an app's frame clock may count from another origin (Compose
        // Desktop's does): 0 = "now" for Filament, the app's time only steps the scene.
        if (!bridge.render(0L)) return false
        framesDrawn++
        return true
    }

    private fun readBack(renderer: com.google.android.filament.Renderer) {
        val slot = busy.indexOfFirst { !it }
        if (slot < 0) return
        busy[slot] = true
        // Filament writes from the buffer's position to its limit: the whole slot, whatever the last reader left.
        val buffer = slots[slot].clear() as ByteBuffer
        val w = width
        val h = height
        val owner = swapChain
        // The callback runs on Filament's driver thread when the copy is done; the frame goes to the main thread.
        val toMain = Executor { job -> mainQueue.post(job) }
        renderer.readPixels(
            0, 0, w, h,
            Texture.PixelBufferDescriptor(buffer, Texture.Format.RGBA, Texture.Type.UBYTE, 1, 0, 0, w, toMain, Runnable {
                // A frame of a swap chain since replaced (a resize) is not shown; its slot is gone with it.
                if (closed || owner != swapChain) return@Runnable
                // The app reads a view of its own: its position never moves the slot's.
                val pixels = buffer.duplicate().order(ByteOrder.nativeOrder()).clear() as ByteBuffer
                try { onFrame?.invoke(TrideKitFrame(w, h, pixels)) } finally { busy[slot] = false }
            }),
        )
    }

    /** The view goes: Filament's objects of this view are released; the scene stays usable and draws nothing. */
    override fun close() {
        if (closed) return
        closed = true
        onFrame = null
        onWake = null
        scene.detach(bridge)
        bridge.dispose()
    }
}
