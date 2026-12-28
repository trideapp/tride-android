/**
 * A scene's build into a view in two phases: the frame of the build is prepared on TrideKit's build thread — the
 * executor's port, the runtime's first tick and its packet — and applied to the view on the main thread in steps, a
 * share of each display frame.
 *
 * Internal API:
 *   - `SceneBuildQueue.post(build, job)` — the one build thread of the process (below the preparation thread's
 *     priority): one build at a time, in order; a build cancelled before its turn never starts.
 *   - `SceneBuild` — one build: its target bridge, its frame (`BuildFrame`), its state (`cancel`, `awaitPrepared`,
 *     `awaitStopped`, `handOver`), the applying steps and the numbers (`report`); `SyncWait` — how long the app's
 *     synchronous calls may wait for its first frame.
 *   - `ExecutorLoad` — the frame executor's load: the port and tables on the build thread, the executor made on the main
 *     thread between them and the build's frame.
 *   - `SceneBuildListener` — the view hears the build: about to apply (the frame's opacity), applied, failed.
 *
 * Non-obvious constraints:
 *   - The build thread touches the runtime and pure code only — never a Filament object, the view or the scene's state.
 *   - A started build checks for its cancel between the runtime's calls; a call itself is never cut. `awaitStopped`
 *     waits for the call in progress (a scene closing must not close its runtime under it); a build handed over to the
 *     main thread (`handOver`) has none in progress and stops at once when cancelled.
 */
package studio.tride.kit

import studio.tride.core.TickResult
import studio.tride.core.TrideMaterialGraphProblem
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideRenderSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** The process's one build thread. */
internal object SceneBuildQueue {
    const val THREAD_NAME: String = "tride-scene-build"

    private val queue: HostQueue by lazy { buildQueue(THREAD_NAME) }

    fun post(build: SceneBuild, job: () -> Unit) {
        queue.post(Runnable { if (build.start()) job() })
    }

    /** [job] on the build thread after every build posted before it. */
    fun after(job: () -> Unit) { queue.post(Runnable(job)) }
}

/** The view hears its scene's build. */
internal interface SceneBuildListener {
    /** The first step is about to run on the main thread; [transparent] = the scene's frame has alpha. */
    fun applying(transparent: Boolean) = Unit

    /** The scene is on the bridge whole; its first frame is due. */
    fun built() = Unit

    /** The scene could not be built ([error] said to the scene's diagnostics); the bridge holds nothing of it. */
    fun failed(error: Exception) = Unit

    /** The build was let go after it began to apply (the scene closed, or built elsewhere): the bridge holds part of it. */
    fun cancelled() = Unit
}

/**
 * One applying step: [name] for the numbers, [run] on the main thread. [ready]: the step runs only once it says so —
 * asked again on the next share of a frame; the synchronous path waits for it ([wait]; `false`: not in the time that
 * path may wait, the view's frames ask on). [ownShare]: the step begins a share of a frame, never ends another step's.
 */
internal class BuildStep(
    val name: String,
    val ready: (() -> Boolean)? = null,
    val wait: () -> Boolean = { true },
    val ownShare: Boolean = false,
    val run: () -> Unit,
)

/**
 * How long the app's synchronous calls (the view's `scene` setter, the desktop view's constructor, `tickOnce`, `advance`,
 * `reset`) may sleep for a build's first frame: work is done whole, a wait for what other threads bring is not the main
 * thread's. What is left of the build goes on with the view's frames, as a build off the main thread. The whole rule is
 * here: the numbers, and what they count over — [LIMIT_NS] in any [WINDOW_NS] for every scene, view and call of the main
 * thread together ([spent]; a feed makes its cards in neighbouring frames, not in one call), and within it [EMPTY_NS] a
 * build while nothing is on its way.
 */
internal class SyncWait(private val spent: Spent = Spent.main) {
    /** What this build slept, and how much of it with nothing on its way. */
    var sleptNs = 0L
        private set
    var emptyNs = 0L
        private set

    /**
     * Runs [nap] with how long it may sleep, ns: [upToNs] or what is left. [emptyStep]: nothing is on its way, a step
     * brought no packet. `false`: no more waiting, nothing ran.
     */
    fun sleep(emptyStep: Boolean, upToNs: Long, nap: (Long) -> Unit): Boolean {
        val left = minOf(spent.left(), if (emptyStep) EMPTY_NS - emptyNs else Long.MAX_VALUE)
        if (left <= 0L) return false
        val took = spent.time { nap(minOf(upToNs, left)) }
        sleptNs += took
        if (emptyStep) emptyNs += took
        return true
    }

    /** The sleeps of the main thread in the last [WINDOW_NS]; its thread only, so without a lock. */
    internal class Spent(private val now: () -> Long = System::nanoTime) {
        private class Nap(val from: Long, val to: Long)

        private val naps = ArrayDeque<Nap>()

        /** What a sleep that begins now may take, ns. */
        fun left(): Long {
            val since = now() - WINDOW_NS
            while (naps.isNotEmpty() && naps.first().to - since <= 0L) naps.removeFirst()
            return LIMIT_NS - naps.sumOf { it.to - maxOf(it.from - since, 0L) - since }
        }

        fun time(nap: () -> Unit): Long {
            val from = now()
            nap()
            val to = now()
            if (to - from > 0L) naps += Nap(from, to)
            return to - from
        }

        /** A check's own start: what checks before it slept is not its limit. */
        fun forget() = naps.clear()

        companion object {
            val main = Spent()
        }
    }

    companion object {
        /** All sleeps of the main thread in any [WINDOW_NS]: with one scene's work under a frozen frame's 0.7 s. */
        const val LIMIT_NS = 500_000_000L
        const val WINDOW_NS = 5_000_000_000L

        /** A build's, for a rest of the frame that does not come. */
        const val EMPTY_NS = 100_000_000L
    }
}

/** The build stopped: cancelled (the view or scene went, another build took its place). */
internal class BuildCancelled : RuntimeException("the scene's build was cancelled")

/** Everything a build applies, prepared off the main thread. */
internal class BuildFrame {
    /** The scene cannot be built ([IllegalStateException] `scene not built: …`) or a read failed. */
    var failure: Exception? = null
    var materialProblems: List<TrideMaterialGraphProblem> = emptyList()

    /** The scene's render settings with the build's knobs, for what the host does by them. */
    var renderSettings: TrideRenderSettings? = null
    /** The scene's frame has alpha: the view's surface is made for it. */
    var transparent: Boolean = false

    var tick: TickResult? = null
    var tickFailure: Exception? = null
    /** The executor's resource portion, sent before the first tick; `null`: none went out. */
    var portion: ResourcePortion? = null
    var signals: List<SceneSignal> = emptyList()
}

/**
 * The frame executor's load of one build: [port] on the build thread (the core's decisions, the resources' tables), then
 * the executor made on the main thread ([opened]), then the build's frame. Each part runs once, where it comes first.
 */
internal class ExecutorLoad {
    private val claimed = java.util.concurrent.atomic.AtomicBoolean()
    private val ported = CountDownLatch(1)

    /** The channel's functions and the scene's port; 0 = none ([why]). */
    var functions = 0L
    var port = 0L
    var resources: ExecutorResources? = null
    var why: String? = null

    /** The main thread made the executor, or found it could not ([why]); never again. */
    var opened = false

    /** This build made the bridge's executor (a build let go before it applied closes it). */
    var made = false

    /** `true` once: the caller makes the port. */
    fun claim(): Boolean = claimed.compareAndSet(false, true)

    fun portMade() = ported.countDown()

    fun awaitPort() = ported.await()
}

/** One build of a scene into [bridge]. */
internal class SceneBuild(
    val bridge: FilamentSceneBridge,
    val assets: KitAssets?,
    /** The view; a synchronous build has none until its call returned with the first frame still to come. */
    var listener: SceneBuildListener?,
    /** The host's knobs when the build started (its settings are read with them). */
    val knobs: TrideRenderOverrides?,
    /** One more executor for the show under way ([OneMoreExecutor]): the view's camera and its statistics go on. */
    val again: Boolean = false,
) {
    private val state = AtomicInteger(QUEUED)
    @Volatile private var cancelled = false
    private val preparedLatch = CountDownLatch(1)
    private val stoppedLatch = CountDownLatch(1)
    val frame = BuildFrame()

    val executorLoad = ExecutorLoad()

    /** The applying steps, made on the main thread once the frame is prepared; `null` before. */
    var steps: ArrayDeque<BuildStep>? = null

    // Numbers (ns): queued → prepared, the build thread's time, the main thread's steps.
    val queuedAt: Long = System.nanoTime()
    var preparedAt = 0L
    var prepareNs = 0L
    var appliedAt = 0L
    var mainNs = 0L
    var longestMainNs = 0L
    var mainCalls = 0
    var stepCount = 0
    var syncWaitNs = 0L
    /** The first tick on the build thread: the longest indivisible runtime call of the build. */
    var tickNs = 0L

    /** What the app's synchronous calls may still wait for the first frame. */
    val syncWait = SyncWait()

    /** The core has ticked for this view: by the build's first tick, or by one after that failed. */
    var ticked = false

    /** A step for the first frame's rest failed: the build waits for no more of it. */
    var restFailed = false

    /** The executor told the core of something, and no pack was asked for since. */
    private var told = false
    private var answers = 0

    /** An `apply` ended; [needsPack]: the executor has told the core of what it could not take. */
    fun applied(needsPack: Boolean) { told = told || needsPack }

    /** A pack is asked for, the core's answer to what it was told so far; what it is told from now on waits for another. */
    fun answerAsked() {
        if (told) answers++
        told = false
    }

    /**
     * The core answered all it was told: what stands in for a refused package or a failed picture comes with that packet,
     * and before it the frame lacks the object. [MOST_ANSWERS] at most — a refusal in every packet would show nothing.
     */
    val answered: Boolean get() = !told || answers >= MOST_ANSWERS

    val isCancelled: Boolean get() = cancelled
    private var signalsTaken = false

    /** The first tick's signals go to the scene once: `true` the first time (main thread). */
    fun takeSignals(): Boolean {
        if (signalsTaken || !isPrepared) return false
        signalsTaken = true
        return true
    }
    val isPrepared: Boolean get() = preparedLatch.count == 0L

    /** At its turn, or after a hand-over: `false` = cancelled before it, or another thread runs it. */
    fun start(): Boolean = state.compareAndSet(QUEUED, RUNNING) || state.compareAndSet(HANDED, RUNNING)

    /**
     * The build thread lets go of the scene with the build unfinished: the main thread has a step to take before the
     * rest ([start] again). Cancelled meanwhile: stopped here.
     */
    fun handOver() {
        if (!state.compareAndSet(RUNNING, HANDED)) return
        if (cancelled && state.compareAndSet(HANDED, DONE)) { preparedLatch.countDown(); stoppedLatch.countDown() }
    }

    /** Between the runtime's calls: a cancelled build stops here. */
    fun check() { if (cancelled) throw BuildCancelled() }

    fun prepared() {
        preparedAt = System.nanoTime()
        preparedLatch.countDown()
    }

    fun stopped() {
        state.set(DONE)
        stoppedLatch.countDown()
    }

    /** The view or scene went, or another build took the scene: nothing more is prepared or applied. */
    fun cancel() {
        cancelled = true
        if (state.compareAndSet(QUEUED, DONE) || state.compareAndSet(HANDED, DONE)) {
            preparedLatch.countDown()
            stoppedLatch.countDown()
        }
    }

    fun awaitPrepared() { preparedLatch.await() }

    /** Until the runtime's call in progress (if any) returned and the build thread let go of the scene. */
    fun awaitStopped() { stoppedLatch.await() }

    var longestStepNs = 0L
    var longestStep = ""
    private var stepsNs = 0L
    private var stepsTimed = 0

    /**
     * What [step] will take on the main thread, foreseen from this build's steps so far: their mean, or the last step of
     * its kind; 0 before the first.
     */
    fun foresee(step: BuildStep): Long {
        val mean = if (stepsTimed == 0) 0L else stepsNs / stepsTimed
        // A step of a kind seen before (its name's first word) takes about as long.
        return maxOf(mean, lastByKind[step.name.substringBefore(' ')] ?: 0L)
    }

    private val lastByKind = HashMap<String, Long>()

    /** [step] took [ns] on the main thread. */
    fun stepTook(step: BuildStep, ns: Long) {
        stepsNs += ns
        stepsTimed++
        lastByKind[step.name.substringBefore(' ')] = ns
        if (ns > longestStepNs) { longestStepNs = ns; longestStep = step.name }
    }

    /** One main-thread call into the build that took [ns]. */
    fun mainCall(ns: Long) {
        mainCalls++
        mainNs += ns
        if (ns > longestMainNs) longestMainNs = ns
    }

    fun report(): Map<String, Double> {
        val ms = { ns: Long -> ns / 1e6 }
        return mapOf(
            "prepareMs" to ms(prepareNs), "queuedToPreparedMs" to ms(preparedAt - queuedAt),
            "queuedToAppliedMs" to ms(appliedAt - queuedAt), "mainMs" to ms(mainNs), "longestMainMs" to ms(longestMainNs),
            "mainCalls" to mainCalls.toDouble(), "steps" to stepCount.toDouble(), "syncWaitMs" to ms(syncWaitNs),
            "longestStepMs" to ms(longestStepNs), "tickMs" to ms(tickNs),
        )
    }

    private companion object {
        const val QUEUED = 0
        const val RUNNING = 1
        const val DONE = 2
        const val HANDED = 3

        /** As in the web player and TrideKit iOS. */
        const val MOST_ANSWERS = 4
    }
}
