/**
 * A scene's build into a view in two phases: the frame of the build is prepared on TrideKit's build
 * thread — every read from the runtime, its first tick, the packed meshes, the package and map keys — and applied
 * to the bridge on the main thread in steps, a share of each display frame.
 *
 * Internal API:
 *   - `SceneBuildQueue.post(build, job)` — the one build thread of the process (below the preparation thread's
 *     priority): one build at a time, in order; a build cancelled before its turn never starts.
 *   - `SceneBuild` — one build: its target bridge, its frame (`BuildFrame`), its state (`cancel`, `awaitPrepared`,
 *     `awaitStopped`), the applying steps and the numbers (`report`).
 *   - `BuildFrame` — what the main thread applies: the scene record, the node materials' packages, the generator
 *     list, the reads of the build (`CorePulls`), the environment's maps, the first tick and its reads.
 *   - `KeyedBytes` — bytes with their SHA-256 content key, taken off the main thread (the engine shares packages
 *     and lighting maps by it).
 *   - `SceneBuildListener` — the view hears the build: about to apply (the frame's opacity), applied, failed.
 *
 * Non-obvious constraints:
 *   - The build thread touches the runtime and pure code only (routing, `MeshPacking`, `RecordScene`, hashing) —
 *     never a Filament object, the view or the scene's dispatch state.
 *   - A started build checks for its cancel between the runtime's calls; a call itself is never cut. `awaitStopped`
 *     waits for the call in progress (a scene closing must not close its runtime under it).
 *   - A build's numbers are the main thread's: every step's time, the longest call into the build on it, the wait.
 */
package studio.tride.kit

import studio.tride.core.TickResult
import studio.tride.core.TrideDatablockMesh
import studio.tride.core.TrideEnvironmentFrame
import studio.tride.core.TrideGeneratorDescriptor
import studio.tride.core.TrideMaterialGraph
import studio.tride.core.TrideMaterialGraphProblem
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideRenderSettings
import studio.tride.core.TrideSceneRecord
import studio.tride.kit.record.RecordScene
import java.security.MessageDigest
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

/** Bytes and the SHA-256 of their content, taken where the bytes were read. */
internal class KeyedBytes(val key: String, val bytes: ByteArray) {
    companion object {
        fun of(bytes: ByteArray): KeyedBytes = KeyedBytes(sha256(bytes), bytes)

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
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
 * One applying step: [name] for the numbers, [run] on the main thread, answered from [pulls] (`null` = the build's
 * reads); [bytes] = what it hands Filament, when known (its cost is foreseen from it). [ready]: the step runs only
 * once it says so — asked again on the next share of a frame (work Filament does on other threads); the
 * synchronous path waits for it ([wait]).
 */
internal class BuildStep(
    val name: String,
    val pulls: CorePulls? = null,
    val bytes: Long = 0L,
    val ready: (() -> Boolean)? = null,
    val wait: () -> Unit = {},
    val run: () -> Unit,
) {
    fun on(reads: CorePulls): BuildStep = BuildStep(name, reads, bytes, ready, wait, run)
}

/** The build stopped: cancelled (the view or scene went, another build took its place). */
internal class BuildCancelled : RuntimeException("the scene's build was cancelled")

/** Everything a build applies, prepared off the main thread. */
internal class BuildFrame {
    /** The scene cannot be built ([IllegalStateException] `scene not built: …`) or a read failed. */
    var failure: Exception? = null
    lateinit var record: TrideSceneRecord
    lateinit var built: RecordScene
    /** `setDrawVisibility` refused: said at the first step. */
    var drawVisibilityProblem: String? = null

    /** One node-material package: refused by this device ([why]) or loaded from [bytes]. */
    class Package(val slug: String, val family: String, val graph: TrideMaterialGraph, val bytes: KeyedBytes, val why: String?)
    val packages = ArrayList<Package>()
    var materialSlugs = 0
    var materialProblems: List<TrideMaterialGraphProblem> = emptyList()

    var generators: List<TrideGeneratorDescriptor> = emptyList()
    /** The module meshes' draw parts, packed: by part uid and content hash (`CorePulls.key`). */
    val modulePacked = HashMap<String, PackedStreams>()
    /** File meshes' tangent frames (gltfio's layout), made on the build thread. */
    val fileFrames = PreparedFrames()
    /** The scene's pictures: standard maps' bytes in direct buffers, node materials' layers decoded. */
    val pictures = PreparedPictures()
    /** The datablock nodes' meshes drawn in the built-in layout, packed: by the mesh read, one packing per upload. */
    val parametricPacked = java.util.IdentityHashMap<TrideDatablockMesh, MutableList<PackedStreams>>()
    var deformedNodes: List<String> = emptyList()
    /** The runtime's reads before the first tick (the materialize steps). */
    val before = CorePulls()
    /** Archive bytes the steps' pictures read, by uri. */
    val assetBytes = HashMap<String, ByteArray?>()

    /** The scene's render settings with the build's knobs. */
    var renderSettings: TrideRenderSettings? = null
    var environment: TrideEnvironmentFrame? = null
    var environmentLight: KeyedBytes? = null
    var environmentSky: ByteArray? = null
    /** Problems the environment's reads met: (subject, message), in order. */
    val environmentProblems = ArrayList<Pair<String, String>>()
    val transparent: Boolean get() = environment?.transparent ?: false

    var tick: TickResult? = null
    var tickFailure: Exception? = null
    var signals: List<SceneSignal> = emptyList()
    var routed: RoutedMutations? = null
    /** The first tick's reads (`CorePulls.prefetch`). */
    var first: CorePulls = CorePulls()
}

/** One build of a scene into [bridge]. */
internal class SceneBuild(
    val bridge: FilamentSceneBridge,
    val assets: KitAssets?,
    val listener: SceneBuildListener?,
    val backend: String,
    /** The host's knobs when the build started (its settings are read with them). */
    val knobs: TrideRenderOverrides?,
) {
    private val state = AtomicInteger(QUEUED)
    @Volatile private var cancelled = false
    private val preparedLatch = CountDownLatch(1)
    private val stoppedLatch = CountDownLatch(1)
    val frame = BuildFrame()

    /** The applying steps, made on the main thread once the frame is prepared; `null` before. */
    var steps: ArrayDeque<BuildStep>? = null
    var applying = false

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

    val isCancelled: Boolean get() = cancelled
    private var signalsTaken = false

    /** The first tick's signals go to the scene once: `true` the first time (main thread). */
    fun takeSignals(): Boolean {
        if (signalsTaken || !isPrepared) return false
        signalsTaken = true
        return true
    }
    val isPrepared: Boolean get() = preparedLatch.count == 0L

    /** On the build thread at its turn: `false` = cancelled before it, never started. */
    fun start(): Boolean {
        if (!state.compareAndSet(QUEUED, RUNNING)) return false
        return true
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
        if (state.compareAndSet(QUEUED, DONE)) { preparedLatch.countDown(); stoppedLatch.countDown() }
    }

    fun awaitPrepared() { preparedLatch.await() }

    /** Until the runtime's call in progress (if any) returned and the build thread let go of the scene. */
    fun awaitStopped() { stoppedLatch.await() }

    var longestStepNs = 0L
    var longestStep = ""
    private var stepsNs = 0L
    private var stepsTimed = 0

    private var weighedNs = 0L
    private var weighedBytes = 0L

    /**
     * What [step] will take on the main thread, foreseen from this build's steps so far: their mean, the last step of
     * its kind, or more for a step handing Filament many bytes (at the rate the weighed steps went); 0 before the first.
     */
    fun foresee(step: BuildStep): Long {
        val mean = if (stepsTimed == 0) 0L else stepsNs / stepsTimed
        // A step of a kind seen before (its name's first word: `node`, `module`, `trunk`, …) takes about as long.
        val kind = lastByKind[step.name.substringBefore(' ')] ?: 0L
        if (step.bytes <= 0L || weighedBytes <= 0L) return maxOf(mean, kind)
        return maxOf(mean, kind, (step.bytes.toDouble() * weighedNs / weighedBytes).toLong())
    }

    private val lastByKind = HashMap<String, Long>()

    /** [step] took [ns] on the main thread. */
    fun stepTook(step: BuildStep, ns: Long) {
        stepsNs += ns
        stepsTimed++
        lastByKind[step.name.substringBefore(' ')] = ns
        if (step.bytes > 0L) { weighedNs += ns; weighedBytes += step.bytes }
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
            "beforeMisses" to frame.before.misses.toDouble(), "firstMisses" to frame.first.misses.toDouble(),
            "longestStepMs" to ms(longestStepNs), "tickMs" to ms(tickNs),
        )
    }

    private companion object {
        const val QUEUED = 0
        const val RUNNING = 1
        const val DONE = 2
    }
}
