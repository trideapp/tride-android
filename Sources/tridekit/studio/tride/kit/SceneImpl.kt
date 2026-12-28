/**
 * `SceneImpl` — the one implementation of `TrideKitScene` for an Android and a desktop JVM host: the runtime
 * (`studio.tride.core.TrideScene`) ticks and packs its frame, the frame executor (`FrameExecutor`) carries the packet
 * out in the view's `FilamentSceneBridge`; the host writes facts and hears events / state changes AFTER the frame that
 * shows them reached Filament. The public class is each platform's own (`tridekit/src/main`, `tridekit-jvm/src/main`,
 * `TrideKitSceneFacadeTest`); the public types its calls take and return are declared here, once.
 *
 * Non-obvious constraints:
 *   - A view's build (`SceneBuild`) runs off the main thread but for the executor and its `apply`; `tickOnce` /
 *     `advance` / `reset` finish it first, what waits for a rest that does not come goes on with the view's frames
 *     (`SyncWait`). No scene is shown in parts. Without the executor or the core's frame channel the build fails.
 *   - Ticks run on TrideKit's preparation thread (`tickMode`): a wake applies the frame it finished, then queues the
 *     next one. A call that steps, pauses, picks or attaches lands the frame in flight first (`settleFrame`).
 *   - A standing scene is packed, not ticked, when its executor or a knob asks (`packStanding`).
 *   - The render knobs are laid over the scene's settings by the runtime, never here.
 *   - The first tick of a view is TrideKit's: its events go ahead of the app's next step, never inside the attach.
 *   - Main thread for every call that steps, draws, touches, subscribes or closes (`checkMain`); the runtime-only
 *     calls take any thread.
 */
@file:OptIn(TrideKitChecks::class)

package studio.tride.kit

import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import studio.tride.core.EvalDiagnostic
import studio.tride.core.TrideBoundInput
import studio.tride.core.TrideDragAxes
import studio.tride.core.TrideHostCamera
import studio.tride.core.TrideInputMapping
import studio.tride.core.TrideInputSource
import studio.tride.core.TrideLayerStateChangeListener
import studio.tride.core.TrideMaterialGraphProblem
import studio.tride.core.TrideOutgoingEventListener
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideRenderSettings
import studio.tride.core.TridePointerPhase
import studio.tride.core.TrideScene
import studio.tride.core.TrideStateChange
import studio.tride.core.TrideValue
import studio.tride.core.frameFunctions
import kotlin.math.min

private const val TAG = TrideLog.KIT

/** The runtime's binding kinds as the kit names them. */
private val BINDING_KINDS = mapOf(
    "number" to TrideKitBindingKind.NUMBER, "bool" to TrideKitBindingKind.BOOL, "enum" to TrideKitBindingKind.ENUM,
    "vec3" to TrideKitBindingKind.VEC3, "quat" to TrideKitBindingKind.QUAT, "color" to TrideKitBindingKind.COLOR,
    "trigger" to TrideKitBindingKind.TRIGGER, "image" to TrideKitBindingKind.IMAGE, "string" to TrideKitBindingKind.STRING,
)

/** A scene event (one of the scene's declared events) as the host hears it, after the frame. */
public data class TrideKitEvent(val name: String, val payload: Map<String, TrideValue>)

/** One state-machine transition with its layer. */
public data class TrideKitStateChange(
    val layerIndex: Int,
    val layerId: String,
    val from: String,
    val to: String,
    val transition: String,
)

/**
 * What kind of value a binding holds. A kind this kit does not know yet is [OTHER] (and said once). An
 * [IMAGE] binding takes the app's pictures through `setImage`; `getBinding` reads its status
 * (`"empty"` / `"loading"` / `"loaded"` / `"failed"`), `setBinding` refuses it. A [STRING] binding is free
 * text: `setBinding(name, TrideValue.String(…))` or a [TrideKitScene.setInputs] batch; the scene checks its
 * length and line breaks on every write.
 */
public enum class TrideKitBindingKind { NUMBER, BOOL, ENUM, VEC3, QUAT, COLOR, TRIGGER, IMAGE, STRING, OTHER }

/** An input a batch refused: the scene never cuts or clamps a value. [code]: `kind`, `variant`, `range`, `length`, `newline`, `computed`, `bound`, `image`, `trigger`. */
public data class TrideKitInputRefusal(val name: String, val code: String, val message: String)

/**
 * What [TrideKitScene.setInputs] did: [applied] inputs written together for the next tick, [rejected] ones (each
 * keeps its previous value), [unknown] names the scene has no input of, and [untouched] inputs a batch can write
 * that this one did not mention (or, in a strict batch that stopped, did not write).
 */
public data class TrideKitInputsReport(
    val applied: List<String>,
    val rejected: List<TrideKitInputRefusal>,
    val unknown: List<String>,
    val untouched: List<String>,
)

/** How a [TrideKitScene.setImage] call ended. */
public sealed interface TrideImageResult {
    /**
     * The picture is in place as [revision] at [width] × [height] px (after the 2048 px fit and the EXIF
     * turn); the next tick lays it over every image field its input is bound to.
     */
    public data class Loaded(val revision: Long, val width: Int, val height: Int) : TrideImageResult

    /** The picture could not be read or decoded: the scene sees `failed` and shows its placeholder. */
    public data class Failed(val reason: String) : TrideImageResult

    /** A newer `setImage` / `imageLoading` / `clearImage` of the same input overtook this call (or the scene closed): nothing changed. */
    public data object Superseded : TrideImageResult
}

/**
 * A binding the scene declares. [options] are an enum's values (empty otherwise); a [computed] binding
 * is derived by the scene from others — read it with `getBinding`, writing it is refused.
 */
public data class TrideKitBinding(
    val name: String,
    val kind: TrideKitBindingKind,
    val options: List<String>,
    val computed: Boolean,
)

/** A node under a screen point; [instanceKey] / [instanceIndex] name a clone of an instanced node. */
public data class TrideKitHit(val node: String, val instanceKey: String?, val instanceIndex: Int?, val distance: Float)

/** Which Tride runtime this app carries: release, commit (empty in a local build), `.trd` format it reads. */
public data class TrideKitBuildInfo(val version: String, val commit: String, val formatVersion: String)

/** Where a [TrideKitDiagnostic] comes from. */
public enum class TrideKitDiagnosticKind {
    /** An expression or binding the scene could not evaluate this tick; subject = its address. */
    EVALUATION,

    /** Something the scene needs and the device could not load (environment, material, mesh, texture); subject = it. */
    LOAD,

    /** Not raised any more: a change that cannot be shown is a [RUNTIME] diagnostic of subject `core`, its address in the message. */
    POINTER,

    /** A runtime call that failed (subject = the call), and what the runtime says of the scene (`core`, `partialDraw`). */
    RUNTIME,
}

/** A problem the scene met. Each (kind, subject, message) is reported once, after the frame it happened in. */
public data class TrideKitDiagnostic(
    val kind: TrideKitDiagnosticKind,
    val subject: String,
    val message: String,
    /**
     * The problem's name where every host shares one: `material.package-missing`, `material.package-stale`,
     * `material.package-version`, `material.package-refused`, `material.picture-refused`,
     * `material.package-renderer-refused` (a node material drawn plainly); `material.glass-simplified`
     * (glass on an object whose look draws none); `host` (the scene drawn in part, subject `partialDraw`);
     * `scene.first-frame-stalled` (the scene did not come whole in 10 s) and `runtime` (it is not drawn any
     * more, the view keeps its last picture), subject `frameExecutor`; `core.notice` (a notice of the
     * runtime, subject `core`); `environment.map-without-diffuse`, `environment.light-not-built`, `environment.sky-not-drawn` (subject
     * `/environments`), `view.grading-not-built`, `view.pixelation-not-built` (`/render_settings`): a part of the
     * scene's look the renderer could not draw as written; `null` otherwise.
     */
    val code: String? = null,
)

/** Where a host script ([TrideKitScene.advance]) ended. */
public sealed interface TrideKitAdvance {
    /** Ticks the runtime ran. */
    public val ticks: Long

    /** Every step ran. */
    public data class Completed(override val ticks: Long) : TrideKitAdvance

    /** The script stopped at [step] (zero-based) because of [reason], e.g. a wait that ran out of time. */
    public data class Stopped(val step: Int, val reason: String, override val ticks: Long) : TrideKitAdvance
}

public class MissingBindingsException(public val missing: List<String>, public val declared: List<String>) :
    Exception("scene does not declare bindings: ${missing.joinToString()} (declared: ${declared.joinToString()})")

public fun interface Subscription { public fun cancel() }

internal class SceneImpl private constructor(trdBytes: ByteArray) : AutoCloseable {
    companion object {
        /**
         * The only way to a scene. It is opened to the core's notices here, once whole, never in its constructor: the
         * main thread hands them to every open scene, whatever thread loads this one. Those before come by its cursor.
         */
        fun load(trdBytes: ByteArray): SceneImpl = SceneImpl(trdBytes).also(CoreNotices::open)

        const val DEFAULT_AUDIO_INPUT: String = "music"

        /** The longest step one display frame makes (two 60 Hz frames). */
        const val MAX_DT_MS: Float = 33.4f

        val buildInfo: TrideKitBuildInfo
            get() = native {
                // As every first call into the core: the host's native library before JNA looks for the core.
                loadHostNatives()
                studio.tride.core.buildInfo()
            }.let { TrideKitBuildInfo(it.version, it.commit, it.formatVersion) }

        @Volatile
        var defaultTickMode: TrideKitTickMode = TrideKitTickMode.BACKGROUND

        /** The longest a waiting executor goes without `apply`. */
        private const val EXECUTOR_PUMP_MS = 100L
        /** The synchronous build's longest sleep for an answer on its way before it applies again. */
        private const val ARRIVAL_WAIT_NS = 50_000_000L
        /** The synchronous build, no answer on its way: the sleep before the next look at the uploads. */
        private const val UPLOAD_WAIT_NS = 1_000_000L
        /** The synchronous build, the last zero-time step without a packet: the sleep before the next (a display frame). */
        private const val EMPTY_STEP_WAIT_NS = 16_000_000L
        private fun nap(ns: Long) = Thread.sleep(ns / 1_000_000L, (ns % 1_000_000L).toInt())
        /** A full frame's late rest, the scene standing: one pack this often. */
        private const val REST_STEP_MS = 1_000L

        /**
         * Checks: asked before each tick of no time — a build's first, a full frame's steps, a
         * standing scene's, a reset's —, on the thread that ticks it; `true` — the core's tick throws there; `null`:
         * every step ticks.
         */
        @Volatile
        var zeroStepFailsForChecks: (() -> Boolean)? = null

        /** Throws where [zeroStepFailsForChecks] says so. */
        fun failZeroStepForChecks() {
            if (zeroStepFailsForChecks?.invoke() == true) error("the step's tick was failed by a check")
        }

        /** A node's address among the packets' handles (`TrideScene.frameHandles`). */
        private const val NODE_ADDRESS = "node/"

        /** A build applied without a view's frames: one share every this many ms. */
        private const val PUMP_MS = 16L
        /** A view that applied nothing for this long applies nothing now: the pump takes over. */
        private const val PUMP_IDLE_NS = 50_000_000L

        /**
         * The core's material problems a scene tells (`materialGraphProblems`: stale / version records, a
         * package the archive does not hold): once per material and code, in the core's words.
         */
        internal fun materialProblemsToTell(problems: List<TrideMaterialGraphProblem>): List<TrideMaterialGraphProblem> =
            problems.distinctBy { it.slug to it.code }

        /**
         * The core's notices are taken before (the first take tells the runtime to leave the log to TrideKit)
         * and after the load (its own notices).
         */
        private fun loadCore(trdBytes: ByteArray): TrideScene = native {
            loadHostNatives()
            CoreNotices.pull()
            try { TrideScene.load(trdBytes) } finally { CoreNotices.pull() }
        }

        /**
         * The first call into the runtime loads `libtride_ffi.so` through JNA. On a device whose ABI the
         * runtime is not built for (a 32-bit phone, an app without `abiFilters`) that is a `LinkageError`
         * — say so instead of letting a bare `UnsatisfiedLinkError` reach the app.
         */
        private inline fun <T> native(call: () -> T): T = try {
            call()
        } catch (e: LinkageError) {
            throw runtimeUnavailable(e)
        }
    }

    private val core: TrideScene = loadCore(trdBytes)
    private var bridge: FilamentSceneBridge? = null
        // A bridge disposed behind the view's back (a host calling `dispose` itself) is no bridge.
        get() = field?.takeUnless { it.isDisposed }
    /** The bridge this scene draws through now (`null` while no live view shows it). */
    internal val attachedBridge: FilamentSceneBridge? get() = bridge

    // Signals of the frame being shown, told one by one after its dispatch (main thread).
    private val inbox = ArrayDeque<SceneSignal>()
    /** [deliverSignals] is at its queue: a step a handler makes adds to it and leaves the telling to it. */
    private var telling = false
    /**
     * Signals of the zero-time step an attach runs (the view's first frame, whole): TrideKit's step, not the
     * host's, so they wait and go ahead of the next step's ([play]'s first frame, [tickOnce], [advance]), not
     * inside the attach (a Compose `AndroidView` factory): the initial `onEnter` events reach the handlers
     * subscribed before [play], as the first step's.
     */
    private val heldSignals = ArrayList<SceneSignal>()
    /** The scene's life, a new one with each [reset]: a build let go in the life before keeps no signals for this one. */
    private var life = 0
    /** The runtime's listener calls, on whichever thread ticks; moved to [inbox] with their frame. */
    private val coreSignals = SceneSignals()
    /** The adaptive-load policy's side of the scene (`Adaptation.kt`); its view applies the decision. */
    internal val policy = SceneAdaptation(core) { message -> report(TrideKitDiagnosticKind.RUNTIME, "adaptation", message) }
    private val eventHandlers = LinkedHashMap<Long, (TrideKitEvent) -> Unit>()
    private val stateHandlers = LinkedHashMap<Long, (TrideKitStateChange) -> Unit>()
    private val diagnosticHandlers = LinkedHashMap<Long, (TrideKitDiagnostic) -> Unit>()
    /** How many of the process's core notices ([CoreNotices]) this scene has handed to its diagnostics. */
    private var coreNoticeCursor = 0
    private var nextSubscription = 1L

    private val mainHandler = mainQueue
    /** The sound the scene hears; its sources feed the runtime from their own threads. */
    internal val audio = SceneAudioInputs(heldResets(coreAudioRuntime(core))) { input, key, message ->
        val kind = if (key == "decode" || key == "format") TrideKitDiagnosticKind.LOAD else TrideKitDiagnosticKind.RUNTIME
        mainHandler.post { if (!closed) reportNow(kind, "audio.$input", message) }
    }
    /** [runtime] with a reset asked on the main thread held while a build is in progress (it takes the runtime's lock). */
    private fun heldResets(runtime: AudioRuntime): AudioRuntime = object : AudioRuntime by runtime {
        override fun resetAudio(input: String) {
            if (!isMainThread() || build == null) { runtime.resetAudio(input); return }
            heldCalls += {
                try { runtime.resetAudio(input) } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "audio.$input", "reset failed: ${e.message ?: e}") }
            }
        }
    }

    /** The app's decoded pictures by `(input, revision)`: the executor's questions are answered from here. */
    private val pictures = HostPictureStore()
    private val imageRequests = HostImageRequests()
    /** Inputs whose kept pictures may change at the next tick (a new picture, a failure, a clear). */
    private val picturesToPrune = LinkedHashSet<String>()
    @Volatile private var closed = false
    /** The view asks before it forwards a touch or a size: a closed scene on screen draws nothing more. */
    internal val isClosed: Boolean get() = closed
    public var isPlaying: Boolean = false
        private set

    /** What the executor's last `apply` said. */
    private var executorApplied = FrameExecutor.Applied(FrameExecutor.OK, 0, 0, 0, false)
    /** When the queued R6 pump runs (ms of `System.nanoTime`), 0 = none queued: one at a time, the sooner wins. */
    private var executorPumpDue = 0L
    /** A pump came while the view's loop stood (the app in the background): it runs once the loop is back. */
    private var executorPumpHeld = false
    /** A waiting executor applied without a frame (R6); the view draws what changed. */
    private val executorPump = Runnable {
        executorPumpDue = 0L
        runExecutorPump()
    }
    /** An answer landed off the main thread: the pump at once (R6), one message for the answers that land meanwhile. */
    private val answerQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val answerPump = Runnable {
        answerQueued.set(false)
        pumpExecutorIn(0L)
    }

    /** Whether the app has heard that this show's rest does not come. */
    private var firstShowStall = FirstShowStall()
    /**
     * A full frame's rest does not come by itself (the executor stopped waiting for it, or a tick for it failed): the
     * scene shows what came, and steps for the rest.
     */
    internal var awaitsFrameRest = false
        private set
    /**
     * No tick succeeded since one that was to pack the standing scene's frame failed: the executor's `ready` is of the
     * frame before.
     */
    private var tickOwed = false
    /** When the next step for the rest runs (ms of `System.nanoTime`), 0 = none queued. */
    private var restStepDue = 0L
    private val restStep = Runnable {
        restStepDue = 0L
        if (awaitsFrameRest && !closed) {
            // The app in the background applies nothing; a playing scene's own ticks pack the rest.
            if (bridge?.loopStanding != true) packStanding()
            stepRestIn(REST_STEP_MS)
        }
    }

    /**
     * A standing scene needs a packet and no tick is coming: its executor has something to tell the core (a refusal, a
     * failed resource, its load's end), or the app moved a render knob.
     */
    private var executorPackQueued = false
    /** A pack was asked for while a frame was in flight, which may have packed before it: another follows that frame. */
    private var executorPackAgain = false
    private val executorPack = Runnable {
        executorPackQueued = false
        packStanding()
    }

    private fun queueExecutorPack() {
        if (executorPackQueued) return
        executorPackQueued = true
        mainQueue.post(executorPack)
    }

    /**
     * The standing scene packed as it is ([PreparedFrame.packStill]: no tick, no event, no write of the scene). A pack is
     * as long as the scene is heavy and no share of a frame cuts it, so it runs where the scene's ticks run: on the
     * preparation thread, applied in a frame's share once it is done ([landPack]); on this thread only when the app ticks
     * here ([TrideKitTickMode.MAIN_THREAD]). A playing scene's next tick packs by itself. [load] `false`: the app's own
     * call, which takes from this scene's frame only ([FrameShare.charge]); a pack that waits for its share is a load.
     */
    private fun packStanding(load: Boolean = true) {
        val exec = bridge?.frameExecutor ?: return
        if (closed || isPlaying || build != null) return
        val runtime = core
        if (tickMode == TrideKitTickMode.MAIN_THREAD) {
            inShare(load = load) { apply(PreparedFrame(0f, pack = true).also { it.packStill(runtime, exec) }, lands = true) }
            return
        }
        if (inFlight != null) {
            executorPackAgain = true
            return
        }
        val frame = PreparedFrame(0f, pack = true)
        inFlight = frame
        ScenePreparation.post {
            frame.packStill(runtime, exec)
            mainQueue.post { landPack(frame) }
        }
    }

    /**
     * One zero-time step of a standing scene the core has not ticked since its load or a reset, every tick so far
     * failed: before a first tick it packs nothing, and no other tick is coming. TrideKit's step, not the host's, so its
     * signals wait for the host's next one ([heldSignals]); it runs where the scene's ticks run.
     */
    private fun stepStanding(exec: FrameExecutor) {
        if (tickMode == TrideKitTickMode.MAIN_THREAD) {
            tickAndDispatch(0f, holdSignals = true)
            return
        }
        sealStep()
        val runtime = core
        val signals = coreSignals
        val frame = PreparedFrame(0f, pack = true, step = true)
        inFlight = frame
        ScenePreparation.post {
            frame.prepare(runtime, signals, exec, zeroStepFailsForChecks)
            mainQueue.post { landPack(frame) }
        }
    }

    /** The standing scene's pack, made off this thread: applied unless a step of the app's or a wake took it first. */
    private fun landPack(frame: PreparedFrame) {
        if (inFlight !== frame || closed) return
        whenShareAllows {
            if (inFlight === frame && !closed) {
                inFlight = null
                apply(frame, lands = true)
            }
        }
    }

    /**
     * What a display frame gives the scenes' builds and executors on the main thread: one half for every call of the
     * frame, whichever scene's. The scene's view tells the display's frames ([displayFrame]).
     */
    internal val frameShare = FrameShare()

    /**
     * When the main-thread call in progress uses up the frame's share (`System.nanoTime`): what the executor's `apply`
     * and the build's steps in it may take is what the frame has left. 0: no call with a share, an `apply` has half a
     * frame of its own (the app's own call).
     */
    private var shareEndsNs = 0L

    /**
     * [call] with what the display frame has left of its share, the executor's `apply` in it included; [unlimited]:
     * the app waits for the whole of it. Inside another call: that call's share. What the outermost call took is the
     * frame's; [load]: of every scene's ([FrameShare.charge]).
     */
    private inline fun inShare(unlimited: Boolean = false, load: Boolean = true, call: () -> Unit) {
        val outer = shareEndsNs
        val start = System.nanoTime()
        shareEndsNs = when {
            unlimited -> FrameExecutor.NO_LIMIT
            outer != 0L -> outer
            else -> start + frameShare.left(start)
        }
        try {
            call()
        } finally {
            shareEndsNs = outer
            if (outer == 0L) {
                val end = System.nanoTime()
                frameShare.charge(start, end, load)
                // What the call did after its last apply: the next apply's budget ends that much before the share.
                if (lastApplyEndNs >= start) frameShare.tailTook(end - lastApplyEndNs)
            }
        }
    }

    /** When the executor's last `apply` returned (`System.nanoTime`). */
    private var lastApplyEndNs = 0L

    /**
     * [call] in the share of this display frame, or of a later one when this one's is used up: for a call that can wait
     * (an answer's pump, the resource portion). [call] checks itself whether it is still due.
     */
    private fun whenShareAllows(call: () -> Unit) {
        val wait = frameShare.wait(System.nanoTime())
        if (wait == 0L) inShare(call = call) else mainQueue.postDelayed({ whenShareAllows(call) }, wholeMs(wait))
    }

    /** [ns] in the ms a delayed message takes, never sooner than [ns]. */
    private fun wholeMs(ns: Long): Long = (ns + 999_999L) / 1_000_000L

    /** The display of the scene's view began a frame at [frameTimeNanos]; its frames are [periodNs] long ([FramePeriod]). */
    internal fun displayFrame(frameTimeNanos: Long, periodNs: Long) = frameShare.displayFrame(frameTimeNanos, periodNs)

    public var tickMode: TrideKitTickMode = defaultTickMode
        set(value) {
            checkMain()
            if (value == field) return
            settleFrame()
            field = value
        }

    /** The frame the preparation thread is making; at most one per scene. */
    private var inFlight: PreparedFrame? = null
    /** Time of the frames that found [inFlight] unfinished — handed to the next tick. */
    private var carriedMs = 0f
    /** Counters of the background tick ([preparationReport]). */
    private val preparation = PreparationCounters()
    public var partialDrawNotice: String? = null
        private set

    private var lastFrameNanos = 0L

    private var viewportWidth = 0f
    private var viewportHeight = 0f
    /** The size the view last reported, in dp (tests). */
    internal val viewportSize: Pair<Float, Float> get() = viewportWidth to viewportHeight
    /** What the last `setViewport` carried: a tick sends it again only when the view or its camera moved. */
    private var sentViewport: Triple<Float, Float, TrideHostCamera?>? = null

    /** The host's render knobs (a copy: the record's fields are mutable); `null` = none. */
    private var knobs: TrideRenderOverrides? = null
    init {
        core.subscribeEvents(object : TrideOutgoingEventListener {
            override fun onOutgoingEvent(name: String, payload: Map<String, TrideValue>) {
                coreSignals.add(SceneSignal.Event(TrideKitEvent(name, payload)))
            }
        })
        core.subscribeLayerStateChanges(object : TrideLayerStateChangeListener {
            override fun onLayerStateChange(change: TrideStateChange) {
                coreSignals.add(SceneSignal.State(TrideKitStateChange(change.layerIndex.toInt(), change.layerId, change.from, change.to, change.transition)))
            }
        })
        TrideLog.info(TAG) { "loaded TrideScene from ${trdBytes.size} bytes" }
    }

    // ---------------------------------------------------------------------------------------------
    // Host API
    // ---------------------------------------------------------------------------------------------

    private fun checkOpen() = check(!closed) { "TrideKitScene is closed" }

    /**
     * A call that steps the scene, draws, touches, subscribes or closes: the main thread's. The frame runs on it
     * (`FilamentSurfaceView`'s Choreographer), and the dispatch state, the handlers and Filament are unguarded —
     * from another thread such a call crashed the next frame with a `ConcurrentModificationException`.
     */
    private fun checkMain(): Unit = check(isMainThread()) {
        "TrideKitScene: this call belongs to the main thread, it ran on '${Thread.currentThread().name}' — " +
            "switch with withContext(Dispatchers.Main); only the runtime calls (setBinding, trigger, setInputs, …) take any thread"
    }

    internal fun checkOpenOnMain() { checkMain(); checkOpen() }

    /**
     * The scene's declared bindings and authored render settings: static, read once at load, so asking for them
     * never waits for the runtime's lock (a build's first tick holds it).
     */
    private val declaredBindings = core.listBindings()
    private val authoredRenderSettings: TrideRenderSettings? = core.renderSettings()

    public fun availableBindings(): List<TrideKitBinding> {
        checkOpen()
        val unknown = ArrayList<Pair<String, String>>()
        val bindings = declaredBindings.map { d ->
            val kind = BINDING_KINDS[d.kind] ?: TrideKitBindingKind.OTHER.also { unknown += d.name to d.kind }
            TrideKitBinding(d.name, kind, d.options, d.computed != null)
        }
        if (unknown.isNotEmpty()) mainHandler.post {
            if (closed) return@post
            for ((name, kind) in unknown) {
                report(TrideKitDiagnosticKind.LOAD, name, "binding '$name' has a kind this TrideKit does not know: '$kind'")
            }
            deliverSignals()
        }
        return bindings
    }

    public fun validateBindings(required: List<String>) {
        checkOpen()
        val declared = declaredBindings.map { it.name }.toSet()
        val missing = required.filter { it !in declared }
        if (missing.isNotEmpty()) throw MissingBindingsException(missing, declared.sorted())
    }

    public fun inputsJson(): String { checkOpen(); return core.inputsJson() }

    public fun setInputs(json: String, strict: Boolean = false): TrideKitInputsReport {
        checkOpen()
        val report = JSONObject(core.setInputsJson(json, strict))
        fun names(key: String): List<String> = report.optJSONArray(key).let { a -> List(a?.length() ?: 0) { a!!.getString(it) } }
        val rejected = report.optJSONArray("rejected").let { a ->
            List(a?.length() ?: 0) {
                val r = a!!.getJSONObject(it)
                TrideKitInputRefusal(r.getString("name"), r.getString("code"), r.getString("message"))
            }
        }
        return TrideKitInputsReport(names("applied"), rejected, names("unknown"), names("untouched"))
    }

    public fun setBinding(name: String, value: TrideValue) { checkOpen(); core.setBinding(name, value) }

    public fun getBinding(name: String): TrideValue { checkOpen(); return core.getBinding(name) }

    public fun trigger(name: String) { checkOpen(); core.trigger(name) }

    public fun readProperty(pointer: String): String? { checkOpen(); return core.readProperty(pointer) }

    public fun currentState(): String { checkOpen(); return core.currentState() }

    public val sceneRenderSettings: TrideRenderSettings?
        get() { checkOpen(); return authoredRenderSettings?.copy() }

    public val renderOverrides: TrideRenderOverrides? get() = knobs?.copy()

    public fun setRenderOverrides(overrides: TrideRenderOverrides?) {
        checkOpenOnMain()
        val next = overrides?.copy()
        if (next == knobs) return
        // The next packet takes them, whatever is in flight now; a build once it is applied.
        knobs = next
        if (build == null) bridge?.let(::applyKnobs)
    }

    public val layerCount: Int get() { checkOpen(); return core.layerCount().toInt() }

    public fun layerId(index: Int): String? { checkOpen(); return if (index < 0) null else core.layerId(index.toUInt()) }

    public fun layerName(index: Int): String? { checkOpen(); return if (index < 0) null else core.layerName(index.toUInt()) }

    public fun currentState(layerId: String): String? {
        checkOpen()
        val n = core.layerCount().toInt()
        val index = (0 until n).firstOrNull { core.layerId(it.toUInt()) == layerId } ?: return null
        return core.layerCurrentState(index.toUInt())
    }

    public fun onEvent(handler: (TrideKitEvent) -> Unit): Subscription {
        checkOpenOnMain()
        val id = nextSubscription++
        eventHandlers[id] = handler
        return Subscription { checkMain(); eventHandlers.remove(id) }
    }

    public fun onStateChange(handler: (TrideKitStateChange) -> Unit): Subscription {
        checkOpenOnMain()
        val id = nextSubscription++
        stateHandlers[id] = handler
        return Subscription { checkMain(); stateHandlers.remove(id) }
    }

    public var adaptation: TrideKitAdaptation
        get() = policy.mode
        set(value) { checkOpenOnMain(); policy.mode = value; deliverSignals() }

    public var adaptationLevel: Int?
        get() = policy.manualLevel
        set(value) { checkOpenOnMain(); policy.manualLevel = value; deliverSignals() }

    public var minFps: Int?
        get() = policy.minFps
        set(value) { checkOpenOnMain(); policy.minFps = value }

    public var minPixelScale: Float?
        get() = policy.minPixelScale
        set(value) { checkOpenOnMain(); policy.minPixelScale = value }

    public fun onAdaptationChange(handler: (TrideKitAdaptationChange) -> Unit): Subscription {
        checkOpenOnMain()
        val id = nextSubscription++
        policy.addHandler(id, handler)
        return Subscription { checkMain(); policy.removeHandler(id) }
    }

    public fun onDiagnostic(handler: (TrideKitDiagnostic) -> Unit): Subscription {
        checkOpenOnMain()
        val id = nextSubscription++
        diagnosticHandlers[id] = handler
        for (message in CoreNotices.since(0).first.take(coreNoticeCursor)) handler(CoreNotices.diagnostic(message))
        return Subscription { checkMain(); diagnosticHandlers.remove(id) }
    }

    public fun setViewport(width: Float, height: Float) {
        checkOpenOnMain()
        viewportWidth = width
        viewportHeight = height
        pushViewport()
    }

    public fun pointer(phase: TridePointerPhase, x: Float, y: Float) {
        checkOpenOnMain()
        pushViewport()
        try { core.pointer(phase, x, y) } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "pointer", e.message ?: e.toString()) }
    }

    public fun bindInput(input: String, source: TrideInputSource, mapping: TrideInputMapping? = null) {
        checkOpen()
        core.bindInput(input, source, mapping)
    }

    public fun unbindInput(input: String): Boolean {
        checkOpen()
        return core.unbindInput(input)
    }

    public fun boundInputs(): List<TrideBoundInput> {
        checkOpen()
        return core.boundInputs()
    }

    public fun scroll(offset: Double, extent: Double, sceneTop: Double, sceneHeight: Double) {
        checkOpenOnMain()
        try { core.scroll(offset, extent, sceneTop, sceneHeight) } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "scroll", e.message ?: e.toString()) }
    }

    public fun dragAxes(): TrideDragAxes {
        checkOpen()
        return core.dragAxes()
    }

    public fun pick(x: Float, y: Float): List<TrideKitHit> {
        checkOpenOnMain()
        // The view shows nothing of the scene while it builds: nothing under the finger, the runtime not asked.
        if (build != null) return emptyList()
        // Pick what the view shows: the frame in flight lands first.
        settleFrame()
        pushViewport()
        return core.pick(x, y).map { TrideKitHit(it.node, it.instanceKey, it.instanceIndex?.toInt(), it.distance) }
    }

    @MainThread
    public fun detachAudio(input: String) {
        checkOpenOnMain()
        audio.detach(input)
    }

    public val audioInputs: List<String>
        @MainThread get() { checkMain(); return audio.names() }

    /** The audible time and gain [input] got before the last tick (a test replays them). */
    internal fun audioHeard(input: String): Heard? = audio.lastHeard(input)

    public suspend fun setImage(name: String, bytes: ByteArray): TrideImageResult = loadImage(name) { HostImageDecoder.decode(bytes) }

    @MainThread
    public fun imageLoading(name: String) {
        checkOpenOnMain()
        whenNoBuild("imageLoading") { core.imageLoading(name) }
        imageRequests.begin(name)
    }

    @MainThread
    public fun clearImage(name: String) {
        checkOpenOnMain()
        whenNoBuild("clearImage") { core.clearImage(name) }
        imageRequests.begin(name)
        picturesToPrune += name
    }

    /** The revisions of [name] the host keeps pixels of (tests). */
    internal fun keptPictures(name: String): Set<Long> = pictures.revisions(name)

    internal suspend fun loadImage(name: String, decode: () -> HostPixels): TrideImageResult = withContext(Dispatchers.Main.immediate) {
        checkOpen()
        whenNoBuild("imageLoading") { core.imageLoading(name) }
        val token = imageRequests.begin(name)
        val decoded = try {
            withContext(Dispatchers.Default) {
                try {
                    Result.success(decode())
                } catch (e: HostImageDecodeException) {
                    Result.failure(e)
                } catch (e: OutOfMemoryError) {
                    Result.failure(HostImageDecodeException("the picture is too large to decode", e))
                }
            }
        } catch (e: CancellationException) {
            // The caller gave up: the scene must not wait on `loading` for ever.
            if (!closed && imageRequests.isLatest(name, token)) failImage(name, "the app cancelled the picture")
            throw e
        }
        if (closed || !imageRequests.isLatest(name, token)) return@withContext TrideImageResult.Superseded
        // The picture's revision is the runtime's: after a build in progress (and the calls it held).
        awaitNoBuild()
        if (closed || !imageRequests.isLatest(name, token)) return@withContext TrideImageResult.Superseded
        val pixels = decoded.getOrElse { return@withContext failImage(name, it.message ?: "the picture could not be decoded") }
        val revision = try {
            core.setImage(name, pixels.width.toUInt(), pixels.height.toUInt()).toLong()
        } catch (e: Exception) {
            return@withContext failImage(name, e.message ?: e.toString())
        }
        pictures.put(name, revision, pixels)
        // The executor takes the picture under its revision in this same turn.
        bridge?.frameExecutor?.supplyPhoto(name, revision, pixels.width, pixels.height, pixels.rgba)
        picturesToPrune += name
        TrideImageResult.Loaded(revision, pixels.width, pixels.height)
    }

    /** `failed` with [reason] — the placeholder shows — said once to logcat and [onDiagnostic]. */
    private fun failImage(name: String, reason: String): TrideImageResult {
        whenNoBuild("imageFailed") { core.imageFailed(name, reason) }
        picturesToPrune += name
        reportNow(TrideKitDiagnosticKind.LOAD, "image.$name", "image input '$name': $reason — the placeholder shows")
        return TrideImageResult.Failed(reason)
    }

    /**
     * After a tick laid or took off pictures: each touched input keeps only the picture it shows (or loads a
     * replacement over).
     */
    private fun prunePictures() {
        if (picturesToPrune.isEmpty()) return
        for (name in picturesToPrune) {
            val input = core.imageInput(name)
            val keep = HostPictureStore.keptRevisions(
                input?.status, input?.revision?.toLong() ?: 0L, input?.width?.toInt() ?: 0,
            )
            pictures.retain(name, keep)
        }
        picturesToPrune.clear()
    }

    /**
     * The view size and the bridge's own camera — always, looking while the view's free camera is on, framing
     * otherwise: the core chooses which camera the view shows and says so in its packet; nothing here reads the View or the core to decide. [onlyIfMoved]: the tick's check; [cameraOf]: the bridge whose
     * camera it is (a build's, before the scene draws in it).
     */
    private fun pushViewport(onlyIfMoved: Boolean = false, cameraOf: FilamentSceneBridge? = bridge) {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        var camera: TrideHostCamera? = null
        val b = cameraOf
        if (b != null) {
            val pose = b.defaultCameraPose()
            camera = TrideHostCamera(
                pose.position[0].toFloat(), pose.position[1].toFloat(), pose.position[2].toFloat(),
                pose.rotation[0].toFloat(), pose.rotation[1].toFloat(), pose.rotation[2].toFloat(), pose.rotation[3].toFloat(),
                pose.yfov.toFloat(),
                framing = !b.hostCameraLooks,
            )
        }
        val sent = Triple(viewportWidth, viewportHeight, camera)
        if (onlyIfMoved && sent == sentViewport) return
        try {
            core.setViewport(viewportWidth, viewportHeight, camera)
            sentViewport = sent
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "setViewport", e.message ?: e.toString()) }
    }

    public fun play() {
        checkOpenOnMain()
        if (isPlaying) return
        if (build != null) {
            // The scene's ticks start once it is built; the runtime hears its loop resume then.
            isPlaying = true
            lastFrameNanos = 0L
            resumeAfterBuild = true
            return
        }
        // The loop stood (or never ran): the scrolling container's move since then is no speed.
        try {
            core.resume()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "resume", e.message ?: e.toString()) }
        isPlaying = true
        lastFrameNanos = 0L
        bridge?.frameExecutor?.setPaused(false)
        bridge?.onWake?.invoke()
    }

    public fun pause() {
        checkMain()
        // The frame in flight is shown: a paused scene stands where its last tick left it.
        settleFrame()
        carriedMs = 0f
        isPlaying = false
        lastFrameNanos = 0L
        bridge?.frameExecutor?.setPaused(true)
        // No tick is coming: a knob set since the last one, or a resource that failed in it, goes in a pack of its own.
        queueExecutorPack()
    }

    /** The view's frame: a tick while playing (dt from the frame timestamps, clamped to two 60 Hz frames). */
    internal fun onFrame(frameTimeNanos: Long, maxDtMs: Float = MAX_DT_MS) {
        // A scene being built ticks once it is applied: its first tick is the build's.
        if (!isPlaying || closed || build != null) return
        val dtMs = if (lastFrameNanos == 0L) 1000f / 60f else min((frameTimeNanos - lastFrameNanos) / 1_000_000f, maxDtMs)
        lastFrameNanos = frameTimeNanos
        val b = bridge
        if (b == null) wake(dtMs, maxDtMs) else inShare(load = false) { wake(dtMs, maxDtMs) }
    }

    /**
     * The view's frame loop stood (its window was hidden: the app in the background) and runs again: the next
     * frame's step starts afresh, and a playing scene's runtime hears its loop resume, as after [play].
     */
    internal fun loopResumed() {
        lastFrameNanos = 0L
        carriedMs = 0f
        if (executorPumpHeld) {
            executorPumpHeld = false
            pumpExecutorIn(0L)
        }
        if (!isPlaying) return
        if (build != null) { resumeAfterBuild = true; return }
        try {
            core.resume()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "resume", e.message ?: e.toString()) }
    }

    public fun tickOnce(dtMs: Float) {
        checkOpenOnMain()
        // Synchronous whatever the mode: a build in progress is finished, the frame in flight lands, then this step.
        settleBuild()
        settleFrame()
        tickAndDispatch(dtMs)
    }

    public fun reset() {
        checkOpenOnMain()
        settleBuild()
        settleFrame()
        // Signals from before the reset are of a scene that is gone: reset's step enters it afresh. Its problems stay.
        life++
        heldSignals.clear()
        firstShowStall.newShow()
        inbox.removeAll { it !is SceneSignal.Problem }
        core.reset()
        // The runtime forgot what it handed out: this frame is whole.
        build?.ticked = false
        val ticked = tickAndDispatch(0f)
        // The core packs nothing of the scene reset before a tick: the step of its own a standing scene is due.
        if (!ticked && bridge?.frameExecutor != null) queueExecutorPack()
    }

    public fun advance(scriptJson: String): TrideKitAdvance {
        checkOpenOnMain()
        settleBuild()
        settleFrame()
        audio.hear()
        pushViewport(onlyIfMoved = true)
        val result = core.advance(scriptJson)
        build?.ticked = true
        takeStepSignals(coreSignals.drain())
        publishDiagnostics(result.tick.diagnostics)
        val b = bridge
        val exec = b?.frameExecutor
        if (b != null && exec != null) {
            exec.prepare()
            // The core has ticked: a step of TrideKit's own that failed owes no tick any more.
            tickOwed = false
            applyExecutor(b, exec)
        }
        prunePictures()
        deliverSignals()
        val ticks = result.ticks.toLong()
        val step = result.stoppedStep ?: return TrideKitAdvance.Completed(ticks)
        return TrideKitAdvance.Stopped(step.toInt(), result.stoppedReason ?: "stopped", ticks)
    }

    override fun close() {
        checkMain()
        if (closed) return
        closed = true
        // A build lets go first: its thread's call in progress returns before the runtime closes under it.
        build?.let { b -> cancelBuild(); b.awaitStopped() }
        heldCalls.clear()
        releaseHeldCalls()
        pause()
        bridge = null
        audio.close()
        pictures.clear()
        core.close()
    }

    /** The view that drew this scene is gone: keep the runtime, draw nothing until the next [attach]. */
    internal fun detach(from: FilamentSceneBridge) {
        if (build?.bridge === from) cancelBuild()
        if (bridge !== from) return
        bridge = null
        // The rest was of this view's frame: no step asks for it, and the main queue lets the scene go.
        awaitsFrameRest = false
        tickOwed = false
        if (restStepDue != 0L) mainQueue.removeCallbacks(restStep)
        restStepDue = 0L
    }

    // ---------------------------------------------------------------------------------------------
    // Build: prepared on the build thread, applied to the bridge on the main thread in steps
    // ---------------------------------------------------------------------------------------------

    /** What the app's synchronous calls slept for the last build begun. */
    private var syncWait: SyncWait? = null

    /** Whether the show under way may have one more executor. */
    private var oneMore = OneMoreExecutor(null)

    /** The build in progress (one at a time); `null` once the scene is built, or while no view builds it. */
    private var build: SceneBuild? = null
    /** A view is building this scene: it draws nothing of it yet, its ticks wait. */
    internal val isBuilding: Boolean get() = build != null

    /** A build into [bridge] is in progress. */
    internal fun isBuildingInto(bridge: FilamentSceneBridge): Boolean = build?.bridge === bridge

    /** Checks: the build's frame prepared, nothing applied ([stepBuild] with a zero budget applies one step). */
    internal fun awaitBuildPrepared() {
        val b = build ?: return
        prepareHere(b)
    }

    /** Checks: the name of the build's next step (`null` before its steps are made, or no build). */
    internal val nextBuildStep: String? get() = build?.steps?.firstOrNull()?.name
    /** The last applied build's numbers (`SceneBuild.report`; tests and measurements). */
    internal var buildReport: Map<String, Double> = emptyMap()
        private set
    /** The name of that build's longest step on the main thread. */
    internal var buildLongestStep: String = ""
        private set
    /** Host calls a build holds until it is applied or let go (pictures: they take the runtime's lock), in order. */
    private val heldCalls = ArrayList<() -> Unit>()
    /** Coroutines waiting for no build ([awaitNoBuild]). */
    private val buildWaiters = ArrayList<() -> Unit>()
    /** [play] (or the loop's resume) met a build: the runtime hears its loop resume once the build is applied. */
    private var resumeAfterBuild = false

    /**
     * The synchronous path: the build prepared on this thread and applied before this returns. Throws what the build
     * met (`scene not built: …`). A first frame whose rest does not come ([SyncWait]) is left to the view's frames, as
     * [build]'s: [isBuilding] until it is whole. [listener] hears the scene built, here or then.
     */
    internal fun attach(bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener? = null) {
        val b = startBuild(bridge, assets, null, async = false)
        finishBuild()
        b.frame.failure?.let { throw it }
        if (build !== b) {
            listener?.built()
            return
        }
        b.listener = listener
        pumpBuild()
    }

    /**
     * The view's path: [bridge] gets this scene from the build thread's frame, applied on the view's frames
     * ([stepBuild]); [listener] hears it applied or failed. A build in progress elsewhere is cancelled.
     */
    internal fun build(bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener) {
        startBuild(bridge, assets, listener, async = true)
    }

    /**
     * On the main thread: the first tick's inputs are sealed here — what every sound sounds like, the view and its
     * camera; whatever the host writes from now on lands in the second tick.
     */
    private fun startBuild(
        bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener?, async: Boolean, again: Boolean = false,
    ): SceneBuild {
        checkOpenOnMain()
        cancelBuild()
        if (!again) oneMore = OneMoreExecutor(assets)
        // The frame in flight was prepared for the view before (or none): it lands there first.
        settleFrame()
        // The scene leaves the view it drew in; it draws in [bridge] once built.
        this.bridge = null
        if (!again) {
            // The default camera is the core's framing for the view's aspect — no rule of the bridge's own.
            bridge.framingFor = { aspect -> core.defaultFraming(aspect) }
            bridge.frameDefaultCameraNow()
        }
        val b = SceneBuild(bridge, assets, listener, knobs?.copy(), again)
        build = b
        syncWait = b.syncWait
        tickCount++
        audio.hear()
        // The view's own camera: the first packet's `active_camera` says whether the View shows it.
        pushViewport(cameraOf = bridge)
        try {
            core.sealInputs()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "sealInputs", e.message ?: e.toString()) }
        if (async) {
            SceneBuildQueue.post(b) { portForExecutor(b, b.executorLoad) }
            pumpBuild()
        } else {
            prepareHere(b)
        }
        return b
    }

    /** A view in a window steps the build from its next frame; the messages take over only when none does. */
    private fun pumpBuild() {
        lastViewStepNs = System.nanoTime()
        mainQueue.removeCallbacks(pump)
        mainQueue.postDelayed(pump, PUMP_MS)
    }

    /**
     * The build's frame prepared on the main thread: the parts not run yet run here, the one the build thread runs is
     * waited for (it needs nothing of this thread) — [finishBuild], the synchronous path, checks.
     */
    private fun prepareHere(b: SceneBuild) {
        val load = b.executorLoad
        if (load.opened) {
            if (b.start()) prepare(b) else b.awaitPrepared()
            return
        }
        if (!b.start()) {
            if (b.isCancelled) return
            // The build thread makes the port; it hands the build over before it says so.
            load.awaitPort()
            if (!b.start()) return
        }
        if (load.claim()) portPart(b, load)
        openExecutor(b, load, async = false)
        prepare(b)
    }

    /** Checks: runs on the build thread as the build starts — the frame, or the executor's port first (a throw fails the build). */
    internal var prepareStartedForChecks: (() -> Unit)? = null

    /** When a view last applied a share of the build ([stepBuild]). */
    private var lastViewStepNs = 0L

    /**
     * A build no view applies — its view out of any window, its frame loop standing (the app hidden) — is applied
     * by main-thread messages of a frame's share instead, one every [PUMP_MS]: it never waits for a frame that does
     * not come, and what waits on it (pictures, held calls) goes on.
     */
    private val pump: Runnable = Runnable {
        val b = build ?: return@Runnable
        if (b.isPrepared && System.nanoTime() - lastViewStepNs > PUMP_IDLE_NS) applyShare(b)
        if (build === b) mainQueue.postDelayed(pump, PUMP_MS)
    }

    /**
     * A call's share of [b]'s steps: none while less than half of the frame's share is left, then steps while the next
     * one, as long as foreseen ([SceneBuild.foresee]), still fits — one at least; a step is never cut, so one longer
     * than the share overruns it by itself.
     */
    private fun applyShare(b: SceneBuild) {
        val start = System.nanoTime()
        if (frameShare.wait(start) != 0L) return
        inShare { runSteps(b, start) { next -> frameShare.fits(System.nanoTime(), b.foresee(next), shareEndsNs) } }
    }

    /** The build's frame on the build thread (or the caller's, the synchronous path): the runtime and pure code only. */
    private fun prepare(b: SceneBuild) {
        val f = b.frame
        val t0 = System.nanoTime()
        try {
            // The port failed, or no executor could be made: nothing is read.
            if (f.failure != null) return
            b.check()
            prepareForExecutor(b, b.bridge.frameExecutor ?: throw BuildCancelled())
        } catch (c: BuildCancelled) {
            // Nothing more of it is read or applied.
        } catch (e: Exception) {
            f.failure = e
        } finally {
            b.prepareNs = System.nanoTime() - t0
            b.prepared()
            b.stopped()
        }
    }

    /**
     * On the build thread: the executor's port with the core's decisions and the resources' tables (B12.2–B12.3), then
     * the build handed to the main thread, which makes the executor ([openExecutor]).
     */
    private fun portForExecutor(b: SceneBuild, load: ExecutorLoad) {
        if (load.claim()) portPart(b, load)
        b.handOver()
        load.portMade()
        mainQueue.post { inShare { openExecutor(b, load, async = true) } }
    }

    /** The build's first part: a check's hook, then the port; a throw fails the build. */
    private fun portPart(b: SceneBuild, load: ExecutorLoad) {
        try {
            prepareStartedForChecks?.invoke()
            makePort(load, b.assets)
        } catch (e: Exception) {
            b.frame.failure = e
        }
    }

    private fun makePort(load: ExecutorLoad, assets: KitAssets?) {
        try {
            load.functions = frameFunctions().toLong()
            load.port = core.framePort().toLong()
            // The start-up timing (tag s0), row 5: from here (the core's decisions made) to the executor's first question.
            TrideLog.info("s0") { "port made t=${System.nanoTime()}" }
            if (load.functions != 0L && load.port != 0L) {
                load.resources = ExecutorResources.load(core, assets, ::answerLanded) { name, revision -> pictures.get(name, revision) }
            }
        } catch (e: Exception) {
            load.why = e.message ?: e.toString()
        }
    }

    /**
     * On the main thread, the Engine's: the executor made on the build's bridge (`tride_exec_create`, its channel asked
     * for), or the build failed with why; then the build's frame, on the build thread when [async].
     */
    private fun openExecutor(b: SceneBuild, load: ExecutorLoad, async: Boolean) {
        if (load.opened || b.isCancelled || build !== b) return
        load.opened = true
        val resources = load.resources
        // A build that failed in its port part goes on to fail at its first step, without an executor.
        val why = if (b.frame.failure != null) null else load.why ?: try {
            when {
                !FrameExecutor.available -> "this build of TrideKit has no frame executor for the device (libtride-exec)"
                load.functions == 0L || load.port == 0L || resources == null ->
                    "this core has no frame channel (built without the feature frame-channel)"
                b.bridge.loadFrameExecutor(load.functions, load.port, resources, keepCamera = b.again) == null ->
                    "the core refused the executor's channel (its notice says why)"
                else -> {
                    load.made = true
                    // Standing until its first show, playing or not: only then it says that it told the core of something.
                    b.bridge.frameExecutor?.setPaused(true)
                    b.bridge.onApplyAsked = { if (bridge === b.bridge) pumpExecutorIn(0L) }
                    null
                }
            }
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
        if (why != null) b.frame.failure = IllegalStateException("scene not built: $why")
        if (async) SceneBuildQueue.post(b) { prepare(b) }
    }

    /** The host's knobs given to the core, then the first tick, which packs the full frame. */
    private fun prepareForExecutor(b: SceneBuild, exec: FrameExecutor) {
        val f = b.frame
        core.setRenderOverrides(b.knobs ?: TrideRenderOverrides())
        val portion = packResourcesFirst(b, exec)
        f.portion = portion
        b.check()
        // Read for what the host does by them (`settingsFromPacket`, the surface's alpha), drawn by the executor.
        f.renderSettings = core.renderSettingsWith(b.knobs ?: TrideRenderOverrides())
        f.transparent = core.drawsTransparent()
        try {
            failZeroStepForChecks()
            val t = System.nanoTime()
            val tick = core.tick(0f)
            b.tickNs = System.nanoTime() - t
            f.tick = tick
            f.signals = coreSignals.drain()
            FaultPoints.at?.invoke(FaultPoints.READS)
            // The tick queue's half of the executor, on the build thread.
            // It holds one prepared packet: with the resource portion still waiting for its apply, this one stays in the core.
            if (exec.prepare() == FrameExecutor.EMPTY && portion != null && portion.left()) exec.prepare()
        } catch (e: Exception) {
            f.tickFailure = e
            f.signals += coreSignals.drain()
        }
        // The core's material problems (a package it refused, stale or version records); what the executor refuses comes
        // later, in the core's frame problems.
        f.materialProblems = core.materialGraphProblems()
    }

    /**
     * The first portion of the executor's full frame — its resource records, packed by the core with no time moving,
     * before the environment and the first tick — taken here and applied on the Engine's thread at once, so the
     * executor's questions go out while this thread ticks (the build thread packs, the main thread applies; the
     * synchronous path does both here). `null`: no portion went out, the first tick's packet carries it.
     */
    private fun packResourcesFirst(b: SceneBuild, exec: FrameExecutor): ResourcePortion? {
        val prepared = try {
            core.framePackResources() && exec.prepare() == FrameExecutor.OK
        } catch (e: Exception) {
            val why = e.message ?: e.toString()
            mainQueue.post { if (build === b) reportNow(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", "the resource portion was not packed: $why") }
            false
        }
        if (!prepared) return null
        val portion = ResourcePortion()
        if (isMainThread()) applyResourcePortion(b, exec, portion) else mainQueue.post { whenShareAllows { applyResourcePortion(b, exec, portion) } }
        return portion
    }

    /**
     * The resource portion applied, unless its build was let go; the core's problems wait for the next apply (the build
     * thread ticks). The first tick's packet left behind it is prepared on the build thread now, not with the zero-time
     * step that waits for every picture.
     */
    private fun applyResourcePortion(b: SceneBuild, exec: FrameExecutor, portion: ResourcePortion) {
        if (b.isCancelled || build !== b || exec.isClosed) return
        applyExecutor(b.bridge, exec, problems = false)
        if (!portion.applied()) return
        TrideLog.info("s0") { "first tick's packet left behind the resource portion t=${System.nanoTime()}" }
        portion.onTheWay = true
        SceneBuildQueue.after {
            try {
                if (!b.isCancelled) exec.prepare()
            } finally {
                portion.onTheWay = false
            }
        }
    }

    /** The applying steps: what the host keeps of the settings, then the first frame whole. */
    private fun stepsOf(b: SceneBuild): ArrayDeque<BuildStep> {
        val f = b.frame
        val bridge = b.bridge
        val steps = ArrayDeque<BuildStep>()
        steps += BuildStep("executor") {
            bridge.onLoadProblem = { subject, message -> reportLoad(subject, message) }
            bridge.onRenderNotice = { subject, message -> report(TrideKitDiagnosticKind.RUNTIME, subject, message) }
            if (!b.again) bridge.frameCounters.reset()
            for (problem in materialProblemsToTell(f.materialProblems)) reportLoad(problem.slug, problem.message, problem.code)
            keepSettings(bridge, f.renderSettings, b.knobs)
        }
        // A share of its own: its records and one package are whole, no share cuts them.
        steps += BuildStep("first frame", ownShare = true) {
            this.bridge = bridge
            // A new executor's first show.
            firstShowStall = FirstShowStall()
            awaitsFrameRest = false
            tickOwed = false
            b.ticked = f.tick != null
            beginFirstTick(b)
            val exec = bridge.frameExecutor ?: return@BuildStep
            applyExecutor(bridge, exec)
        }
        // Resources while some are pending, a step while a portion of the full frame is still to come: one a share of a
        // frame, so the views around draw meanwhile (waited for on the synchronous path, which sleeps while an answer is
        // on its way off this thread or the executor waits for its uploads, as long as [SyncWait] lets it). The step packs
        // the scene as its first tick left it — no time, no input, no event — or, that tick failed, ticks again; on the
        // build thread, as the first tick (applying does not call into the core): queued as soon as no resource is pending,
        // applied at a later share. No limit of steps — the executor bounds the wait: 10 s for an answer, 10 s for a rest
        // that does not come (`stalled`: the scene shows what came). A step that brought no packet is followed by another;
        // one that failed ends the wait at once, its problem its own.
        val resources = b.executorLoad.resources
        // [stands]: a share of a view's frames — none while the view's loop stands (the app in the background: no apply
        // there, so a question's 10 s stand too, R6); the synchronous wait is the app's own call and goes on.
        val whole = whole@{ stands: Boolean ->
            if (stands && bridge.loopStanding) return@whole false
            val exec = bridge.frameExecutor
            val z = settleTick
            val done = { exec == null || (executorApplied.ready && b.answered) || executorEnded(executorApplied.status) || executorApplied.stalled || b.restFailed }
            if (z != null) {
                if (!z.frame.isDone) return@whole false
                landSettleTick(b, z)
            } else if (!done()) {
                exec?.let { applyExecutor(bridge, it) }
            }
            if (done()) return@whole true
            // The first tick's packet still being prepared behind the resource portion is applied at a later share.
            if (executorApplied.pending == 0 && f.portion?.onTheWay != true) settleTick = exec?.let { queueSettleTick(b, it, packs = b.ticked) }
            false
        }
        val wait = wait@{
            while (!whole(false)) {
                val z = settleTick
                if (z != null && settleTickEmpty && !b.syncWait.sleep(emptyStep = true, EMPTY_STEP_WAIT_NS, ::nap)) return@wait false
                when {
                    // The synchronous path makes the step itself unless the build thread has begun it.
                    z != null -> if (!z.run()) z.frame.await()
                    // The first tick's packet behind the resource portion: the build thread is preparing it.
                    f.portion?.onTheWay == true -> if (!b.syncWait.sleep(emptyStep = false, UPLOAD_WAIT_NS, ::nap)) return@wait false
                    // With no answer on its way the executor waits for its uploads to reach the GPU, which wakes
                    // nothing here: a short sleep, not an `apply` spun idle.
                    else -> {
                        val upTo = if (resources?.answerOnItsWay == true) ARRIVAL_WAIT_NS else UPLOAD_WAIT_NS
                        if (!b.syncWait.sleep(emptyStep = false, upTo) { resources?.awaitArrival(it) }) return@wait false
                    }
                }
            }
            true
        }
        steps += BuildStep("frame whole", ready = { whole(true) }, wait = wait) {
            val refused = executorApplied.status == FrameExecutor.STREAM_FAILED
            // Nothing is drawn over the last whole picture by an executor that has none, nor before the one more.
            bridge.keepsPicture = refused && (oneMore.shownWhole || oneMore.allowed)
            if (!refused) oneMore.shownWhole = true
            // A rest that does not come was told by the executor's word (`followRest`).
            if (refused) streamRefused(bridge) else if (!executorApplied.ready && (b.restFailed || executorEnded(executorApplied.status))) {
                val why = if (b.restFailed) "a step of it failed" else "the executor stopped (status ${executorApplied.status})"
                report(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", "the first frame is not whole: $why")
                // No build step asks for the rest any more, and the executor says `stalled` only when it is applied.
                if (b.restFailed && !executorEnded(executorApplied.status)) stepForRest(owesTick = !b.ticked)
            }
            bridge.frameExecutor?.setPaused(!isPlaying)
            // What the load could not draw is told in a packing: a standing scene has none coming (R8).
            if (!isPlaying) queueExecutorPack()
            prunePictures()
            deliverSignals()
            bridge.needsRender = true
        }
        return steps
    }

    /** A status after which the executor shows no whole frame: closed, its stream refused for good, its engine lost. */
    private fun executorEnded(status: Int): Boolean =
        status == FrameExecutor.MISUSE || status == FrameExecutor.STREAM_FAILED || status == FrameExecutor.ENGINE_LOST

    /**
     * A build's step for the next portion of its full frame, on the build thread below the shown scenes' ticks: the
     * scene packed as its first tick left it ([packs]). While that tick is still to succeed, a zero-time tick: before one
     * the core packs nothing. What every sound sounds like, the view's camera and the inputs so far are sealed for it here; its signals
     * are held for the step after the build, as the first tick's.
     */
    private fun queueSettleTick(b: SceneBuild, exec: FrameExecutor, packs: Boolean): SettleTick {
        val runtime = core
        b.answerAsked()
        val z = if (packs) {
            SettleTick(PreparedFrame(0f, pack = true)) { frame -> frame.packStill(runtime, exec) }
        } else {
            sealStep()
            val signals = coreSignals
            SettleTick(PreparedFrame(0f)) { frame -> frame.prepare(runtime, signals, exec, zeroStepFailsForChecks) }
        }
        SceneBuildQueue.after { if (!b.isCancelled) z.run() }
        return z
    }

    /** The build's step [z], made, applied. */
    private fun landSettleTick(b: SceneBuild, z: SettleTick) {
        settleTick = null
        val exec = b.bridge.frameExecutor ?: return
        b.restFailed = !applySettleStep(z.frame, b.bridge, exec)
        if (!b.restFailed) b.ticked = true
    }

    /** A build's finished step applied: a pack's packet alone, or what a tick tells too. `false` = it failed. */
    private fun applySettleStep(frame: PreparedFrame, bridge: FilamentSceneBridge, exec: FrameExecutor): Boolean {
        if (!frame.pack) return applySettleTick(frame, bridge, exec)
        frame.failure?.let(::reportNotPacked)
        // The executor counts its 10 s for a frame's rest between its `apply`s.
        applyExecutor(bridge, exec)
        settleTickEmpty = executorApplied.packet == 0
        return frame.failure == null && !frame.unticked
    }

    /**
     * A zero-time step of TrideKit's own (a build's, a standing scene's), ticked off this thread, applied: its signals
     * held, its problems said, the executor's packet — what [tickAndDispatch] does after a tick.
     * `false` = its tick failed. Without a view its picture goes alone: the next one asks for a full frame.
     */
    private fun applySettleTick(frame: PreparedFrame, bridge: FilamentSceneBridge?, exec: FrameExecutor?): Boolean {
        heldSignals += frame.signals
        val result = frame.result ?: run {
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", frame.failure?.let { it.message ?: it.toString() } ?: "no tick result")
            return false
        }
        frame.failure?.let(::reportReads)
        publishDiagnostics(result.diagnostics)
        tickOwed = false
        if (bridge != null && exec != null) applyExecutor(bridge, exec)
        prunePictures()
        policy.frameApplied()
        deliverSignals()
        settleTickEmpty = executorApplied.packet == 0
        return true
    }

    /** A build's step: made once, by the thread that claims it first (the build thread, or the synchronous path). */
    private class SettleTick(val frame: PreparedFrame, private val make: (PreparedFrame) -> Unit) {
        private val claimed = java.util.concurrent.atomic.AtomicBoolean()

        /** Makes it on this thread; `false` = another thread claimed it (`frame.await()` waits for it). */
        fun run(): Boolean {
            if (!claimed.compareAndSet(false, true)) return false
            make(frame)
            return true
        }

        /** The build let go: the step never begins now, or, begun elsewhere, is waited for; `true` = it ran. */
        fun drop(): Boolean {
            if (claimed.compareAndSet(false, true)) return false
            frame.await()
            return true
        }
    }

    /** The step of the build in progress on the build thread, applied at a later share (main thread). */
    private var settleTick: SettleTick? = null

    /** The build's last step brought no packet. */
    private var settleTickEmpty = false

    /**
     * Apply the prepared packet and the resources it waits for, in what the call in progress has left of its share of a
     * frame; [problems]: read the core's (its lock) after it.
     */
    private fun applyExecutor(bridge: FilamentSceneBridge, exec: FrameExecutor, problems: Boolean = true) {
        val was = executorApplied.pending
        val start = System.nanoTime()
        // The share is the call's: the apply leaves room for what the call does after it.
        val a = exec.apply(
            when (shareEndsNs) {
                0L -> start + frameShare.wholeNs
                FrameExecutor.NO_LIMIT -> FrameExecutor.NO_LIMIT
                else -> shareEndsNs - frameShare.tailNs
            },
        )
        val end = System.nanoTime()
        lastApplyEndNs = end
        // The app's own call (no share): the scene's frame still counts what it took.
        if (shareEndsNs == 0L) frameShare.charge(start, end, load = false)
        executorApplied = a
        executorApplies++
        // A packet carried out, or a resource arrived, changes the picture.
        if (a.packet != 0 || a.pending != was) bridge.needsRender = true
        if (a.status == FrameExecutor.ENGINE_LOST) bridge.nothingSettles()
        // While the executor waits it is applied at least every 100 ms, frames or not; with answers the share had no room
        // for, in the next frame (a build's next share comes by itself).
        if (a.pending > 0) pumpExecutorIn(if (a.more && build == null) wholeMs(frameShare.untilNextFrame(end)) else EXECUTOR_PUMP_MS)
        if (a.refused > 0) {
            report(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", "the frame executor refused ${a.refused} records (the core's notice names them)")
        }
        build?.applied(a.needsPack)
        if (a.needsPack) queueExecutorPack()
        followRest(a)
        // A build's executor is judged at its last step, with what the view shows meanwhile.
        if (build == null && a.status == FrameExecutor.STREAM_FAILED) streamRefused(bridge)
        // What the executor failed to draw, made a scene problem by the core in the tick's
        // packing — its pointer, code and words, forwarded as they are.
        if (!problems) return
        for (p in core.frameProblems()) {
            if (p.pointer == "partialDraw") notePartialDraw(p.message, p.code) else report(TrideKitDiagnosticKind.RUNTIME, p.pointer, p.message, p.code)
        }
    }

    /**
     * The stream of [bridge]'s executor is refused for good: every packet from now on is, and the picture stands. One more
     * is made for the show, from a full frame, off the main thread; the surface keeps its picture until that one's frame
     * is whole. One refused as well is the app's to hear, once, and no third is made. A lost engine is not this.
     */
    private fun streamRefused(bridge: FilamentSceneBridge) {
        val exec = bridge.frameExecutor ?: return
        if (oneMore.ended === exec) return
        oneMore.ended = exec
        if (!oneMore.allowed) {
            // Of every show: the scene may have said it of the one before.
            report(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", "the scene is not drawn any more: ${OneMoreExecutor.ENDED} twice", "runtime", again = true)
            return
        }
        oneMore.allowed = false
        TrideLog.warning(TAG) { "${OneMoreExecutor.ENDED}: the scene is drawn anew" }
        mainQueue.post {
            // The scene closed, or shown anew by the app since: that show has its own.
            fun goesOn() = !closed && build == null && this.bridge === bridge && bridge.frameExecutor === exec
            if (!goesOn()) return@post
            settleFrame()
            // The frame landed has signals, and a handler of the app's may do either.
            if (!goesOn()) return@post
            bridge.closeFrameExecutor()
            startBuild(bridge, oneMore.assets, null, async = true, again = true)
        }
    }

    /**
     * The executor's word on the rest of a full frame after an `apply`. `stalled`: the app is told once a show
     * ([FirstShowStall]) and the steps of a second begin, a standing scene's ([restStep]); a step that brought a portion
     * is followed by the next at once. The frame whole, or the executor ended: they end.
     */
    private fun followRest(a: FrameExecutor.Applied) {
        // While a tick is owed the rest cannot come: the tick's own problem says why, not the executor's 10 s.
        if (firstShowStall.tells(a.stalled && !tickOwed, a.ready)) {
            val problem = FrameExecutor.stalledProblem
            report(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", problem.words, problem.code, again = true)
        }
        if ((a.ready && !tickOwed) || executorEnded(a.status)) awaitsFrameRest = false else if (a.stalled) awaitsFrameRest = true
        if (awaitsFrameRest) stepRestIn(if (a.packet != 0 && !a.stalled && !isPlaying) 0L else REST_STEP_MS)
    }

    /**
     * A step that was to pack the scene's frame failed: a standing scene steps a second later, until the frame is whole
     * and, [owesTick], the core has ticked for it.
     */
    private fun stepForRest(owesTick: Boolean) {
        tickOwed = tickOwed || owesTick
        awaitsFrameRest = true
        stepRestIn(REST_STEP_MS)
    }

    /** A step for the rest in [ms] at the latest; a sooner one replaces the queued one. Main thread. */
    private fun stepRestIn(ms: Long) {
        val at = System.nanoTime() / 1_000_000L + ms
        if (restStepDue != 0L && restStepDue <= at) return
        if (restStepDue != 0L) mainQueue.removeCallbacks(restStep)
        restStepDue = at
        if (ms == 0L) mainQueue.post(restStep) else mainQueue.postDelayed(restStep, ms)
    }

    /**
     * The executor's pump in [ms] at the latest; a sooner one replaces the queued pump. Main thread.
     */
    private fun pumpExecutorIn(ms: Long) {
        val at = System.nanoTime() / 1_000_000L + ms
        if (executorPumpDue != 0L && executorPumpDue <= at) return
        if (executorPumpDue != 0L) mainQueue.removeCallbacks(executorPump)
        executorPumpDue = at
        if (ms == 0L) mainQueue.post(executorPump) else mainQueue.postDelayed(executorPump, ms)
    }

    /**
     * One pump: the scene's executor applied without a tick, unless the view's loop stands — the app in the
     * background applies nothing, so a question's 10 s stand too; the pump runs once the loop is back ([loopResumed]) —
     * or a frame of the background tick is in flight: the next wake applies its packet.
     */
    private fun runExecutorPump() {
        val b = bridge ?: return
        val exec = b.frameExecutor ?: return
        if (closed) return
        if (b.loopStanding) {
            executorPumpHeld = true
            return
        }
        // A frame in flight: the executor's slot may already hold its packet, prepared after its tick off the main
        // thread — its wake applies it with the frame's host changes and signals, one wake later. The wake's
        // apply supplies the answers too; this pump only comes back in case the frame brings no apply.
        if (inFlight != null) {
            pumpExecutorIn(EXECUTOR_PUMP_MS)
            return
        }
        // The frame's share is used up: the next frame's.
        val wait = frameShare.wait(System.nanoTime())
        if (wait != 0L) {
            pumpExecutorIn(wholeMs(wait))
            return
        }
        inShare { applyExecutor(b, exec) }
        // No tick may follow (a standing scene): what this apply had to tell goes out now.
        if (build == null) deliverSignals()
    }

    /** An answer to the executor landed (the resources' thread): applied at once on the main thread (R6). */
    private fun answerLanded() {
        if (answerQueued.compareAndSet(false, true)) mainQueue.post(answerPump)
    }

    /** The executor's `apply` calls so far (checks). */
    internal var executorApplies = 0L
        private set

    /** The executor's counters (`FrameExecutor.counts`), empty without a view (checks). */
    internal fun frameExecutorCounts(): String = bridge?.frameExecutor?.counts().orEmpty()

    /** The first tick of a build: its signals held, its problems queued. */
    private fun beginFirstTick(b: SceneBuild) {
        val f = b.frame
        if (b.takeSignals()) heldSignals += f.signals
        val result = f.tick ?: run {
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", f.tickFailure?.let { it.message ?: it.toString() } ?: "no tick result")
            return
        }
        f.tickFailure?.let(::reportReads)
        publishDiagnostics(result.diagnostics)
    }

    /**
     * One display frame's share of the build ([applyShare]); `true` while a build is still in progress after it.
     * Nothing is applied before the frame is prepared. [oneStep] (checks): one step now, whatever the share.
     */
    internal fun stepBuild(bridge: FilamentSceneBridge, oneStep: Boolean = false): Boolean {
        // Only the view the scene is built into applies it (a scene moved to another view builds there).
        val b = build?.takeIf { it.bridge === bridge } ?: return false
        lastViewStepNs = System.nanoTime()
        if (!b.isPrepared) return true
        if (oneStep) inShare { runSteps(b, System.nanoTime()) { false } } else applyShare(b)
        return build != null
    }

    /**
     * The build in progress, finished now: its frame waited for, every step applied — before a synchronous step
     * ([settleBuild]), and the synchronous path ([attach]). A first frame whose rest does not come in [SyncWait] leaves
     * the build in progress, its last step to be asked again with the view's frames.
     */
    internal fun finishBuild() {
        val b = build ?: return
        val start = System.nanoTime()
        // Not started yet (other builds ahead of it on the build thread): prepared here, never waiting for theirs;
        // started: its own runtime call in progress, then the rest of its frame.
        // The app waits for the whole of it: no share.
        inShare(unlimited = true) {
            prepareHere(b)
            b.syncWaitNs += System.nanoTime() - start
            runSteps(b, System.nanoTime(), blocking = true) { true }
        }
    }

    /**
     * Before a synchronous step of the app's ([tickOnce], [advance], [reset]): the build finished, or, its frame still
     * to come whole, its own step landed — the app's tick is the next one, its packet behind the ones the frame waits for.
     */
    private fun settleBuild() {
        finishBuild()
        val b = build ?: return
        val z = settleTick ?: return
        if (!z.run()) z.frame.await()
        landSettleTick(b, z)
    }

    /** Steps of [b] while [more] — one main-thread call from [startNs]; the build applied, or failed, at its end. */
    private fun runSteps(b: SceneBuild, startNs: Long, blocking: Boolean = false, more: (next: BuildStep) -> Boolean) {
        if (b.isCancelled) return
        val steps = b.steps ?: run {
            b.frame.failure?.let { failBuild(b, it); return }
            b.listener?.applying(b.frame.transparent)
            stepsOf(b).also { b.steps = it }
        }
        try {
            do {
                val next = steps.firstOrNull() ?: break
                // Not ready (work on Filament's threads): asked again on the next share, waited for when blocking.
                if (next.ready?.invoke() == false && (!blocking || !next.wait())) break
                val step = steps.removeFirstOrNull() ?: break
                b.stepCount++
                val t = System.nanoTime()
                try {
                    FaultPoints.at?.invoke(step.name)
                    step.run()
                    b.stepTook(step, System.nanoTime() - t)
                } catch (e: Exception) {
                    // A step the bridge refused: the scene is not shown (the view lets go of the bridge).
                    failBuild(b, e)
                    return
                }
            } while (build === b && steps.firstOrNull()?.let { (blocking || !it.ownShare) && more(it) } == true)
        } finally {
            b.mainCall(System.nanoTime() - startNs)
        }
        if (steps.isEmpty() && build === b) builtNow(b)
    }

    private fun builtNow(b: SceneBuild) {
        build = null
        b.appliedAt = System.nanoTime()
        buildReport = b.report()
        buildLongestStep = b.longestStep
        TrideLog.debug(TAG) { "built: $buildReport, longest step '${b.longestStep}'" }
        mainQueue.removeCallbacks(pump)
        // Knobs set after the settings step: the same view takes them now.
        if (knobs != knobsShown) applyKnobs(b.bridge)
        releaseHeldCalls()
        if (resumeAfterBuild) {
            resumeAfterBuild = false
            if (isPlaying) try { core.resume() } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "resume", e.message ?: e.toString()) }
        }
        b.listener?.built()
    }

    /** The build could not make the scene: said to the diagnostics, the bridge keeps nothing, the view hears why. */
    private fun failBuild(b: SceneBuild, error: Exception) {
        build = null
        if (b.frame.failure == null) b.frame.failure = error
        if (bridge === b.bridge) bridge = null
        // The scene is not shown; its state, bindings and signals stay usable, those of a first tick it ran too.
        keepSignalsOf(b)
        reportNow(TrideKitDiagnosticKind.LOAD, "scene", error.message ?: error.toString())
        mainQueue.removeCallbacks(pump)
        releaseHeldCalls()
        b.listener?.failed(error)
    }

    /** No build any more (or another one now): the build in progress lets go of its bridge and nothing more of it is applied. */
    private fun cancelBuild() {
        val b = build ?: return
        build = null
        b.cancel()
        settleTick?.let { z ->
            settleTick = null
            // Its step: never begun now, or waited for (a runtime call is never cut); one it ran keeps its signals.
            if (z.drop()) {
                heldSignals += z.frame.signals
                z.frame.result?.let { publishDiagnostics(it.diagnostics) }
            }
        }
        mainQueue.removeCallbacks(pump)
        if (bridge === b.bridge) bridge = null
        // An executor made for it and never applied: closed here, on the Engine's thread.
        if (b.steps == null && b.executorLoad.made) b.bridge.closeFrameExecutor()
        // Applied in part: the view lets go of the bridge (its Filament objects) and shows nothing of it.
        if (b.steps != null) b.listener?.cancelled()
        // The calls held for it reach the runtime once the build thread let go of the scene (a serial queue: after
        // it), and the signals of a first tick it ran wait for the next step — never lost with the build.
        if (b.isPrepared) keepSignalsOf(b)
        val letGoIn = life
        SceneBuildQueue.after {
            mainQueue.post {
                if (closed) return@post
                keepSignalsOf(b, ofThisLife = letGoIn == life)
                if (build == null) releaseHeldCalls()
            }
        }
    }

    /**
     * The first tick a cancelled or failed build ran: its signals held for the next step, unless a [reset] came
     * between ([ofThisLife] `false`), its problems said (once).
     */
    private fun keepSignalsOf(b: SceneBuild, ofThisLife: Boolean = true) {
        if (!b.takeSignals()) return
        if (ofThisLife) heldSignals += b.frame.signals
        b.frame.tick?.let { publishDiagnostics(it.diagnostics) }
    }

    private fun releaseHeldCalls() {
        if (heldCalls.isNotEmpty()) {
            val calls = ArrayList(heldCalls)
            heldCalls.clear()
            for (call in calls) call()
        }
        if (buildWaiters.isNotEmpty()) {
            val waiters = ArrayList(buildWaiters)
            buildWaiters.clear()
            for (w in waiters) w()
        }
        // A picture a held call cleared or replaced: only what is still shown or bound is kept.
        if (!closed && build == null) prunePictures()
    }

    /**
     * A call that takes the runtime's lock: held while a build is in progress, run in order after it — a refusal
     * then reaches [onDiagnostic] (the caller has returned).
     */
    private fun whenNoBuild(what: String, call: () -> Unit) {
        if (build == null) { call(); return }
        heldCalls += {
            try { call() } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, what, e.message ?: e.toString()) }
        }
    }

    /** Suspends until no build is in progress (main thread). */
    private suspend fun awaitNoBuild() {
        while (build != null) kotlinx.coroutines.suspendCancellableCoroutine<Unit> { c -> buildWaiters += { if (c.isActive) c.resumeWith(Result.success(Unit)) } }
    }

    public fun nodeWorlds(): Map<String, FloatArray> {
        checkOpenOnMain()
        val b = bridge ?: return emptyMap()
        val out = java.util.TreeMap<String, FloatArray>()
        for ((address, entity) in drawnEntities()) {
            if (address.startsWith(NODE_ADDRESS)) b.worldTransformOf(entity)?.let { out[address.substring(NODE_ADDRESS.length)] = it }
        }
        return out
    }

    /**
     * The entity the attached view draws each scene object with, by its address: `node/{uid}`, `light/{id}`,
     * `camera/{id}` and every other handle the core names (`renderable/node/{uid}…`, `TrideScene.frameHandles`), their
     * entities the executor's. The checks' one way to a drawn object; empty without a view.
     */
    internal fun drawnEntities(): Map<String, Int> {
        checkOpenOnMain()
        val exec = bridge?.frameExecutor ?: return emptyMap()
        val out = HashMap<String, Int>()
        for (h in core.frameHandles()) {
            val entity = exec.entityOf(h.handle.toInt())
            if (entity != 0) out[h.address] = entity
        }
        return out
    }

    /** The scene camera the attached view draws through, by camera id; `null` for the view's own camera or no view (checks). */
    internal fun drawnCamera(): String? {
        val b = bridge ?: return null
        val seen = b.viewCameraEntity
        return drawnEntities().entries.firstOrNull { it.key.startsWith("camera/") && it.value == seen }?.key?.substringAfter('/')
    }

    /** The app's knobs given to the core, which lays them over the scene in its next packet: a tick's, or a standing scene's own. */
    private fun applyKnobs(bridge: FilamentSceneBridge) {
        val with = knobs ?: TrideRenderOverrides()
        core.setRenderOverrides(with)
        keepSettings(bridge, core.renderSettingsWith(with), knobs)
        packStanding(load = false)
    }

    /** The view's settings kept for what the host does by them; the packet writes them on the View. */
    private fun keepSettings(bridge: FilamentSceneBridge, settings: TrideRenderSettings?, with: TrideRenderOverrides?) {
        knobsShown = with?.copy()
        bridge.settingsFromPacket(settings)
        // Dynamic resolution the host turned on needs Filament's frame times: said once if none come.
        if (with?.dynamicResolution?.enabled == true && settings?.dynamicResolution?.enabled == true) bridge.watchFrameTime()
    }

    /** The knobs the bridge's settings were laid with last. */
    private var knobsShown: TrideRenderOverrides? = null

    /**
     * The frame has alpha (static for the scene) — the view makes its surface translucent for it
     * before the scene is attached.
     */
    internal fun drawsTransparent(): Boolean = core.drawsTransparent()

    // ---------------------------------------------------------------------------------------------
    // Tick → frame → Filament
    // ---------------------------------------------------------------------------------------------

    /**
     * One tick shown as a frame; [holdSignals] = the tick's events and state changes wait for the next step ([heldSignals]); [countsTick] = a tick of the loop on
     * the main thread, counted in the view's frame statistics. `false` = the tick failed.
     */
    private fun tickAndDispatch(dtMs: Float, holdSignals: Boolean = false, countsTick: Boolean = false): Boolean {
        tickCount++
        // What each input sounds now — the tick reads it.
        audio.hear()
        // The camera the view draws through, before the tick: tagged objects turn toward it this frame.
        pushViewport(onlyIfMoved = true)
        val start = System.nanoTime()
        val result = try {
            if (dtMs == 0f && bridge?.frameExecutor != null) failZeroStepForChecks()
            core.tick(dtMs)
        } catch (e: Exception) {
            if (countsTick) bridge?.frameCounters?.ticked(System.nanoTime() - start)
            if (holdSignals) heldSignals += coreSignals.drain() else takeStepSignals(coreSignals.drain())
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", e.message ?: e.toString()); return false
        }
        if (countsTick) bridge?.frameCounters?.ticked(System.nanoTime() - start)
        tickOwed = false
        build?.ticked = true
        // The listeners fired during the tick: this frame's signals, ahead of its problems.
        if (holdSignals) heldSignals += coreSignals.drain() else takeStepSignals(coreSignals.drain())
        publishDiagnostics(result.diagnostics)
        val b = bridge
        val exec = b?.frameExecutor
        if (b != null && exec != null) {
            exec.prepare()
            applyExecutor(b, exec)
        }
        prunePictures()
        policy.frameApplied()
        deliverSignals()
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // The tick off the main thread (BACKGROUND): one frame in flight, applied one wake later
    // ---------------------------------------------------------------------------------------------

    /**
     * A frame of the view. [TrideKitTickMode.BACKGROUND]: the frame the preparation thread finished is applied — its
     * changes to the bridge, then its signals to the handlers — and the next tick is queued; a frame not finished
     * yet keeps the picture, queues no second tick and hands its time to the next one (capped at two steps).
     * [TrideKitTickMode.MAIN_THREAD]: the step on this thread, as before.
     */
    private fun wake(dtMs: Float, maxStepMs: Float, whilePlaying: Boolean = true) {
        if (tickMode == TrideKitTickMode.MAIN_THREAD) {
            policy.beforeTick(dtMs, bridge?.frameCounters)
            tickAndDispatch(dtMs, countsTick = true)
            return
        }
        preparation.wakes++
        inFlight?.let { frame ->
            if (!frame.isDone) {
                // A standing scene's pack still ticking is no late step of the loop: the wake's time is carried all the same.
                if (!frame.pack) {
                    preparation.unfinished++
                    bridge?.frameCounters?.stepLate()
                }
                carriedMs += dtMs
                return
            }
            inFlight = null
            apply(frame)
        }
        // A handler of the frame just shown may have paused the scene: no tick after its pause.
        if (closed || (whilePlaying && !isPlaying)) return
        // Or shown it in a new view, whose build ticks next: no wake would land a frame queued now.
        if (build != null) return
        val step = min(dtMs + carriedMs, 2 * maxStepMs)
        carriedMs = 0f
        // Or it moved the tick to this thread: this wake's step runs here, as every later one.
        if (tickMode == TrideKitTickMode.MAIN_THREAD) {
            policy.beforeTick(step, bridge?.frameCounters)
            tickAndDispatch(step, countsTick = true)
            return
        }
        // The adaptive-load feed is this tick's input: before the seal.
        policy.beforeTick(step, bridge?.frameCounters)
        submit(step)
    }

    /**
     * A tick off this thread is due: what every sound sounds like and the view's camera go to the runtime's inbox, and
     * the seal closes this tick's inputs.
     */
    private fun sealStep() {
        tickCount++
        audio.hear()
        pushViewport(onlyIfMoved = true)
        try {
            core.sealInputs()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "sealInputs", e.message ?: e.toString()) }
    }

    /**
     * Queue a tick: what every sound sounds like and the view's camera go to the runtime's inbox, the seal closes
     * this tick's inputs (whatever is written after it lands in the next tick), the preparation thread ticks and takes
     * the packet.
     */
    private fun submit(dtMs: Float) {
        sealStep()
        val exec = bridge?.frameExecutor
        val frame = PreparedFrame(dtMs)
        val runtime = core
        val signals = coreSignals
        inFlight = frame
        ScenePreparation.post { frame.prepare(runtime, signals, exec) }
    }

    /**
     * A frame the preparation thread finished, onto the bridge — the runtime is idle meanwhile (nothing is queued
     * until this returns). Its signals reach the handlers after its changes reached the bridge. [lands]: in a turn of
     * its own, not before a call of the app's or a wake, which may tick.
     */
    private fun apply(frame: PreparedFrame, lands: Boolean = false) {
        if (frame.step) {
            applySettleTick(frame, bridge, bridge?.frameExecutor)
            packAgain()
            return
        }
        if (frame.pack) {
            applyPack(frame, lands)
            return
        }
        val start = System.nanoTime()
        preparation.applied++
        preparation.tickNs += frame.tickNs
        preparation.pullNs += frame.pullNs
        bridge?.frameCounters?.ticked(frame.tickNs)
        takeStepSignals(frame.signals)
        val result = frame.result ?: run {
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", frame.failure?.let { it.message ?: it.toString() } ?: "no tick result")
            return
        }
        frame.failure?.let(::reportReads)
        publishDiagnostics(result.diagnostics)
        tickOwed = false
        val b = bridge
        val exec = b?.frameExecutor
        // The preparation thread took the packet after its tick.
        if (b != null && exec != null) applyExecutor(b, exec)
        prunePictures()
        preparation.applyNs += System.nanoTime() - start
        policy.frameApplied()
        deliverSignals()
        packAgain()
    }

    /**
     * A standing scene's packet onto its view: no tick was made, so no statistic, signal or picture of a tick goes with
     * it. The core packed nothing before a first tick: [stepStanding], and one more a second until a tick succeeds
     * ([restStep]); where the caller may tick itself ([lands] `false`), the core is asked again after it.
     */
    private fun applyPack(frame: PreparedFrame, lands: Boolean) {
        frame.failure?.let(::reportNotPacked)
        val b = bridge
        val exec = b?.frameExecutor
        // Packed, it is the frame of the core's last tick: none is owed (another view's ticked before this one's failed).
        if (frame.failure == null && !frame.unticked) tickOwed = false
        if (b != null && exec != null) {
            applyExecutor(b, exec)
            if (frame.unticked && !isPlaying && !exec.isClosed && !executorEnded(executorApplied.status)) {
                stepForRest(owesTick = true)
                if (lands) stepStanding(exec) else queueExecutorPack()
            }
        }
        deliverSignals()
        packAgain()
    }

    private fun reportNotPacked(e: Exception) =
        report(TrideKitDiagnosticKind.RUNTIME, "frameExecutor", "the standing scene was not packed: ${e.message ?: e}")

    /** A pack asked for while a frame was in flight: the frame may have packed before what the pack has to carry. */
    private fun packAgain() {
        if (!executorPackAgain) return
        executorPackAgain = false
        queueExecutorPack()
    }

    /**
     * The frame in flight, waited for and applied now — before a synchronous step ([tickOnce], [advance], [reset]),
     * [pause], [pick], an attach, new render knobs, a mode change: what follows sees the runtime and the view in the
     * same state. A closed scene only waits (nothing is shown any more).
     */
    private fun settleFrame() {
        val frame = inFlight ?: return
        inFlight = null
        val start = System.nanoTime()
        frame.await()
        preparation.settleWaitNs += System.nanoTime() - start
        if (!closed) apply(frame)
    }

    /** A frame is being prepared (tests). */
    internal val hasFrameInFlight: Boolean get() = inFlight != null

    /** Wait for the frame in flight without applying it — the next frame of the view applies it (tests). */
    internal fun awaitFrameInFlight() { inFlight?.await() }

    /**
     * One frame of the view with [dtMs], as the view's loop makes it, playing or not (tests). A standing scene's pack
     * in flight is applied first, as before every synchronous step: the frame a check asks for is then a tick's, not a
     * wake that found the pack unfinished and only carried its time.
     */
    internal fun wakeOnce(dtMs: Float, maxStepMs: Float = MAX_DT_MS) {
        checkOpenOnMain()
        if (build != null) return
        if (inFlight?.pack == true) settleFrame()
        wake(dtMs, maxStepMs, whilePlaying = false)
    }

    public fun frameStats(): TrideFrameStats? {
        checkMain()
        val (level, reason, bottleneck) = policy.stats()
        return bridge?.frameStats()?.copy(adaptationLevel = level, adaptationReason = reason, bottleneck = bottleneck)
    }

    public fun preparationReport(): Map<String, Double> {
        checkMain()
        val ms = { ns: Long -> ns / 1e6 }
        return mapOf(
            "wakes" to preparation.wakes.toDouble(), "applied" to preparation.applied.toDouble(),
            "unfinished" to preparation.unfinished.toDouble(),
            "queueTickMs" to ms(preparation.tickNs), "queuePullMs" to ms(preparation.pullNs),
            "applyMs" to ms(preparation.applyNs), "settleWaitMs" to ms(preparation.settleWaitNs),
            // The longest call that applied the build or the executor, the most such calls of one display frame took
            // together, and the share a frame has now (the names of TrideKit iOS).
            "executorCallMs" to ms(frameShare.longestCallNs), "executorFrameMs" to ms(frameShare.longestFrameNs),
            "executorShareMs" to ms(frameShare.wholeNs),
            // The last build: still going (1), what the app's synchronous calls slept for it, and how much of that with
            // nothing on its way.
            "building" to if (build != null) 1.0 else 0.0, "buildSleptMs" to ms(syncWait?.sleptNs ?: 0L),
            "buildSleptEmptyMs" to ms(syncWait?.emptyNs ?: 0L),
        )
    }

    /** A tick that ran and whose reads then threw off the main thread: its changes are applied without them. */
    private fun reportReads(failure: Exception) =
        report(TrideKitDiagnosticKind.RUNTIME, "prepare", "the frame's reads failed off the main thread: ${failure.message ?: failure}")

    /** A step's signals into [inbox], behind those an attach's step held. */
    private fun takeStepSignals(raised: List<SceneSignal>) {
        if (heldSignals.isNotEmpty()) {
            inbox += heldSignals
            heldSignals.clear()
        }
        inbox += raised
    }

    /**
     * Hand this frame's signals to the handlers, in the runtime's order — the core's new notices first taken and
     * queued, after each tick and failed call, on the main thread, outside any runtime call. One loop
     * tells them all: when a handler steps the scene, every handler hears the signal at hand and the rest of its step
     * before the new step's; when it resets the scene, the signal at hand, then the new life. Each leaves [inbox]
     * before it is told: what is behind a handler that throws (to the caller) waits for the next delivery.
     */
    private fun deliverSignals() {
        CoreNotices.pull()
        queueCoreNotices()
        if (telling) return
        telling = true
        try {
            while (true) {
                when (val s = inbox.removeFirstOrNull() ?: return) {
                    is SceneSignal.Event -> for (h in eventHandlers.values.toList()) h(s.event)
                    is SceneSignal.State -> for (h in stateHandlers.values.toList()) h(s.change)
                    is SceneSignal.Problem -> for (h in diagnosticHandlers.values.toList()) h(s.diagnostic)
                }
            }
        } finally {
            telling = false
        }
    }

    private fun publishDiagnostics(found: List<EvalDiagnostic>) {
        for (d in found) {
            val message = d.message + (d.suggestion?.let { " — $it" } ?: "")
            report(TrideKitDiagnosticKind.EVALUATION, d.pointer, "${d.kind}: $message")
        }
    }

    private val reported = HashSet<TrideKitDiagnostic>()

    /** Steps the scene ran (instrumentation: the render-rate tests count the loop's wakes). */
    internal var tickCount: Long = 0L
        private set

    /** What the scene draws only in part: added to [partialDrawNotice] (each reason once per build) and said once to [onDiagnostic]. */
    private fun notePartialDraw(notice: String, code: String? = null) {
        val said = partialDrawNotice
        // Another view of the scene hears the same reasons again.
        if (said == null || notice !in said) partialDrawNotice = said?.let { "$it; $notice" } ?: notice
        report(TrideKitDiagnosticKind.RUNTIME, "partialDraw", notice, code)
    }

    /** A problem of the showing view (a refused render rate): [onDiagnostic] hears it once, at once. */
    internal fun reportFromView(subject: String, message: String) =
        reportNow(TrideKitDiagnosticKind.RUNTIME, subject, message)

    /**
     * Logged (`WARNING`; an evaluation's under `tride.eval`) and queued for [onDiagnostic] once per (kind, subject,
     * message); delivered after the frame. The core's notices are in the log already ([CoreNotices.pull]):
     * [logged] keeps them out of it. [again]: a problem whose own rule says when it is told ([FirstShowStall]).
     */
    private fun report(
        kind: TrideKitDiagnosticKind, subject: String, message: String, code: String? = null, logged: Boolean = true,
        again: Boolean = false,
    ) {
        val d = TrideKitDiagnostic(kind, subject, message, code)
        if (!reported.add(d) && !again) return
        if (logged) {
            if (kind == TrideKitDiagnosticKind.EVALUATION) TrideLog.warning(TrideLog.EVAL) { "$subject: $message" }
            else TrideLog.warning(TAG) { message }
        }
        inbox += SceneSignal.Problem(d)
    }

    /** The process's core notices this scene has not handed out yet, queued as diagnostics. */
    private fun queueCoreNotices() {
        val (notices, next) = CoreNotices.since(coreNoticeCursor)
        coreNoticeCursor = next
        for (message in notices) {
            val d = CoreNotices.diagnostic(message)
            report(d.kind, d.subject, d.message, d.code, logged = false)
        }
    }

    /** New core notices another scene took: handed to this scene's diagnostics now (main thread). */
    internal fun deliverCoreNotices() {
        if (!closed) deliverSignals()
    }

    /** [report] outside a tick: delivered at once. */
    private fun reportNow(kind: TrideKitDiagnosticKind, subject: String, message: String) {
        report(kind, subject, message)
        deliverSignals()
    }

    /** Problems met while the scene is loaded into a view. */
    private fun reportLoad(subject: String, message: String, code: String? = null) =
        report(TrideKitDiagnosticKind.LOAD, subject, message, code)

}

/**
 * A build's resource portion against its first tick's packet: the executor holds one prepared packet,
 * so a first tick prepared while the portion still waits for the main thread's `apply` leaves its packet in the core.
 * Whichever comes second — the portion's apply ([applied], main thread) or that refused prepare ([left], build thread) —
 * has the packet prepared on the build thread.
 */
internal class ResourcePortion {
    private val state = java.util.concurrent.atomic.AtomicInteger()

    /** The packet left behind the portion is being prepared on the build thread. */
    @Volatile var onTheWay = false

    /** Main thread, the portion applied: `true` once, when the first tick's packet was left behind it. */
    fun applied(): Boolean = state.getAndUpdate { it or APPLIED } == LEFT

    /** Build thread, the first tick's prepare found the portion waiting: `true` when it was applied since. */
    fun left(): Boolean = state.getAndUpdate { it or LEFT } == APPLIED

    private companion object {
        const val APPLIED = 1
        const val LEFT = 2
    }
}
