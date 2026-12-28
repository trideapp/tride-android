/**
 * `SharedEngine` — the one Filament engine of the process per backend, and what its views share: gltfio's ubershader
 * provider, what the scenes' frame executors hold in common (`frameExecutors`) and the Renderers.
 *
 * Public API (internal): `acquire(backend)` / `release()`; `takeRenderer(preferred)` / `retire(renderer)`; `watch` /
 * `unwatch` (a view's "own frame queued" probe); `afterQueue(action)`; `releaseWindow(window, behindQueue)`;
 * `destroyUnused()` (engines without views, on a background memory trim); `drewFrame()`; counters for checks.
 *
 * Non-obvious constraints:
 *   - The engine lives on the thread that made it, the main one (`FEngine::shutdown` asserts it); another is refused.
 *     A backend whose builder throws falls back to OpenGL for good, a memory trim included.
 *   - `destroyRenderer` waits for the engine's whole queue (8–99 ms on a phone while a scene plays), so a Renderer let
 *     go of is kept for the next view and destroyed only once a fence behind the queue signalled and no watched view
 *     has a frame queued. With Vulkan, Filament 1.77.1 crashes making a ninth Renderer (4 of 32 timer queries each).
 *   - Vulkan frees what was destroyed only when the driver ticks: an idle Renderer skips a few frames after a swap
 *     chain or Renderer goes.
 *   - The pipeline cache's file (`hostEngineOptions`) is written after 120 driver collections without a new pipeline:
 *     while no view draws and pipelines wait (`hostPipelinesUnsaved`), the idle Renderer skips frames (the janitor).
 *   - A window reference goes back once, when the driver is past the swap chain's destroy.
 *   - A lost GPU context is not seen: Filament 1.77.1 on Android gives no signal.
 */
package studio.tride.kit

import com.google.android.filament.Engine
import com.google.android.filament.Fence
import com.google.android.filament.Filament
import com.google.android.filament.Renderer
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.Utils

private const val TAG = TrideLog.BRIDGE
/** Filament's 1D colour grading LUT — Standard comes out byte for byte (the 3D LUT loses the top). */
private const val ONE_DIMENSIONAL_LUT = "engine.color_grading.use_1d_lut"

internal class SharedEngine private constructor(val engine: Engine, val backend: Engine.Backend) {
    private val owner: Thread = Thread.currentThread()

    /** The engine keeps its pipelines in a file across runs: idle collections while they wait for their write. */
    private val keepsPipelines = hostKeepsPipelines(backend)

    /** Destroyed by a memory trim: nothing of it may be used again. */
    var isDestroyed = false
        private set

    /**
     * The engine draws with the emulator's GL (ANGLE over SwiftShader, or the host-GPU translator), decided by the
     * backend the engine was made on (the OpenGL fallback included), not by the device: the emulator's Vulkan draws
     * shadow maps, its GL draws any frame with one black.
     */
    val emulatorGl: Boolean = backend == Engine.Backend.OPENGL && isEmulator()

    /** gltfio's ubershader provider: the executors make the scenes' standard-form instances through it. */
    val ubershaders: UbershaderProvider = UbershaderProvider(engine)

    /** The views on this engine now. */
    var views = 0
        private set

    /** What the engine's frame executors share, made on the first ask; 0 where there is no executor. */
    val frameExecutors: Long
        get() {
            onOwner()
            if (frameShare == 0L && !isDestroyed) frameShare = FrameExecutor.engineShare(engine, ubershaders, noShadows = emulatorGl)
            return frameShare
        }
    private var frameShare = 0L

    /** Memory is short: what the frame executors keep for a later look and no view shows goes; the views stay. */
    private fun trimFrameExecutors() {
        onOwner()
        FrameExecutor.trimEngineShare(frameShare)
    }

    /** Renderers made and not destroyed yet (retired ones included), swap chains alive (checks). */
    var renderers = 0
        private set
    var swapChains = 0
        private set

    fun swapChainMade() { onOwner(); swapChains++ }
    fun swapChainGone() { onOwner(); swapChains--; collectGarbage() }

    /** The view let go of the engine. */
    fun release() {
        onOwner()
        check(views > 0) { "SharedEngine released more often than acquired" }
        views--
    }

    /** A view's probe: its own newest frame may not be executed yet. */
    fun interface FrameQueue { fun ownFrameQueued(): Boolean }

    private val queues = ArrayList<FrameQueue>()
    private val retired = ArrayList<Renderer>()
    private var behindQueue: Fence? = null
    private val sweeper = mainQueue
    private val sweep = Runnable { sweepRetired() }
    /** What waits behind the queue ([afterQueue]): run at once if the engine goes first. */
    private class Behind(val fence: Fence, val action: () -> Unit, var poll: Runnable? = null)
    private val behind = ArrayList<Behind>()

    fun watch(queue: FrameQueue) { onOwner(); queues += queue }
    fun unwatch(queue: FrameQueue) { onOwner(); queues.remove(queue) }

    /**
     * A Renderer for a view: [preferred] (the view's own before) while it is still retired, else the newest retired
     * one, else a new one. A retired one is taken in the command stream's order: its own frames need not have run.
     */
    fun takeRenderer(preferred: Renderer?): Renderer {
        onOwner()
        if (preferred != null && retired.remove(preferred)) return preferred
        retired.removeLastOrNull()?.let { return it }
        renderers++
        return engine.createRenderer()
    }

    /** [renderer] draws no more: kept for the next view that needs one, destroyed once that waits for no frame. */
    fun retire(renderer: Renderer) {
        onOwner()
        retired += renderer
        sweeper.removeCallbacks(sweep)
        sweeper.post(sweep)
    }

    /** [action] on the main thread once everything queued so far has executed; nothing waits meanwhile. */
    fun afterQueue(action: () -> Unit) {
        onOwner()
        // The engine is gone, and its driver with it: nothing is queued.
        if (isDestroyed) { action(); return }
        val entry = Behind(engine.createFence(), action)
        engine.flush()
        val poll = object : Runnable {
            override fun run() {
                if (entry.fence.wait(Fence.Mode.DONT_FLUSH, 0) != Fence.FenceStatus.CONDITION_SATISFIED) {
                    sweeper.postDelayed(this, SWEEP_MS)
                    return
                }
                behind.remove(entry)
                engine.destroyFence(entry.fence)
                action()
            }
        }
        entry.poll = poll
        behind += entry
        sweeper.post(poll)
    }

    /** Window references given back, and handed over but not given back yet (checks). */
    var windowsReleased = 0
        private set
    var windowsPending = 0
        private set

    /**
     * [window] (0: none), handed over by a destroyed swap chain, given back: [behindQueue] once what is queued now
     * has executed, otherwise at once (the caller waited for the queue).
     */
    fun releaseWindow(window: Long, behindQueue: Boolean) {
        onOwner()
        if (window == 0L) return
        windowsPending++
        val release = {
            windowsPending--
            windowsReleased++
            hostReleaseWindow(window)
        }
        if (behindQueue) afterQueue(release) else release()
    }

    /** Renderers retired and not destroyed yet (checks). */
    internal val retiredRenderers: Int get() = retired.size

    private fun sweepRetired() {
        if (retired.isEmpty()) return
        val fence = behindQueue ?: engine.createFence().also { behindQueue = it; engine.flush() }
        if (fence.wait(Fence.Mode.DONT_FLUSH, 0) == Fence.FenceStatus.CONDITION_SATISFIED) {
            engine.destroyFence(fence)
            behindQueue = null
            if (queues.none { it.ownFrameQueued() }) {
                destroyRetired()
                return
            }
        }
        sweeper.postDelayed(sweep, SWEEP_MS)
    }

    private fun destroyRetired() {
        for (r in retired) engine.destroyRenderer(r)
        renderers -= retired.size
        retired.clear()
        collectGarbage()
    }

    /**
     * Ticks of the driver still owed after something was destroyed. Vulkan frees a destroyed texture or swap chain
     * only in its periodic garbage collection, run at a frame's end or every third tick of a Renderer: with no view
     * drawing (every view far, the app hidden) the memory a view gave back stayed taken. An idle Renderer of the
     * engine's own skips frames to tick it (no swap chain, nothing drawn); GL frees at once and the ticks cost it
     * nothing.
     */
    private var gcTicksLeft = 0
    private var lastDrawnNanos = 0L
    /** How long after a drawn frame the views count as drawing: twice the last gap between frames, within bounds. */
    private var drawingNanos = MIN_DRAWING_NANOS
    private var ticking = false
    private var janitor: Renderer? = null
    private val tick = Runnable { runJanitor() }

    /** Main-thread runs of the janitor, and the frames it skipped (checks). */
    internal var janitorRuns = 0L
        private set
    internal var idleTicks = 0L
        private set

    /**
     * The garbage ticks first; then, for the pipeline cache, idle ticks while its pipelines wait for their write and
     * no view draws. The driver's answer counts once every view's frames have executed: the collection that saw their
     * new pipelines ran by then. It stops once the file holds them; a drawn frame looks again.
     */
    private fun runJanitor() {
        ticking = false
        if (isDestroyed) return
        janitorRuns++
        if (gcTicksLeft > 0) {
            // A Renderer waiting to be destroyed: its targets go then, the ticks after it.
            if (retired.isEmpty()) { skipFrame(); gcTicksLeft-- }
            schedule(SWEEP_MS)
            return
        }
        if (!keepsPipelines) return
        val quiet = System.nanoTime() - lastDrawnNanos
        // A view draws: its own frames collect.
        if (quiet < drawingNanos) { schedule((drawingNanos - quiet) / 1_000_000 + 1); return }
        if (queues.any { it.ownFrameQueued() }) { schedule(SWEEP_MS); return }
        if (!hostPipelinesUnsaved()) return
        if (retired.isEmpty()) skipFrame()
        schedule(SWEEP_MS)
    }

    private fun skipFrame() { idleTicks++; (janitor ?: engine.createRenderer().also { janitor = it }).skipFrame(0) }

    /** The janitor in [delayMs], in place of a run already waiting. */
    private fun schedule(delayMs: Long) {
        sweeper.removeCallbacks(tick)
        ticking = true
        sweeper.postDelayed(tick, delayMs)
    }

    private fun collectGarbage() {
        gcTicksLeft = GC_TICKS
        if (!ticking) schedule(SWEEP_MS)
    }

    /**
     * A view of this engine drew a frame: the pipelines it may have made wait for their write. The janitor looks
     * once the views stop drawing; while they draw at 4 fps or more, it is moved on with each frame and never runs.
     */
    fun drewFrame() {
        if (!keepsPipelines) return
        val now = System.nanoTime()
        if (lastDrawnNanos != 0L) drawingNanos = (2 * (now - lastDrawnNanos)).coerceIn(MIN_DRAWING_NANOS, MAX_DRAWING_NANOS)
        lastDrawnNanos = now
        if (gcTicksLeft > 0) return
        schedule(drawingNanos / 1_000_000)
    }

    /** No view holds it: the engine and what it kept go (see the header); `false` while a view holds it. */
    private fun destroy(): Boolean {
        onOwner()
        if (isDestroyed || views > 0) return false
        val t0 = System.nanoTime()
        // The app is in the background: the wait costs no frame.
        engine.flushAndWait()
        for (b in behind) {
            b.poll?.let { sweeper.removeCallbacks(it) }
            engine.destroyFence(b.fence)
            b.action()
        }
        behind.clear()
        sweeper.removeCallbacks(sweep)
        behindQueue?.let { engine.destroyFence(it) }
        behindQueue = null
        destroyRetired()
        sweeper.removeCallbacks(tick)
        gcTicksLeft = 0
        ticking = false
        janitor?.let { engine.destroyRenderer(it) }
        janitor = null
        // The executors' share (every executor closed with its view) before the provider it borrows.
        if (FrameExecutor.releaseEngineShare(frameShare) != FrameExecutor.OK) {
            TrideLog.error(TAG) { "frame executors still open as the engine goes" }
        }
        frameShare = 0L
        ubershaders.destroyMaterials()
        ubershaders.destroy()
        engine.destroy()
        isDestroyed = true
        TrideLog.info(TAG) { "Filament engine on $backend destroyed, no view on it (%.1f ms)".format((System.nanoTime() - t0) / 1e6) }
        return true
    }

    private fun onOwner() =
        check(Thread.currentThread() === owner) { "the Filament engine is used off the thread that made it (${owner.name})" }

    companion object {
        /** How often a retired Renderer looks for the queue to be free of frames. */
        private const val SWEEP_MS = 16L
        /** Driver ticks after a destroy: Vulkan collects every third, and a destroyed object waits a few collections. */
        private const val GC_TICKS = 12
        /**
         * After a drawn frame the views count as drawing for twice the last gap between frames, at least two
         * janitor periods and at most a quarter second: a view drawing at 4 fps or more never wakes the janitor, a
         * slower one (a clock at 1 fps) wakes it once per frame.
         */
        private const val MIN_DRAWING_NANOS = 2 * SWEEP_MS * 1_000_000
        private const val MAX_DRAWING_NANOS = 250L * 1_000_000
        private val initialised = lazy {
            loadHostNatives()
            Filament.init()
            Gltfio.init()
            Utils.init()
            true
        }
        /** By the backend in use. */
        private val engines = HashMap<Engine.Backend, SharedEngine>()
        /** The backend asked for → the one it gave (a Vulkan builder that threw is not tried again). */
        private val resolved = HashMap<Engine.Backend, Engine.Backend>()

        /** The process's engine on [preferred] (or its OpenGL fallback), one view more on it. */
        @Synchronized
        fun acquire(preferred: Engine.Backend): SharedEngine {
            // Before anything is made: an engine made on another thread would refuse every main-thread view after it.
            check(isMainThread()) { "a scene view is made on the main thread, where the Filament engine lives" }
            check(initialised.value)
            val known = resolved[preferred]?.let { engines[it] }
            // A backend that fell back once is not tried again after a memory trim destroyed its engine.
            val shared = known ?: create(resolved[preferred] ?: preferred).also {
                engines[it.backend] = it
                resolved[preferred] = it.backend
            }
            shared.onOwner()
            shared.views++
            return shared
        }

        /** The engines alive now (checks). */
        internal val live: Collection<SharedEngine> @Synchronized get() = engines.values.toList()

        /** Every engine no view holds is destroyed (how many); the next view on its backend makes a new one. */
        @Synchronized
        fun destroyUnused(): Int {
            val gone = engines.values.filter { it.destroy() }
            for (e in gone) engines.remove(e.backend)
            return gone.size
        }

        /** What the engines' frame executors keep and no view shows goes (a memory trim, the views stay). */
        @Synchronized
        fun trimFrameExecutors() { for (e in engines.values) e.trimFrameExecutors() }

        /** How an engine is built (checks replace it to make a backend fail). */
        internal var builder: (Engine.Backend) -> Engine = ::build

        private fun build(backend: Engine.Backend): Engine =
            Engine.Builder().backend(backend)
                .also { hostEngineOptions(it, backend) }
                // Up to five suns light the scene, the brightest casts the shadow (Filament's rule).
                .config(Engine.Config().apply { enableMultipleDirectionalLights = true })
                .feature("backend.disable_parallel_shader_compile", true)
                .feature(ONE_DIMENSIONAL_LUT, true)
                .build()

        private fun create(preferred: Engine.Backend): SharedEngine {
            var created: Engine? = null
            var used = preferred
            try {
                created = builder(preferred)
            } catch (e: Throwable) {
                TrideLog.warning(TAG) { "Engine($preferred) failed: ${e.message}" }
            }
            val fallback = fallbackBackend
            if (created == null && fallback != null && preferred != fallback) {
                TrideLog.warning(TAG) { "Engine($preferred) unavailable — falling back to $fallback" }
                used = fallback
                engines[used]?.let { return it }
                created = builder(used)
            }
            val engine = created ?: error("Filament Engine could not be created on any backend")
            TrideLog.info(TAG) { "Filament $filamentVersion engine on ${engine.backend}, shared by the process's views" }
            return SharedEngine(engine, used)
        }
    }
}
