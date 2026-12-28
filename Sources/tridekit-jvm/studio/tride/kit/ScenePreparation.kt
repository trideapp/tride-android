/**
 * The scene's frame prepared off the main thread: the tick, the signals it raised and the frame executor's packet — made
 * on one thread per process, applied to the view on the main thread one wake later.
 *
 * Public API:
 *   - `TrideKitTickMode` — `BACKGROUND` (the default: the tick on TrideKit's preparation thread) or `MAIN_THREAD`
 *     (the tick on the main thread in the same wake, as before 0.19.0 — kept as a way back until a later release removes it).
 *
 * Internal API:
 *   - `ScenePreparation.post(job)` — the one preparation thread (`HandlerThread`, `THREAD_PRIORITY_DISPLAY`) every
 *     scene of the process prepares on, one frame at a time.
 *   - `PreparedFrame` — one tick's frame: the result, the signals the tick raised; `await()` blocks until it is done.
 *   - `SceneSignals` — the core's listener calls, collected on whichever thread ticks.
 *
 * Non-obvious constraints:
 *   - The thread touches the core and the executor's `prepare` only — never a Filament object or the view.
 *   - The same `dt` and inputs give the same changes on either thread (the scene's fixed step); `sealInputs` on the
 *     main thread decides the tick each input lands in.
 */
package studio.tride.kit

import studio.tride.core.TickResult
import studio.tride.core.TrideScene
import java.util.concurrent.CountDownLatch

/** Which thread ticks a scene. */
public enum class TrideKitTickMode {
    /**
     * The tick and its packet on TrideKit's preparation thread; the frame reaches the view one display frame after the
     * wake that queued it. The default.
     */
    BACKGROUND,

    /** The tick on the main thread, shown in the same wake — TrideKit before 0.19.0. Kept as a way back until a later release removes it. */
    MAIN_THREAD,
}

/** The process's one preparation thread. */
internal object ScenePreparation {
    const val THREAD_NAME: String = "tride-scene-prepare"

    private val handler: HostQueue by lazy { preparationQueue(THREAD_NAME) }

    fun post(job: Runnable) { handler.post(job) }
}

/** A scene event, a layer's transition or a problem, as the tick (or the kit) raised it. */
internal sealed interface SceneSignal {
    class Event(val event: TrideKitEvent) : SceneSignal
    class State(val change: TrideKitStateChange) : SceneSignal
    class Problem(val diagnostic: TrideKitDiagnostic) : SceneSignal
}

/** The core's listener calls, on the ticking thread — kept in order until their frame is applied. */
internal class SceneSignals {
    private val lock = Any()
    private val raised = ArrayList<SceneSignal>()

    fun add(signal: SceneSignal) { synchronized(lock) { raised += signal } }

    fun drain(): List<SceneSignal> = synchronized(lock) {
        if (raised.isEmpty()) emptyList() else ArrayList(raised).also { raised.clear() }
    }
}

/**
 * One tick prepared on the preparation thread — applying it on the main thread asks the core nothing.
 * [pack]: a standing scene's packet without a tick ([packStill]) — counted in no statistics, a wake that finds it
 * unfinished is not late. [step]: a [pack] made by a zero-time tick ([prepare]), the core having none to pack from.
 */
internal class PreparedFrame(val dtMs: Float, val pack: Boolean = false, val step: Boolean = false) {
    private val done = CountDownLatch(1)
    @Volatile private var finished = false

    // Written on the preparation thread before `finished`, read on the main thread after it.
    var result: TickResult? = null; private set
    var failure: Exception? = null; private set
    var signals: List<SceneSignal> = emptyList(); private set
    /** [packStill] found nothing to pack: the core has not ticked since its load or a reset (or gave the executor no channel). */
    var unticked: Boolean = false; private set
    /** Thread time of the tick and of taking its packet, ns. */
    var tickNs: Long = 0L; private set
    var pullNs: Long = 0L; private set

    val isDone: Boolean get() = finished

    /** Block until the preparation thread finished it. */
    fun await() { done.await() }

    /**
     * The tick, its signals and the packet it packed for [executor] (`null`: no view to draw into), on the preparation
     * thread. [fails]: a check's word that this step's tick throws.
     */
    fun prepare(core: TrideScene, inbox: SceneSignals, executor: FrameExecutor? = null, fails: (() -> Boolean)? = null) {
        try {
            if (fails?.invoke() == true) error("the step's tick was failed by a check")
            val t0 = System.nanoTime()
            val tick = core.tick(dtMs)
            result = tick
            val t1 = System.nanoTime()
            tickNs = t1 - t0
            // The listeners fired during the tick, on this thread: they are this frame's.
            signals = inbox.drain()
            FaultPoints.at?.invoke(FaultPoints.READS)
            // The executor's packet, which the tick just packed, taken and checked here.
            executor?.prepare()
            pullNs = System.nanoTime() - t1
        } catch (e: Exception) {
            failure = e
            // What the tick told before the failure stays: the runtime hands it out once.
            signals += inbox.drain()
        } finally {
            finished = true
            done.countDown()
        }
    }

    /**
     * The scene as it stands packed for [executor]: no tick, no write of the scene; the render knobs and what the
     * executor told the core are in it. Nothing packed (a scene not ticked since its load or a reset): [unticked].
     */
    fun packStill(core: TrideScene, executor: FrameExecutor) {
        try {
            FaultPoints.at?.invoke(FaultPoints.PACK)
            if (core.framePackStill()) executor.prepare() else unticked = true
        } catch (e: Exception) {
            failure = e
        } finally {
            finished = true
            done.countDown()
        }
    }
}

/** What the background tick did (`TrideKitScene.preparationReport`). */
internal class PreparationCounters {
    var wakes = 0L
    var applied = 0L
    var unfinished = 0L
    var tickNs = 0L
    var pullNs = 0L
    var applyNs = 0L
    var settleWaitNs = 0L
}
