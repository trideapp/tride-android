/**
 * `TrideKitOffscreen` — a scene drawn without a window on the desktop JVM: Filament draws into a headless swap chain,
 * each frame is read back (`readPixels`) and handed to the app, which shows it in its own UI (Compose Desktop: a Skia
 * image). The desktop's counterpart of Android's `FilamentSurfaceView`: the same bridge, the same frame rule.
 *
 * Public API: `TrideKitOffscreen(scene)`, `resize(widthPx, heightPx, pixelsPerDp)`, `frame(frameTimeNanos)` (any
 * monotonic clock) → whether a frame was drawn, `preferredFps`, `displayRefreshRate`, `onFrame` (`TrideKitFrame`:
 * premultiplied RGBA8, sRGB, rows from the top), `wantsFrames` / `onWake`, `close()`.
 *
 * Non-obvious constraints:
 *   - Main thread only (the AWT event thread), as the scene requires.
 *   - Up to two frames are read back at once; one due while both are out is drawn later (the scene still ticks) and
 *     counts in `framesDroppedByGpu`. A frame's buffer is reused once `onFrame` returns.
 *   - A playing scene draws every frame, a still one when something changed and while its picture settles. While
 *     `wantsFrames` is `false` the app need not call `frame`; `onWake` says when to start again.
 *   - Metal and Vulkan read back the top row first (OpenGL would not; the desktop does not use it).
 *   - The constructor builds the scene and does not wait long for a part of its first frame that does not come
 *     (`SyncWait`): the next `frame` calls finish it, none is drawn before it is whole.
 *   - The scene is the caller's: `close()` lets go of the view, never of the scene.
 *   - `vsyncsMissed` counts in periods of `displayRefreshRate`; a loop that stood with nothing wanted counts nothing.
 */
package studio.tride.kit

import com.google.android.filament.SwapChainFlags
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/**
 * The frame's pixels for an asked [width] × [height] at [askedScale] pixels per dp: the asked size itself while the
 * policy lowers nothing ([adaptedScale] `null`), else that size at [adaptedScale], rounded, at least 1. Never
 * `width × askedScale / askedScale` in Float: it falls a hair under `width` for many widths (61 at 1.1 is 60.99…)
 * and truncation drew the frame a pixel short.
 */
internal fun drawnSize(width: Int, height: Int, askedScale: Float, adaptedScale: Float?): Pair<Int, Int> {
    if (adaptedScale == null) return width to height
    val ratio = adaptedScale.toDouble() / askedScale.toDouble()
    return maxOf(1, Math.round(width * ratio).toInt()) to maxOf(1, Math.round(height * ratio).toInt())
}

/** One read-back frame: premultiplied RGBA8 in sRGB, `width × height`, rows from the top. */
public class TrideKitFrame internal constructor(public val width: Int, public val height: Int, public val rgba: ByteBuffer)

/** [scene] drawn off screen; frames reach [onFrame]. */
public class TrideKitOffscreen(private val scene: TrideKitScene) : AutoCloseable {
    // Before the bridge below: a call from another thread makes no engine.
    init { check(isMainThread()) { "TrideKitOffscreen belongs to the main thread" } }

    /** The view's bridge (checks read what it draws). */
    internal val bridge = FilamentSceneBridge(desktopBackend)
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
     * The next `frame` may draw or step the scene: it plays, something changed, its picture still settles, or a
     * read-back is still out. `false` = the app's frame loop may stand until [onWake].
     */
    public val wantsFrames: Boolean
        get() = !closed && !scene.isClosed && width > 0 && (scene.isBuildingInto(bridge) || busy.any { it } ||
            shows && (scene.isPlaying || bridge.needsRender))

    /** The scene is built in this view: not one whose first frame failed after the constructor returned, or that moved on. */
    private val shows: Boolean get() = scene.attachedBridge === bridge

    /** On the main thread when [wantsFrames] may have turned `true`: a change to draw, `play()` or a new size. */
    public var onWake: (() -> Unit)?
        get() = bridge.onWake
        set(value) { bridge.onWake = value }

    /**
     * Frames drawn a second, and the most the scene's logic is woken — it still runs 60 steps a second, so
     * animations and timings stay the same. `null` = every frame the app asks for (as before); 0 or less = the
     * default and one diagnostic. Changes at once. Filament's dynamic resolution aims at this rate's frame time on
     * [displayRefreshRate]. The pacing is of Filament's frames: an app that calls `frame` on every display frame
     * (Compose's frame clock) still redraws its own window that often.
     */
    public var preferredFps: Int? = null
        set(value) {
            if (field == value) return
            field = value
            tellPolicyCeilings()
            applyRate()
        }
    private val preferredRate = PreferredRate(pacer, TrideLog.VIEW)

    /** The size and pixels per dp the app asked for (`resize`); the frame may be drawn smaller (the policy's scale). */
    private var askedWidth = 0
    private var askedHeight = 0
    private var askedScale = 1f

    /** The scene's adaptive-load policy, while it is open. */
    private val policy: SceneAdaptation? get() = scene.takeUnless { it.isClosed }?.impl?.policy

    /** The policy decided anew: the frames' rate and size follow (held here: the policy's is weak). */
    private val adaptationHost = AdaptationViewHost { applyRate(); applySize() }

    /** The app's rate and pixels per dp are the policy's ceilings: 60 and the asked scale when unset. */
    private fun tellPolicyCeilings() {
        val p = policy ?: return
        p.view = adaptationHost
        p.setRateCeiling(RenderRate.resolve(preferredFps).fps ?: 60)
        p.setScaleCeiling(askedScale, askedScale)
    }

    /** Filament's frame rate: the policy's while it decides (never above [preferredFps]), else [preferredFps]. */
    private fun applyRate() {
        val adapted = policy?.adaptedFps
        if (adapted != null) pacer.setRate(adapted) else preferredRate.set(preferredFps, scene)
        handPace()
    }

    /** The refresh rate of the screen the frames are shown on (0 or less = 60), for Filament's pace. */
    public var displayRefreshRate: Float = 60f
        set(value) {
            if (field == value) return
            field = value
            handPace()
        }

    /** The refresh rate and interval Filament's dynamic resolution aims at (`1000 × interval / rate` ms; checks). */
    public val filamentRefreshRate: Float get() = bridge.displayRefreshRate
    public val filamentInterval: Int get() = bridge.frameInterval

    private fun handPace() {
        pacer.setDisplayRate(displayRefreshRate)
        val (hz, interval) = RenderRate.filamentPace(pacer.fps, displayRefreshRate)
        bridge.setFrameRate(hz, interval)
    }

    /** The app's clock at the last `frame`: a long gap means its loop stood, and the pace starts again. */
    private var lastFrameTimeNanos = 0L

    /** [wantsFrames] after the last `frame`: the app's loop should not have stood since. */
    private var wantedFrames = false

    /** Display periods of a stall of [gapNanos] beyond the one wake the rate asked for (whole periods). */
    private fun stalledVsyncs(gapNanos: Long): Int {
        val hz = if (displayRefreshRate > 0f) displayRefreshRate.toDouble() else 60.0
        val wake = pacer.fps?.let { maxOf(1, Math.round(hz / it).toInt()) } ?: 1
        return (Math.round(gapNanos * hz / 1e9).toInt() - wake).coerceAtLeast(0)
    }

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
        tellPolicyCeilings()
    }

    /**
     * The frame is [widthPx] × [heightPx] pixels, [pixelsPerDp] of them a dp (the scene's unit); while the scene's
     * adaptive-load policy lowers sharpness, fewer (the app stretches the frame over its view).
     */
    public fun resize(widthPx: Int, heightPx: Int, pixelsPerDp: Float) {
        if (closed || widthPx <= 0 || heightPx <= 0) return
        askedWidth = widthPx
        askedHeight = heightPx
        askedScale = pixelsPerDp
        tellPolicyCeilings()
        applySize()
    }

    /** The asked size at the policy's pixels per dp, when it lowers them. */
    private fun applySize() {
        if (closed || askedWidth <= 0 || askedHeight <= 0) return
        val adapted = policy?.adaptedPixelScale?.takeIf { it < askedScale }
        val (widthPx, heightPx) = drawnSize(askedWidth, askedHeight, askedScale, adapted)
        val pixelsPerDp = adapted ?: askedScale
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
        // The scene's share of this display frame (half of it, as on Android): the frame begins now, on the share's
        // clock (`System.nanoTime`); the app's frame clock may count from another origin.
        scene.displayFrame(System.nanoTime(), FramePeriod.said(displayRefreshRate))
        // The scene's first frame still waits for its rest: a share of its build, nothing ticked or drawn until it is whole.
        if (scene.isBuildingInto(bridge) && scene.stepBuild(bridge)) {
            lastFrameTimeNanos = 0L
            wantedFrames = false
            return false
        }
        if (!shows) return false
        // The loop stood (a still scene wants no frames): the pace starts again, as Android's view does on its loop.
        // A gap while frames were wanted is the app's main thread late: its periods beyond one wake are missed.
        val stoodNanos = 2 * maxOf(1_000_000_000L / (pacer.fps ?: 60), 16_666_667L)
        val gap = frameTimeNanos - lastFrameTimeNanos
        var stallLate = 0
        if (lastFrameTimeNanos != 0L && gap > stoodNanos) {
            if (wantedFrames) stallLate = stalledVsyncs(gap)
            pacer.reset()
        }
        lastFrameTimeNanos = frameTimeNanos
        if (!pacer.admit(frameTimeNanos)) { wantedFrames = wantsFrames; return false }
        scene.onFrame(frameTimeNanos, pacer.maxStepMs)
        val due = bridge.needsRender || scene.isPlaying
        if (due) bridge.frameCounters.frameDue(pacer.lateVsyncs + stallLate)
        wantedFrames = wantsFrames
        if (!due) return false
        // Both read-backs still out: the GPU has not finished the frames before, as when Filament skips one.
        if (busy.all { it }) { bridge.frameCounters.frameBegun(drawn = false); return false }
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
        policy?.let { if (it.view === adaptationHost) it.view = null }
        scene.detach(bridge)
        bridge.dispose()
    }
}
