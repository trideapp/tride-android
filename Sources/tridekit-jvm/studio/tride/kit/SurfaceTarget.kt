/**
 * `SurfaceTarget` — a view's side of the frame on the shared engine: its `Renderer` and the swap chain on its
 * window, with the pace Filament's dynamic resolution aims at. A view keeps it across the scenes it shows: a new
 * scene draws on the same swap chain and Renderer, nothing waits for the GPU.
 *
 * Public API (internal):
 *   - `SurfaceTarget(shared)`; `renderer`, `swapChain` (`null` while given back); `holdsGpu`.
 *   - `attach(surface, flags)` / `attachHeadless(width, height, flags)` — the swap chain on [surface] (or without a
 *     window, desktop), made anew (a new window, or the same one resized), and
 *     a Renderer when the view gave its own back (the first one is made with the target); `detach(waitForDriver)` — the window goes, the Renderer stays;
 *     `giveBack()` — swap chain and Renderer go, the window stays (a view far from the screen, a memory trim);
 *     `destroy()`.
 *   - `setFrameRate(refreshRate, interval)`, `displayRefreshRate` / `frameInterval`; `lastGpuMillis` (the
 *     scene's frame statistics), `timesFrames`; `gpuFrameMillis`, `stallDriver`, `swapChainsMade` (checks).
 *
 * Non-obvious constraints:
 *   - Letting go of a swap chain waits for the driver only when asked ([waitForDriver]: a SurfaceView's window
 *     is going — Android wants the driver out of it before `surfaceDestroyed` returns; the wait covers the whole
 *     queue, a neighbour's compile too). A swap chain given back without waiting counts too: the window going
 *     after it waits, unless a fence put behind that destroy has signalled already (a view far from the screen
 *     long ago). The engine's one command stream orders the rest: the old swap chain goes before a new one on
 *     the same window is made.
 *   - Filament keeps a reference to the window of every swap chain it made on one until it is given back: the
 *     destroy hands it over (`hostDestroySwapChain`), and the engine gives it back once the driver is past the
 *     destroy (`SharedEngine.releaseWindow`) — at once after the wait for a SurfaceView, behind the queue otherwise.
 *     A reference kept holds the window, its buffers and a sync fence's descriptor for the life of the process.
 *   - A Renderer let go of is retired to the engine (`SharedEngine.retire`): Filament's destroy of it waits for
 *     the whole queue, a neighbour's compile included. The view's next Renderer is its own again while the engine
 *     keeps it (a view far and back makes none), else another retired one or a new one; each gets the clear
 *     options and the view's pace. Filament's frame history goes with the Renderer: one another view drew with
 *     shows that view's GPU times until this view's frames replace them.
 *   - Every frame clears the colour buffer to (0, 0, 0, 0): nothing behind the scene's environment, and the
 *     16-padded post-processing buffers never hold undefined texels (tile-based GPUs pulled them into the
 *     right / top edges as blobs under TAA / DOF / bloom / SSAO).
 */
package studio.tride.kit

import com.google.android.filament.Fence
import com.google.android.filament.Renderer
import com.google.android.filament.SwapChain

internal class SurfaceTarget(private val shared: SharedEngine) {
    private val engine get() = shared.engine
    var renderer: Renderer? = null
        private set
    var swapChain: SwapChain? = null
        private set
    private var destroyed = false
    /** A swap chain went without a wait: signalled once the driver is out of the window (`null` = settled). */
    private var unsettled: Fence? = null
    /** The Renderer this view gave back last: taken again while the engine still keeps it. */
    private var givenBack: Renderer? = null

    /** The display refresh rate and frame interval Filament holds (`setFrameRate`); 60 and 1 = its own defaults. */
    var displayRefreshRate: Float = 60f
        private set
    var frameInterval: Int = 1
        private set

    // The view's first Renderer from the start, as a view always had: it holds the pace before any window (the pace
    // above is set by then).
    init { renderer = newRenderer() }

    /** Swap chains made on this view so far (checks: a view on the far boundary must not make one each frame). */
    var swapChainsMade = 0
        private set

    /** It holds a swap chain or a Renderer. */
    val holdsGpu: Boolean get() = swapChain != null || renderer != null

    /** The swap chain on [surface], the one before let go first (in the stream's order: no wait). */
    fun attach(surface: Any, flags: Long) = attachSwapChain { engine.createSwapChain(surface, flags) }

    /** A swap chain without a window, [width] × [height] (desktop: the frame is read back into the app's window). */
    fun attachHeadless(width: Int, height: Int, flags: Long) = attachSwapChain { engine.createSwapChain(width, height, flags) }

    private inline fun attachSwapChain(make: () -> SwapChain) {
        if (destroyed) return
        if (swapChain != null) detach(waitForDriver = false)
        if (renderer == null) renderer = newRenderer()
        swapChain = make()
        shared.swapChainMade()
        swapChainsMade++
    }

    fun detach(waitForDriver: Boolean) {
        val sc = swapChain
        // The window reference the swap chain held (0: none), given back once the driver is past its destroy.
        var window = 0L
        if (sc != null) {
            swapChain = null
            window = hostDestroySwapChain(engine, sc)
            shared.swapChainGone()
        } else {
            val fence = unsettled ?: return
            // The swap chain that went without a wait is destroyed already: nothing of this view is in the window.
            if (fence.wait(Fence.Mode.DONT_FLUSH, 0) == Fence.FenceStatus.CONDITION_SATISFIED) { settle(); return }
        }
        if (waitForDriver) {
            engine.flushAndWait()
            shared.releaseWindow(window, behindQueue = false)
            settle()
        } else {
            // The engine's one stream: a fence behind the destroy signals once the driver let go of the window.
            unsettled?.let { engine.destroyFence(it) }
            unsettled = engine.createFence()
            engine.flush()
            // Not on `unsettled`: `settle` and `destroy` drop that fence without waiting for it.
            shared.releaseWindow(window, behindQueue = true)
        }
    }

    private fun settle() {
        unsettled?.let { engine.destroyFence(it) }
        unsettled = null
    }

    /** Swap chain and Renderer go; the window stays the view's (nothing waits). */
    fun giveBack() {
        detach(waitForDriver = false)
        val r = renderer ?: return
        renderer = null
        givenBack = r
        // Destroying a Renderer waits for the engine's whole queue: the engine keeps it for a view or a quiet queue.
        shared.retire(r)
    }

    fun destroy() {
        if (destroyed) return
        // A window still attached outlives this swap chain: nothing to wait for.
        giveBack()
        // No window of this view is waited for after it (the view is gone): the fence goes with it.
        settle()
        destroyed = true
    }

    private fun newRenderer(): Renderer = shared.takeRenderer(givenBack).apply {
        givenBack = null
        clearOptions = Renderer.ClearOptions().apply {
            clearColor = doubleArrayOf(0.0, 0.0, 0.0, 0.0)
            clear = true
            discard = true
        }
        // A retired one may hold another view's pace; the defaults are a pace too (60 Hz, every vsync).
        applyPace(this)
    }

    /**
     * The view's pace (`RenderRate.filamentPace`): dynamic resolution aims at `1000 × interval / refreshRate` ms of
     * GPU time. Held here and handed to every Renderer the view gets.
     */
    fun setFrameRate(refreshRate: Float, interval: Int) {
        val hz = if (refreshRate > 0f) refreshRate else 60f
        val n = interval.coerceIn(1, 255)
        if ((hz == displayRefreshRate && n == frameInterval) || destroyed) return
        displayRefreshRate = hz
        frameInterval = n
        renderer?.let { applyPace(it) }
    }

    private fun applyPace(r: Renderer) {
        r.setDisplayInfo(Renderer.DisplayInfo().apply { this.refreshRate = displayRefreshRate })
        // Our interval; every other field at Filament's defaults, written out because the pace depends on them.
        r.setFrameRateOptions(Renderer.FrameRateOptions().apply {
            this.interval = frameInterval
            headRoomRatio = 0f
            scaleRate = 1f / 8f
            history = 15
        })
    }

    /** GPU time of the frames Filament timed (at most its last 16): frame id → milliseconds. */
    fun gpuFrameMillis(): Map<Int, Double> {
        val r = renderer ?: return emptyMap()
        val history = Array(r.maxFrameHistorySize) { Renderer.FrameInfo() }
        val n = r.getFrameInfoHistory(history)
        return (0 until n).map { history[it] }.filter { it.gpuFrameDuration > 0 }.associate { it.frameId to it.gpuFrameDuration / 1e6 }
    }

    private var history: Array<Renderer.FrameInfo> = emptyArray()
    private val historyIds = IntArray(HISTORY_MAX)
    private val historyGpuNanos = LongArray(HISTORY_MAX)

    /** Filament's frame history of this view's Renderer, newest first, into [history] (kept for the next read): its length. */
    private fun readHistory(r: Renderer): Int {
        if (history.size != r.maxFrameHistorySize) history = Array(r.maxFrameHistorySize) { Renderer.FrameInfo() }
        return r.getFrameInfoHistory(history)
    }

    /**
     * The GPU time of the newest frame Filament timed, the median of its recent frames (`denoisedGpuFrameDuration`),
     * in ms; `null` before three frames were timed, without a Renderer, or where the backend times none.
     */
    fun lastGpuMillis(): Double? {
        val r = renderer ?: return null
        if (readHistory(r) == 0) return null
        val denoised = history[0].denoisedGpuFrameDuration
        return if (denoised > 0) denoised / 1e6 else null
    }

    /** Filament timed a frame of this view's Renderer (its history keeps the last 16); `null` without one. */
    fun timesFrames(): Boolean? {
        val r = renderer ?: return null
        val n = readHistory(r)
        return (0 until n).any { history[it].gpuFrameDuration > 0 }
    }

    /** The frames of this view's Renderer Filament finished since the last read, with their GPU time, into [counters]. */
    fun countGpuFrames(counters: FrameCounters) {
        val r = renderer ?: return
        val n = minOf(readHistory(r), HISTORY_MAX)
        for (i in 0 until n) {
            historyIds[i] = history[i].frameId
            historyGpuNanos[i] = history[i].gpuFrameDuration
        }
        counters.gpuFrames(r, historyIds, historyGpuNanos, n)
    }

    /** Holds Filament's driver thread for [nanos] — the engine's, so every view's (tests). */
    fun stallDriver(nanos: Long) { renderer?.pauseRenderThread(nanos) }

    private companion object {
        /** Filament's `Renderer.getMaxFrameHistorySize()`; its history keeps at most 16 of them. */
        const val HISTORY_MAX = 32
    }
}
