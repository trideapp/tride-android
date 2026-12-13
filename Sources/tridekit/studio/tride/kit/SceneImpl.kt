/**
 * `SceneImpl` — the one implementation of `TrideKitScene` for an Android and a desktop JVM host: the runtime
 * (`studio.tride.core.TrideScene`) ticks, `FrameDispatcher` routes the frame to a `FilamentSceneBridge`; the host
 * writes facts and hears events / state changes AFTER the frame that shows them reached Filament. The public class
 * is each platform's own (`tridekit/src/main`, `tridekit-jvm/src/main`): the same calls and words over this one
 * implementation, Android's with its four calls for Media3 sound and `Bitmap` / `Uri` pictures
 * (`TrideKitSceneFacadeTest` holds the shared text equal). The public types the calls take and return
 * (`TrideKitEvent`, `TrideKitDiagnostic`, `TrideImageResult`, …) are declared here, once.
 *
 * Public API (internal): the calls of `TrideKitScene` (their words are on it), and for the views and checks
 * `build` / `stepBuild` / `finishBuild` / `attach` (synchronous) / `detach`, `onFrame` / `loopResumed` / `wakeOnce`,
 * `audio`, `loadImage`, `isClosed`
 * (`TrideKitSceneInternals.kt` hands them on from a `TrideKitScene`).
 *
 * Non-obvious constraints:
 *   - The manifest is never parsed here. A view builds the scene from the core's scene record (`RecordScene`):
 *     one place per node row, the rest pose as a quaternion; the core says each
 *     node's visibility to the renderer (`/node/{uid}/drawVisible`), and every node with a datablock draws the
 *     core's mesh: a file mesh as gltfio draws its primitives, in the record's materials (one ubershader
 *     instance per slug and key), a procedural one in the core's look. A scene the core hands no record of is
 *     not built: the build fails with `IllegalStateException("scene not built: …")`.
 *   - A view's build (`SceneBuild`): the runtime's reads and first tick on the build thread, the bridge
 *     calls on the main thread in steps, in the old order; no tick or frame of the scene before the last step. Calls
 *     taking the runtime's lock meanwhile wait (pictures held, `play` remembered, `pick` empty); `tickOnce` /
 *     `advance` / `reset` finish the build first.
 *   - A light / camera is the node row that names it: built from the record's resolved values on its
 *     node's place, posed and hidden by the node's lanes like any node (a hidden node's light goes dark); live
 *     parameters arrive resolved and paired from the core, nothing is held here.
 *   - Generators (`listGenerators`) and the record's datablock nodes are listed at attach and drawn from the
 *     runtime's meshes; a node a deformer bends (`listDeformedNodes`, `/deformed/`) draws the runtime's bent
 *     mesh the same way; a trunk is pulled again only when its `trunkEpoch` moved. Module
 *     instances' rows (`generatorModuleColors`) come with their transforms where the node material samples them.
 *   - The runtime holds the only copy of the archive (`assetBytes`) and hands out only changed values: a new
 *     bridge (`attach`) asks for a full frame before its first tick.
 *   - Node materials load at attach, before any mesh; a package missing or foreign to this engine
 *     (`materialPackageInfo`) leaves the built-in look; the tick that lays an app picture rebinds photo slots.
 *     Only uniforms whose lanes moved go to the bridge (`SentUniforms`); a node-graph input never moves the
 *     look, so a tick writing only those does not pull it.
 *   - The render knobs are laid over the scene's settings by the runtime (`renderSettingsWith`), never here; no
 *     knob = exactly the scene's settings. A change is applied on the same view at once (no reload, the scene
 *     plays on), the live render leaves stay on top, and an on-demand view draws one frame. Cleared over a
 *     scene without render settings, the view draws as a new one (`restoreInitialRenderSettings`). Dynamic
 *     resolution the host turns on is watched for frame times (`watchFrameTime`): a backend that times none is
 *     said once.
 *   - Frame statistics (`frameStats`) are the attached bridge's counters, started at zero by every attach; a late
 *     background tick counts there too. No view = `null`.
 *   - A tick after a move of the bridge's own camera sends it with `setViewport` first (Look at Camera tags turn toward it on that tick).
 *   - The view's steps run on TrideKit's preparation thread (`tickMode`, `ScenePreparation`): a frame of the view
 *     applies the frame that thread finished, then queues the next tick — the picture one display frame behind.
 *     Signals reach the handlers on the main thread right after their tick's changes reached the bridge, in the
 *     runtime's order. `tickOnce`, `advance`, `reset`, `pause`, `pick`, an attach and new render knobs apply the
 *     frame in flight first (`settleFrame`); `MAIN_THREAD` is the old path.
 *   - The zero-time step an attach runs (the view's first frame) is TrideKit's, not the host's: its events and
 *     state changes go ahead of the next step's (`play`'s first frame, `tickOnce`, `advance`), never inside the
 *     attach; `reset` drops them (its own step enters the scene afresh).
 *   - The log is `TrideKitLog`'s (one level per process, `WARNING` by default): the tick writes no line at any
 *     level; the core's notices are taken after each load and tick (`CoreNotices`) and reach every open scene's
 *     [onDiagnostic] as `RUNTIME` `core.notice`.
 *   - Threads: the constructor and the runtime-only calls (`setBinding` / `getBinding` / `trigger` / `setInputs` /
 *     `inputsJson` / `readProperty` / `currentState` / layers / `bindInput` / `availableBindings` / `validateBindings` /
 *     `dragAxes`) may run on any thread (the runtime locks itself); every call that steps, draws, touches, subscribes or closes is the
 *     main thread's and throws `IllegalStateException` elsewhere — the frame on the main thread would otherwise
 *     meet the half-written dispatch state far from the call (`checkMain`).
 */
package studio.tride.kit

import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import studio.tride.core.EvalDiagnostic
import studio.tride.core.TrideBonePalette
import studio.tride.core.TrideDatablockMesh
import studio.tride.core.TrideBoundInput
import studio.tride.core.TrideDragAxes
import studio.tride.core.TrideEnvironmentSourceRef
import studio.tride.core.TrideGeneratedGeometry
import studio.tride.core.TrideHostCamera
import studio.tride.core.TrideInputMapping
import studio.tride.core.TrideInputSource
import studio.tride.core.TrideLayerStateChangeListener
import studio.tride.core.TrideMaterialGraphProblem
import studio.tride.core.TrideMaterialParams
import studio.tride.core.TrideModuleBindingDescriptor
import studio.tride.core.TrideMutation
import studio.tride.core.TridePulseLook
import studio.tride.core.TrideOutgoingEventListener
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideRenderSettings
import studio.tride.core.TrideParametricNode
import studio.tride.core.TridePointerPhase
import studio.tride.core.TrideScene
import studio.tride.core.TrideSceneRecord
import studio.tride.core.TrideStateChange
import studio.tride.core.TrideValue
import studio.tride.core.materialObjectSeed
import studio.tride.core.materialPackageInfo
import studio.tride.kit.record.RecordScene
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

    /** A change the scene made that this kit cannot show; subject = its address. */
    POINTER,

    /** A runtime call that failed; subject = the call. */
    RUNTIME,
}

/** A problem the scene met. Each (kind, subject, message) is reported once, after the frame it happened in. */
public data class TrideKitDiagnostic(
    val kind: TrideKitDiagnosticKind,
    val subject: String,
    val message: String,
    /**
     * The problem's name where every host shares one: `material.package-missing`, `material.package-stale`,
     * `material.package-version`, `material.package-refused` (a node material drawn plainly); `null` otherwise.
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

internal class SceneImpl(trdBytes: ByteArray) : AutoCloseable {
    companion object {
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

        /** A build applied without a view's frames: one share every this many ms, half a 60 Hz frame each by default. */
        private const val PUMP_MS = 16L

        /** Node writes a step poses: a scene's whole first frame is spread, an ordinary tick takes one step. */
        private const val NODE_WRITES_PER_STEP = 256
        private const val PUMP_IDLE_NS = 50_000_000L
        private const val DEFAULT_BUDGET_NS = 8_333_333L

        /** The engine's material version (its built-in package's `materialPackageInfo`), read once per process. */
        @Volatile
        private var engineVersion: UInt? = null

        /**
         * The core's material problems a scene tells (`materialGraphProblems`: stale / version records, a
         * package the archive does not hold): once per material and code, in the core's words.
         */
        internal fun materialProblemsToTell(problems: List<TrideMaterialGraphProblem>): List<TrideMaterialGraphProblem> =
            problems.distinctBy { it.slug to it.code }

        /** The core's code of a package that did not load on this device. */
        internal const val PACKAGE_REFUSED: String = "material.package-refused"

        /**
         * A package the core accepted and this device refused (its version or backend, or `Material.Builder`):
         * drawn plainly, told as [PACKAGE_REFUSED] in the core's words. The text is the core's
         * `MaterialPackageProblem::Refused` (`material_graphs.rs`), which no FFI call hands out for a package
         * the core itself accepted; `MaterialPackageWordsTest` holds the two equal.
         */
        internal fun hostRefused(slug: String, family: String): TrideMaterialGraphProblem = TrideMaterialGraphProblem(
            slug, family, PACKAGE_REFUSED,
            "This scene's material '$slug' could not be loaded on this device and is drawn plainly. Open the scene in the Tride editor of this version and save it again.",
        )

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

    private val core: TrideScene = loadCore(trdBytes).also { it.setChangedOnly(true) }
    private var bridge: FilamentSceneBridge? = null
        // A bridge disposed behind the view's back (a host calling `dispose` itself) is no bridge.
        get() = field?.takeUnless { it.isDisposed }
    /** The bridge this scene draws through now (`null` while no live view shows it). */
    internal val attachedBridge: FilamentSceneBridge? get() = bridge

    // Signals of the frame being shown, drained after its dispatch (main thread).
    private val inbox = ArrayList<SceneSignal>()
    /**
     * Signals of the zero-time step an attach runs (the view's first frame, whole): TrideKit's step, not the
     * host's, so they wait and go ahead of the next step's ([play]'s first frame, [tickOnce], [advance]), not
     * inside the attach (a Compose `AndroidView` factory): the initial `onEnter` events reach the handlers
     * subscribed before [play], as the first step's.
     */
    private val heldSignals = ArrayList<SceneSignal>()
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

    private var pendingAdvance: MutableList<TrideMutation> = ArrayList()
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

    /** The app's decoded pictures by `(input, revision)` — the one store slot textures are built from. */
    private val pictures = HostPictureStore()
    private val imageRequests = HostImageRequests()
    /** Inputs whose kept pictures may change at the next tick (a new picture, a failure, a clear). */
    private val picturesToPrune = LinkedHashSet<String>()
    @Volatile private var closed = false
    /** The view asks before it forwards a touch or a size: a closed scene on screen draws nothing more. */
    internal val isClosed: Boolean get() = closed
    public var isPlaying: Boolean = false
        private set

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
    /** The core's reads the preparation thread made for the frame being applied; `null` = the core itself. */
    private var pulls: CorePulls? = null

    public var partialDrawNotice: String? = null
        private set

    /** The scene as built from the core's record (the table nodes, lights and cameras go through); `null` before a view built it. */
    private var recordScene: RecordScene? = null
    /** Each row's visibility to the renderer, as the core said it last. */
    private val drawVisible = HashMap<Int, Boolean>()
    private var lastFrameNanos = 0L

    private var viewportWidth = 0f
    private var viewportHeight = 0f
    /** The size the view last reported, in dp (tests). */
    internal val viewportSize: Pair<Float, Float> get() = viewportWidth to viewportHeight
    /** What the last `setViewport` carried: a tick sends it again only when the view or its camera moved. */
    private var sentViewport: Triple<Float, Float, TrideHostCamera?>? = null

    // ---- dispatcher state (bound at attach) ----
    private class Baseline(val position: DoubleArray, val rotation: DoubleArray, val scale: DoubleArray)
    private val nodeIdToIndex = HashMap<String, Int>()
    private val baselines = HashMap<String, Baseline>()
    /** The host's render knobs (a copy: the record's fields are mutable); `null` = none. */
    private var knobs: TrideRenderOverrides? = null
    /** Saturation, fog colour and bloom strength as the frames wrote them over the authored settings. */
    private var liveRender = LiveRenderLeaves(doubleArrayOf(0.0, 0.0, 0.0))

    // ---- generators ----
    private val generatorHostIndex = HashMap<String, Int>()
    /** Generator id → the uid of the node that hosts it (a node material's object). */
    private val generatorHostUid = HashMap<String, String>()
    private val generatorMaterialSlug = HashMap<String, String>()
    private val generatorMaterialParams = HashMap<String, TrideMaterialParams>()
    private val generatorPulseLook = HashMap<String, TridePulseLook>()
    private val generatorModules = HashMap<String, List<TrideModuleBindingDescriptor>>()
    private val registeredModuleMeshes = HashMap<String, String>()
    /**
     * Datablock uid → the draws its module mesh makes: one part per draw group of an Extrude cloned
     * as a module — a derived uid, the group's slice of the indices, its own look — or the mesh itself. Every
     * per-datablock cache here is keyed by the PART's uid.
     */
    private val moduleParts = HashMap<String, List<ModulePart>>()
    /** Parametric nodes of the scene, listed once at attach. */
    private var parametricNodes: List<TrideParametricNode> = emptyList()
    /** The `trunkEpoch` each generator's uploaded trunk came from. */
    private val uploadedTrunkEpoch = HashMap<String, Long>()
    private val moduleMaterialParams = HashMap<String, TrideMaterialParams?>()
    private val moduleMaterialSlug = HashMap<String, String>()
    private val paletteSent = HashMap<String, TrideMaterialParams>()
    /** Node material slug → the families its packages loaded for on the bridge. */
    private val materialGraphFamilies = HashMap<String, MutableList<String>>()
    /** The uniforms last handed to the bridge per node material and family. */
    private val sentUniforms = SentUniforms()
    private val assetBytesCache = HashMap<String, ByteArray?>()
    private fun cachedAssetBytes(uri: String): ByteArray? = assetBytesCache.getOrPut(uri) { core.assetBytes(uri) }

    // The core's reads of a frame: from the preparation thread's pulls while a prepared frame is applied.
    private fun coreGeometry(id: String) =
        (pulls.let { if (it != null) it.generatedGeometry(id, core) else core.generatedGeometry(id) }).also { trace("geometry $id", it) }
    private fun coreTransforms(id: String, symbol: String) =
        (pulls.let { if (it != null) it.moduleTransforms(id, symbol, core) else core.generatorModuleTransforms(id, symbol) }).also { trace("transforms $id $symbol", it) }
    private fun coreColors(id: String, symbol: String) =
        (pulls.let { if (it != null) it.moduleColors(id, symbol, core) else core.generatorModuleColors(id, symbol) }).also { trace("rows $id $symbol", it) }
    private fun coreFlow(id: String) =
        (pulls.let { if (it != null) it.flow(id, core) else core.generatorFlow(id) }).also { trace("flow $id", it) }
    private fun coreDatablock(uid: String) =
        (pulls.let { if (it != null) it.datablockMesh(uid, core) else core.datablockMesh(uid) }).also { trace("datablock $uid", it) }
    private fun coreDeformed(uid: String) =
        (pulls.let { if (it != null) it.deformedMesh(uid, core) else core.deformedMesh(uid) }).also { trace("deformed $uid", it) }
    private fun coreEnvironment() =
        (pulls.let { if (it != null) it.environmentFrame(core) else core.environmentFrame() }).also { trace("environment", it) }
    private fun coreParams(slug: String) =
        (pulls.let { if (it != null) it.params(slug, core) else core.materialParams(slug) }).also { trace("params $slug", it) }
    private fun coreGraph(slug: String, family: String) =
        (pulls.let { if (it != null) it.graph(slug, family, core) else core.materialGraph(slug, family) }).also { trace("graph $slug $family", it) }
    private fun coreGraphValues(slug: String, family: String) =
        (pulls.let { if (it != null) it.values(slug, family, core) else core.materialGraphValues(slug, family) }).also { trace("values $slug $family", it) }

    /**
     * Everything a frame hands the bridge from the runtime, as text, in order (checks: the two tick modes against
     * each other); `null` = not traced.
     */
    internal var frameTrace: ((String) -> Unit)? = null

    private fun trace(what: String, value: Any?) {
        val sink = frameTrace ?: return
        fun text(v: Any?): String = when (v) {
            null -> "-"
            is ByteArray -> "bytes ${v.size} ${v.contentHashCode()}"
            is TrideGeneratedGeometry -> "mesh ${v.epoch} ${v.topology} " + listOf(v.positions, v.normals, v.uvs, v.flow, v.colors, v.indices, v.tangents).joinToString { text(it) }
            is TrideDatablockMesh -> "datablock ${v.contentHash} " + listOf(v.positions, v.normals, v.indices).joinToString { text(it) }
            is studio.tride.core.TridePulseTable -> "pulses ${v.count} ${text(v.rows)}"
            is TrideBonePalette -> "palette ${v.mesh} ${v.part} ${text(v.bones)} ${v.bounds}"
            is TrideMutation -> "${v.pointer}=${v.typedValue}"
            is List<*> -> v.joinToString(prefix = "[", postfix = "]") { text(it) }
            else -> v.toString()
        }
        sink("$what: ${text(value)}")
    }

    /** What this scene draws, for the preparation thread's reads of the next frame. */
    private fun pullPlan(bridge: FilamentSceneBridge): PullPlan {
        val gen = bridge.generators
        val rows = HashSet<String>()
        if (gen != null) for ((id, modules) in generatorModules) for (binding in modules) {
            if (moduleParts[binding.datablock].orEmpty().any { gen.samplesInstanceColors(moduleMaterialSlug[it.uid]) }) {
                rows += CorePulls.key(id, binding.symbol)
            }
        }
        return PullPlan(
            modules = HashMap(generatorModules),
            rowSymbols = rows,
            registered = HashSet(moduleParts.keys),
            uploadedTrunk = HashMap(uploadedTrunkEpoch),
            pulsed = HashSet(generatorPulseLook.keys),
            parametric = parametricNodes,
            graphFamilies = materialGraphFamilies.mapValues { it.value.toList() },
            slotSlugs = gen?.photoSlotSlugs()?.toHashSet() ?: emptySet(),
        )
    }

    private val resolver = object : NodeResolver {
        override fun resolveManifestNode(nodeId: String): String? = if (baselines.containsKey(nodeId)) nodeId else null
        override fun gltfIndexForNode(nodeId: String): Int? = if (baselines.containsKey(nodeId)) nodeIdToIndex[nodeId] else null
    }
    private val morphWeights = MorphWeightHolder()
    private val accumulator = OverrideAccumulator(object : BaselineLookup {
        override fun position(nodeId: String) = baselines[nodeId]?.position ?: doubleArrayOf(0.0, 0.0, 0.0)
        override fun scale(nodeId: String) = baselines[nodeId]?.scale ?: doubleArrayOf(1.0, 1.0, 1.0)
        override fun rotationQuat(nodeId: String) = baselines[nodeId]?.rotation ?: doubleArrayOf(0.0, 0.0, 0.0, 1.0)
    })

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
        CoreNotices.open(this)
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
        settleFrame()
        knobs = next
        // A build reads the knobs when it applies the settings.
        if (build == null) bridge?.let { applyRenderSettings(it, fresh = false) }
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
     * replacement over) and what a slot texture still binds.
     */
    private fun prunePictures() {
        if (picturesToPrune.isEmpty()) return
        val gen = bridge?.generators
        for (name in picturesToPrune) {
            val input = core.imageInput(name)
            val keep = HostPictureStore.keptRevisions(
                input?.status, input?.revision?.toLong() ?: 0L, input?.width?.toInt() ?: 0, gen?.boundRevisions(name) ?: emptySet(),
            )
            pictures.retain(name, keep)
        }
        picturesToPrune.clear()
    }

    /**
     * The view size and, while the bridge draws through its own camera, that camera; [onlyIfMoved]: the tick's
     * check; [cameraOf]: the bridge whose camera it is (a build's, before the scene draws in it).
     */
    private fun pushViewport(onlyIfMoved: Boolean = false, cameraOf: FilamentSceneBridge? = bridge) {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        var camera: TrideHostCamera? = null
        val b = cameraOf
        if (b != null && b.activeCameraId == null) {
            val pose = b.defaultCameraPose()
            camera = TrideHostCamera(
                pose.position[0].toFloat(), pose.position[1].toFloat(), pose.position[2].toFloat(),
                pose.rotation[0].toFloat(), pose.rotation[1].toFloat(), pose.rotation[2].toFloat(), pose.rotation[3].toFloat(),
                pose.yfov.toFloat(),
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
        bridge?.onWake?.invoke()
    }

    public fun pause() {
        checkMain()
        // The frame in flight is shown: a paused scene stands where its last tick left it.
        settleFrame()
        carriedMs = 0f
        isPlaying = false
        lastFrameNanos = 0L
    }

    /** The view's frame: a tick while playing (dt from the frame timestamps, clamped to two 60 Hz frames). */
    internal fun onFrame(frameTimeNanos: Long, maxDtMs: Float = MAX_DT_MS) {
        // A scene being built ticks once it is applied: its first tick is the build's.
        if (!isPlaying || closed || build != null) return
        val dtMs = if (lastFrameNanos == 0L) 1000f / 60f else min((frameTimeNanos - lastFrameNanos) / 1_000_000f, maxDtMs)
        lastFrameNanos = frameTimeNanos
        wake(dtMs, maxDtMs)
    }

    /**
     * The view's frame loop stood (its window was hidden: the app in the background) and runs again: the next
     * frame's step starts afresh, and a playing scene's runtime hears its loop resume, as after [play].
     */
    internal fun loopResumed() {
        lastFrameNanos = 0L
        carriedMs = 0f
        if (!isPlaying) return
        if (build != null) { resumeAfterBuild = true; return }
        try {
            core.resume()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "resume", e.message ?: e.toString()) }
    }

    public fun tickOnce(dtMs: Float) {
        checkOpenOnMain()
        // Synchronous whatever the mode: a build in progress is finished, the frame in flight lands, then this step.
        finishBuild()
        settleFrame()
        tickAndDispatch(dtMs)
    }

    public fun reset() {
        checkOpenOnMain()
        finishBuild()
        settleFrame()
        // Signals from before the reset are of a scene that is gone: reset's step enters it afresh.
        heldSignals.clear()
        core.reset()
        // The runtime forgot what it handed out: this frame is whole.
        tickAndDispatch(0f, complete = true)
    }

    public fun advance(scriptJson: String): TrideKitAdvance {
        checkOpenOnMain()
        finishBuild()
        settleFrame()
        audio.hear()
        pushViewport(onlyIfMoved = true)
        val result = core.advance(scriptJson)
        takeStepSignals(coreSignals.drain())
        publishDiagnostics(result.tick.diagnostics)
        val b = bridge
        if (b != null) {
            if (result.tick.mutations.isNotEmpty()) { dispatch(result.tick.mutations, b); b.needsRender = true }
            applyBonePalettes(result.tick.bonePalettes, b)
        } else {
            // Without a view the palettes go: `attach` asks the core for its whole frame, every palette again.
            pendingAdvance += result.tick.mutations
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
        if (bridge === from) bridge = null
    }

    // ---------------------------------------------------------------------------------------------
    // Build: prepared on the build thread, applied to the bridge on the main thread in steps
    // ---------------------------------------------------------------------------------------------

    /** The build in progress (one at a time); `null` once the scene is built, or while no view builds it. */
    private var build: SceneBuild? = null
    /** A view is building this scene: it draws nothing of it yet, its ticks wait. */
    internal val isBuilding: Boolean get() = build != null

    /** A build into [bridge] is in progress. */
    internal fun isBuildingInto(bridge: FilamentSceneBridge): Boolean = build?.bridge === bridge

    /** Checks: the build's frame prepared, nothing applied ([stepBuild] with a zero budget applies one step). */
    internal fun awaitBuildPrepared() {
        val b = build ?: return
        if (b.start()) prepare(b) else b.awaitPrepared()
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
    /** The packages this scene checked: archive uri → content key and this engine's verdict (the archive never changes). */
    private val packageChecks = java.util.concurrent.ConcurrentHashMap<String, PackageCheck>()
    private class PackageCheck(val size: Int, val key: String, val version: UInt?, val backends: List<String>?)
    /** The draws of module meshes the build thread packed, by part uid, while a build applies. */
    private var buildPacked: Map<String, PackedStreams>? = null
    /** The datablock nodes' meshes the build thread packed, by the mesh read, while a build applies (each used once). */
    private var buildMeshPacked: MutableMap<TrideDatablockMesh, MutableList<PackedStreams>>? = null

    /**
     * The synchronous path: the build prepared on this thread and applied whole before this returns — the
     * desktop's offscreen view, checks. Throws what the build met (`scene not built: …`).
     */
    internal fun attach(bridge: FilamentSceneBridge, assets: KitAssets?) {
        val b = startBuild(bridge, assets, null, async = false)
        finishBuild()
        b.frame.failure?.let { throw it }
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
    private fun startBuild(bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener?, async: Boolean): SceneBuild {
        checkOpenOnMain()
        cancelBuild()
        // The frame in flight was prepared for the view before (or none): it lands there first.
        settleFrame()
        // The scene leaves the view it drew in; it draws in [bridge] once built.
        this.bridge = null
        // The default camera is the core's framing for the view's aspect — no rule of the bridge's own.
        bridge.framingFor = { aspect -> core.defaultFraming(aspect) }
        bridge.frameDefaultCameraNow()
        val b = SceneBuild(bridge, assets, listener, bridge.engine.backend.name.lowercase(), knobs?.copy())
        build = b
        tickCount++
        audio.hear()
        // The view's own camera when the scene has no camera of its own (the record decides only after the
        // build; an authored camera the record lacks gets the view's camera from the second tick).
        pushViewport(cameraOf = if (authoredCamera == null) bridge else null)
        try {
            core.sealInputs()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "sealInputs", e.message ?: e.toString()) }
        if (async) {
            SceneBuildQueue.post(b) { prepare(b) }
            // A view in a window steps it from its next frame; the messages take over only when none does.
            lastViewStepNs = System.nanoTime()
            mainQueue.removeCallbacks(pump)
            mainQueue.postDelayed(pump, PUMP_MS)
        } else if (b.start()) prepare(b)
        return b
    }

    /** Checks: runs on the build thread as the build's frame starts (a throw fails the build). */
    internal var prepareStartedForChecks: (() -> Unit)? = null

    /** When a view last applied a share of the build ([stepBuild]), and the budget it gave. */
    private var lastViewStepNs = 0L
    private var lastBudgetNs = DEFAULT_BUDGET_NS

    /**
     * A build no view applies — its view out of any window, its frame loop standing (the app hidden) — is applied
     * by main-thread messages of a view's share instead, one every [PUMP_MS]: it never waits for a frame that does
     * not come, and what waits on it (pictures, held calls) goes on.
     */
    private val pump: Runnable = Runnable {
        val b = build ?: return@Runnable
        if (b.isPrepared && System.nanoTime() - lastViewStepNs > PUMP_IDLE_NS) {
            val start = System.nanoTime()
            runSteps(b, start) { next -> System.nanoTime() - start + b.foresee(next) <= lastBudgetNs }
        }
        if (build === b) mainQueue.postDelayed(pump, PUMP_MS)
    }

    /** The scene's authored camera (static: the manifest's), read once at load. */
    private val authoredCamera: String? = core.activeCamera()

    /**
     * The build's frame — every read of the runtime the steps will need, in the order the steps need them, and the
     * first tick — on the build thread (or the caller's, the synchronous path). Touches the runtime and pure code only.
     */
    private fun prepare(b: SceneBuild) {
        val f = b.frame
        val t0 = System.nanoTime()
        try {
            prepareStartedForChecks?.invoke()
            b.check()
            val record = core.sceneRecord() ?: throw IllegalStateException("scene not built: the runtime handed no scene record")
            f.record = record
            f.built = RecordScene(record)
            b.check()
            try {
                core.setDrawVisibility(true)
            } catch (e: Exception) {
                f.drawVisibilityProblem = "the runtime does not say what is drawn: ${e.message}"
            }
            prepareMaterialGraphs(b)
            prepareGenerators(b)
            prepareParametricNodes(b)
            // The settings with the knobs the build started with, in the order the runtime was always read.
            b.check()
            f.renderSettings = core.renderSettingsWith(b.knobs ?: TrideRenderOverrides())
            prepareEnvironment(b)
            // A new bridge holds nothing the runtime already handed out: the first tick is whole.
            b.check()
            core.requestFullFrame()
            try {
                val t = System.nanoTime()
                val tick = core.tick(0f)
                b.tickNs = System.nanoTime() - t
                f.tick = tick
                f.signals = coreSignals.drain()
                if (tick.mutations.isNotEmpty()) {
                    // The record's own tables: the scene's are written only when the build applies.
                    val r = routeMutations(tick.mutations.map { PointerMutation(it.pointer, decode(it)) }, recordResolver(f.built))
                    f.routed = r
                    val first = CorePulls.prefetch(r, buildPlan(f), core)
                    f.first = first
                    // The module meshes the first tick rebuilds (a datablock its clones wear), packed per draw as at load.
                    for (uid in r.datablockGeometry) {
                        if (f.generators.none { d -> d.modules.any { it.datablock == uid } }) continue
                        val mesh = first.datablockMesh(uid, core) ?: continue
                        for ((part, sub) in moduleDraws(uid, mesh)) {
                            val key = CorePulls.key(part.uid, sub.contentHash)
                            if (!f.modulePacked.containsKey(key)) MeshPacking.packModule(sub)?.let { f.modulePacked[key] = it }
                        }
                    }
                    // The datablock nodes the first tick draws anew, packed here as well: once for each upload it makes of
                    // them (a rebuilt datablock, then a bent node, may upload the same node twice).
                    for (n in f.built.datablockNodes) {
                        val uploads = (if (n.datablockUid in r.datablockGeometry) 1 else 0) + (if (n.nodeUid in r.deformedGeometry) 1 else 0)
                        if (uploads == 0) continue
                        val mesh = first.deformedMesh(n.nodeUid, core) ?: first.datablockMesh(n.datablockUid, core) ?: continue
                        repeat(uploads) { packParametric(f, mesh, n, again = true) }
                    }
                }
            } catch (e: Exception) {
                f.tickFailure = e
                f.signals = coreSignals.drain()
            }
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

    /** The node lookup of a record, as the build applies it ([loadByRecord]). */
    private fun recordResolver(built: RecordScene): NodeResolver {
        val rows = HashMap<String, Int>()
        for ((row, uid) in built.uidAt.withIndex()) rows[uid] = row
        return object : NodeResolver {
            override fun resolveManifestNode(nodeId: String): String? = if (rows.containsKey(nodeId)) nodeId else null
            override fun gltfIndexForNode(nodeId: String): Int? = rows[nodeId]
        }
    }

    /** What the first tick's dispatch will read: the scene as the steps leave it ([pullPlan] of the built scene). */
    private fun buildPlan(f: BuildFrame): PullPlan {
        val modules = HashMap<String, List<TrideModuleBindingDescriptor>>()
        for (d in f.generators) if (d.modules.isNotEmpty()) modules[d.id] = d.modules
        val families = HashMap<String, MutableList<String>>()
        val slots = HashSet<String>()
        val rowSlugs = HashSet<String>()
        for (p in f.packages) {
            if (p.why != null) continue
            families.getOrPut(p.slug) { ArrayList() } += p.family
            if (p.graph.groups.any { it.hostImage != null }) slots += p.slug
            if (p.family == "instanced" && p.graph.instanceColors) rowSlugs += p.slug
        }
        val rows = HashSet<String>()
        for ((id, list) in modules) for (binding in list) {
            val mesh = f.before.datablockMesh(binding.datablock, core)
            val slugs = if (mesh == null) emptyList() else if (mesh.groups.isEmpty()) listOf(mesh.material) else mesh.groups.map { it.material }
            if (slugs.any { it in rowSlugs }) rows += CorePulls.key(id, binding.symbol)
        }
        return PullPlan(
            modules = modules,
            rowSymbols = rows,
            registered = modules.values.flatten().map { it.datablock }.toHashSet(),
            uploadedTrunk = emptyMap(),
            pulsed = f.generators.filter { it.pulse != null }.map { it.id }.toHashSet(),
            parametric = f.built.datablockNodes,
            graphFamilies = families,
            slotSlugs = slots,
        )
    }

    /**
     * Every node material's packages with this device's verdict (its engine's version and backend — a foreign
     * package aborts in `Material.Builder`), their content keys and current uniforms. A package is checked and
     * keyed once per scene ([packageChecks]); the engine's version once per process ([engineMaterialVersion]).
     */
    private fun prepareMaterialGraphs(b: SceneBuild) {
        val f = b.frame
        b.check()
        val slugs = core.materialGraphSlugs()
        f.materialSlugs = slugs.size
        if (slugs.isNotEmpty()) {
            val engineVersion = engineMaterialVersion(b.assets)
            for (slug in slugs) for (family in listOf("mesh", "generated", "instanced")) {
                b.check()
                val graph = core.materialGraph(slug, family) ?: continue
                // A package the archive does not hold, or one the core refused, is the core's problem.
                val bytes = core.assetBytes(graph.packageUri) ?: continue
                val check = packageChecks[graph.packageUri]?.takeIf { it.size == bytes.size } ?: run {
                    val info = materialPackageInfo(bytes)
                    PackageCheck(bytes.size, KeyedBytes.sha256(bytes), info?.version, info?.backends)
                }.also { packageChecks[graph.packageUri] = it }
                val why = when {
                    check.version == null -> "not a material package"
                    check.version != engineVersion -> "package version ${check.version}, engine $engineVersion"
                    b.backend !in check.backends.orEmpty() -> "built for ${check.backends.orEmpty().joinToString()}, the engine draws with ${b.backend}"
                    else -> null
                }
                f.packages += BuildFrame.Package(slug, family, graph, KeyedBytes(check.key, bytes), why)
                if (why == null) f.before.keepValues(slug, family, core)
                for (group in graph.groups) for (ref in group.layers) ref?.let {
                    keepAsset(f, it.uri)
                    // The array layer decoded here, once for the package that will upload it.
                    if (why == null) f.pictures.keepDecoded(it.uri, group.width.toInt(), group.height.toInt(), f.assetBytes[it.uri])
                }
            }
        }
        f.materialProblems = core.materialGraphProblems()
    }

    private fun keepAsset(f: BuildFrame, uri: String) {
        if (!f.assetBytes.containsKey(uri)) f.assetBytes[uri] = core.assetBytes(uri)
    }

    private fun keepPictures(f: BuildFrame, params: TrideMaterialParams?) {
        if (params == null) return
        for (ref in listOfNotNull(params.baseColorTexture, params.emissiveTexture, params.diffuseTransmissionColorTexture)) keepAsset(f, ref.uri)
    }

    /** Each generator's trunk (packed) and its modules' meshes (packed per draw part), transforms and rows. */
    private fun prepareGenerators(b: SceneBuild) {
        val f = b.frame
        b.check()
        f.generators = core.listGenerators()
        val rowSlugs = f.packages.filter { it.why == null && it.family == "instanced" && it.graph.instanceColors }.map { it.slug }.toSet()
        for (d in f.generators) {
            b.check()
            keepPictures(f, d.materialParams)
            f.before.keepGeometry(d.id, core)?.let { g -> MeshPacking.pack(g)?.let { f.before.packed[d.id] = it } }
            for (binding in d.modules) {
                b.check()
                val mesh = f.before.keepDatablock(binding.datablock, core)
                if (mesh != null) {
                    keepPictures(f, mesh.materialParams)
                    for ((part, sub) in moduleDraws(binding.datablock, mesh)) {
                        keepPictures(f, sub.materialParams)
                        val key = CorePulls.key(part.uid, sub.contentHash)
                        if (!f.modulePacked.containsKey(key)) MeshPacking.packModule(sub)?.let { f.modulePacked[key] = it }
                    }
                }
                f.before.keepTransforms(d.id, binding.symbol, core)
                val slugs = if (mesh == null) emptyList() else if (mesh.groups.isEmpty()) listOf(mesh.material) else mesh.groups.map { it.material }
                if (slugs.any { it in rowSlugs }) f.before.keepColors(d.id, binding.symbol, core)
            }
        }
    }

    /** Every datablock node's mesh (bent, else its recipe's), packed where it draws in the built-in layout. */
    private fun prepareParametricNodes(b: SceneBuild) {
        val f = b.frame
        for (r in f.built.materials) r.standard?.maps?.forEach {
            keepAsset(f, it.texture.uri)
            f.pictures.keepEncoded(it.texture.uri, f.assetBytes[it.texture.uri])
        }
        for (n in f.built.datablockNodes) {
            b.check()
            val mesh = f.before.keepDeformed(n.nodeUid, core) ?: f.before.keepDatablock(n.datablockUid, core) ?: continue
            keepPictures(f, mesh.materialParams)
            for (g in mesh.groups) keepPictures(f, g.materialParams)
            packParametric(f, mesh, n)
        }
        b.check()
        f.deformedNodes = core.listDeformedNodes()
        // A bent node is uploaded again once the nodes are (its own buffers, packed once more).
        for (uid in f.deformedNodes) {
            val n = f.built.datablockNodes.firstOrNull { it.nodeUid == uid } ?: continue
            val mesh = f.before.deformedMesh(uid, core) ?: f.before.datablockMesh(n.datablockUid, core) ?: continue
            packParametric(f, mesh, n, again = true)
        }
    }

    /** [mesh] of datablock node [n] packed in the built-in layout, or a file mesh's frames in gltfio's. */
    private fun packParametric(f: BuildFrame, mesh: TrideDatablockMesh, n: TrideParametricNode, again: Boolean = false) {
        // A file mesh is uploaded in gltfio's layout: its tangent frames are made here (once, kept for every upload).
        if (isFileMesh(mesh)) { f.fileFrames.prepare(mesh); return }
        if (!again && f.parametricPacked.containsKey(mesh)) return
        MeshPacking.pack(parametricGeometry(mesh, "parametric:${n.nodeUid}"))?.let { f.parametricPacked.getOrPut(mesh) { ArrayList() } += it }
    }

    /**
     * The environment frame and its maps' bytes: a preset from the library's `tride/ibl/`, a custom map from the
     * `.trd`'s `assets/ibl/` — the light's keyed here, off the main thread.
     */
    private fun prepareEnvironment(b: SceneBuild) {
        val f = b.frame
        b.check()
        val frame = core.environmentFrame() ?: run {
            f.environmentProblems += "environment" to "the runtime hands no environment frame — no environment light, nothing behind the scene"
            return
        }
        f.environment = frame
        fun mapBytes(source: TrideEnvironmentSourceRef, suffix: String): ByteArray? = when (source.kind) {
            "preset" -> b.assets?.read("tride/ibl/${source.name}_$suffix.ktx")
                ?: run { f.environmentProblems += source.name to "environment preset '${source.name}' has no $suffix file in this TrideKit"; null }
            "custom" -> core.assetBytes("assets/ibl/${source.name}_$suffix.ktx")
                ?: run { f.environmentProblems += source.name to "environment '${source.name}' has no $suffix file in the scene"; null }
            else -> { f.environmentProblems += source.name to "environment source '${source.kind}' is no map"; null }
        }
        f.environmentLight = frame.light.source?.takeIf { frame.light.kind == "map" }?.let { mapBytes(it, "ibl") }?.let(KeyedBytes::of)
        f.environmentSky = frame.sky.map?.let { mapBytes(it.source, "skybox") }
    }

    /**
     * The applying steps of [b] in the order the scene was always built: the record's places, lights and cameras,
     * node materials (one package a step) before any mesh wears them, generators and datablock nodes (one a step),
     * visibility, render settings, environment, then the first tick's frame. Every read is the frame's.
     */
    private fun stepsOf(b: SceneBuild): ArrayDeque<BuildStep> {
        val f = b.frame
        val bridge = b.bridge
        val steps = ArrayDeque<BuildStep>()
        steps += BuildStep("record") {
            bridge.onLoadProblem = ::reportLoad
            bridge.onRenderNotice = { subject, message -> report(TrideKitDiagnosticKind.RUNTIME, subject, message) }
            // The numbers are this scene's in this view: from zero, whatever the view counted before it took the scene.
            bridge.frameCounters.reset()
            // The new renderables hold no weights yet: forget the old vectors before this build's frames fill them.
            morphWeights.reset()
            val materialPackage = { name: String -> b.assets?.read("tride/materials/$name.filamat") }
            // The pixelation pass's material comes from the same library assets.
            bridge.materialPackage = materialPackage
            assetBytesCache.clear()
            assetBytesCache.putAll(f.assetBytes)
            bridge.generators = FilamentGenerators(
                shared = bridge.shared,
                scene = bridge.filamentScene,
                materialPackage = materialPackage,
                assetBytes = ::cachedAssetBytes,
                entityForPlace = bridge::entityForPlace,
                onSceneMutated = { bridge.needsRender = true },
                report = ::reportLoad,
                hostPixels = pictures::get,
                // Inside the frame's dispatch: queued like the tick's other problems, delivered after the frame.
                pictureFailed = { input, reason ->
                    core.imageFailed(input, reason)
                    picturesToPrune += input
                    report(TrideKitDiagnosticKind.LOAD, "image.$input", "image input '$input': $reason — the placeholder shows")
                },
                ubershaders = bridge.ubershaders,
            ).also { it.prepared = f.fileFrames; it.preparedPictures = f.pictures }
            loadByRecord(f.built, f.record, bridge)
            f.drawVisibilityProblem?.let { reportLoad("drawVisibility", it) }
        }
        steps += BuildStep("lights and cameras") {
            materializeLights(bridge)
            materializeCameras(bridge)
            bridge.setActiveCamera(authoredCamera)
            materialGraphFamilies.clear()
            sentUniforms.clear()
        }
        // Node materials load before any mesh wears them.
        val refused = ArrayList<TrideMaterialGraphProblem>()
        for (p in f.packages) steps += BuildStep("package ${p.slug} ${p.family}", bytes = p.bytes.bytes.size.toLong()) { loadMaterialGraph(p, bridge, refused) }
        steps += BuildStep("material problems") {
            TrideLog.debug(TAG) { "node materials: ${materialGraphFamilies.size} of ${f.materialSlugs} loaded" }
            for (problem in materialProblemsToTell(f.materialProblems + refused)) reportLoad(problem.slug, problem.message, problem.code)
            generatorHostIndex.clear(); generatorHostUid.clear(); generatorMaterialSlug.clear(); generatorMaterialParams.clear(); generatorPulseLook.clear()
            generatorModules.clear(); registeredModuleMeshes.clear(); moduleParts.clear(); moduleMaterialParams.clear(); moduleMaterialSlug.clear()
            uploadedTrunkEpoch.clear()
            paletteSent.clear()
        }
        for (d in f.generators) {
            var drawn = false
            steps += BuildStep("generator ${d.id}", bytes = f.before.packed[d.id]?.bytes ?: 0L) {
                d.nodeUid?.let { uid -> nodeIdToIndex[uid]?.let { generatorHostIndex[d.id] = it; generatorHostUid[d.id] = uid } }
                d.material?.let { generatorMaterialSlug[d.id] = it }
                d.materialParams?.let { generatorMaterialParams[d.id] = it }
                d.pulse?.let { generatorPulseLook[d.id] = it }
                if (d.modules.isNotEmpty()) generatorModules[d.id] = d.modules
                drawn = uploadTrunk(d.id, bridge, null)
            }
            for (binding in d.modules) {
                val bytes = f.before.transformsBytes(d.id, binding.symbol) + (f.before.datablockMesh(binding.datablock, core)?.let(::meshBytes) ?: 0L)
                steps += BuildStep("module ${d.id} ${binding.symbol}", bytes = bytes) { if (drawn) syncModule(d.id, binding, bridge) }
            }
        }
        val standardForms = f.built.materials.mapNotNull { m -> m.standard?.let { m.slug to it } }.toMap()
        steps += BuildStep("standard materials") {
            if (f.generators.isNotEmpty()) TrideLog.debug(TAG) { "materialized ${f.generators.size} generator mesh(es)" }
            val gen = bridge.generators
            // Every node with a datablock is drawn this way, an imported mesh included; a file mesh wears the
            // record's materials, handed over before the meshes.
            // Their pictures are pushed one a step (below) and decode on Filament's job threads meanwhile: the build
            // waits for them before its first frame ("pictures"), never blocking a share of a frame on them.
            gen?.setStandardMaterials(standardForms, pushPictures = false)
            parametricNodes = f.built.datablockNodes
        }
        for ((slug, form) in standardForms) for (map in form.maps) {
            steps += BuildStep("picture ${map.texture.uri}", bytes = f.assetBytes[map.texture.uri]?.size?.toLong() ?: 0L) {
                bridge.generators?.pushStandardPictureOf(slug, map)
            }
        }
        for (n in f.built.datablockNodes) {
            val mesh = f.before.deformedMesh(n.nodeUid, core) ?: f.before.datablockMesh(n.datablockUid, core)
            steps += BuildStep("node ${n.nodeUid}", bytes = mesh?.let(::meshBytes) ?: 0L) { bridge.generators?.let { uploadParametricNode(n, it) } }
        }
        steps += BuildStep("partial draw") {
            val gen = bridge.generators
            if (gen != null) {
                if (parametricNodes.isNotEmpty()) TrideLog.debug(TAG) { "materialized ${parametricNodes.size} parametric node(s)" }
                // A key asking for what the record does not carry (or a picture this build cannot decode): drawn in part.
                RecordScene.gapsNotice(gen.standardMaterialGaps())?.let(::notePartialDraw)
            }
        }
        // The nodes the runtime bent at load (a parametric one drew bent above).
        for (uid in f.deformedNodes) {
            val bytes = f.before.deformedMesh(uid, core)?.let(::meshBytes) ?: 0L
            steps += BuildStep("bent $uid", bytes = bytes) { refreshDeformed(uid, bridge) }
        }
        steps += BuildStep("visibility, settings") {
            if (f.deformedNodes.isNotEmpty() && bridge.generators != null) TrideLog.debug(TAG) { "materialized ${f.deformedNodes.size} bent node(s)" }
            applyNodeVisibility(bridge)
            // The knobs set since the build started are taken again once it is applied ([builtNow]).
            applyRenderSettings(bridge, fresh = true, settings = f.renderSettings, with = b.knobs)
        }
        steps += BuildStep("environment") {
            for ((subject, message) in f.environmentProblems) reportLoad(subject, message)
            f.environment?.let { frame ->
                bridge.applyEnvironment(frame, EnvironmentMaps(f.environmentLight, f.environmentSky))
                TrideLog.debug(TAG) { "environment: light=${frame.light.kind} map shown=${frame.sky.map != null} transparent=${frame.transparent}" }
            }
        }
        steps += BuildStep(
            "pictures",
            ready = { bridge.generators?.picturesReady() ?: true },
            wait = { bridge.generators?.flushPicturesNow() },
        ) {}
        steps += BuildStep("first tick") {
            if (pendingAdvance.isNotEmpty()) { dispatch(pendingAdvance, bridge); pendingAdvance = ArrayList() }
            // The first frame: whatever the first tick moved, environment and settings included. Its signals wait.
            this.bridge = bridge
            beginFirstTick(b)
            // Its changes as a frame's, a step each, made now that the scene's tables are built (the tick's reads).
            val routed = f.routed
            if (f.tick != null && routed != null) {
                for (step in dispatchSteps(routed, bridge, false).asReversed()) b.steps?.addFirst(step.on(f.first))
            }
        }
        steps += BuildStep("first tick's palettes") {
            endFirstTick(f, bridge)
            bridge.needsRender = true
            TrideLog.debug(TAG) { "attached: nodes=${nodeIdToIndex.size} lights=${f.record.lights.size} cameras=${f.record.cameras.size} activeCamera=${authoredCamera ?: "-"}" }
        }
        return steps
    }

    /** The bytes a runtime mesh hands Filament, about (its streams and indices, its parts'). */
    private fun meshBytes(m: TrideDatablockMesh): Long =
        (m.positions.size + m.normals.size + m.uvs.size + m.colors.size + m.tangents.size + m.indices.size).toLong() +
            m.parts.sumOf { (it.positions.size + it.normals.size + it.uvs.size + it.colors.size + it.indices.size).toLong() }

    /** One node material's package on the bridge (or this device's refusal), with its current uniforms. */
    private fun loadMaterialGraph(p: BuildFrame.Package, bridge: FilamentSceneBridge, refused: MutableList<TrideMaterialGraphProblem>) {
        val gen = bridge.generators ?: return
        if (p.why != null) {
            TrideLog.warning(TAG) { "node material '${p.slug}' (${p.family}) refused: ${p.why}" }
            refused += hostRefused(p.slug, p.family); return
        }
        if (!gen.registerMaterialGraph(p.slug, p.family, p.bytes, p.graph)) { refused += hostRefused(p.slug, p.family); return }
        materialGraphFamilies.getOrPut(p.slug) { ArrayList() } += p.family
        pushMaterialGraphValues(p.slug, p.family, gen)
    }

    /** The first tick of the build, as a view's frame: its signals held, its problems queued (its changes are steps). */
    private fun beginFirstTick(b: SceneBuild) {
        val f = b.frame
        if (b.takeSignals()) heldSignals += f.signals
        val result = f.tick ?: run {
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", f.tickFailure?.let { it.message ?: it.toString() } ?: "no tick result")
            return
        }
        trace("tick", result.mutations); trace("palettes", result.bonePalettes)
        publishDiagnostics(result.diagnostics)
    }

    /** After the first tick's changes: the skins' palettes, the pictures kept, the problems delivered. */
    private fun endFirstTick(f: BuildFrame, bridge: FilamentSceneBridge) {
        val result = f.tick ?: return
        if (f.routed != null) bridge.needsRender = true
        applyBonePalettes(result.bonePalettes, bridge)
        prunePictures()
        deliverSignals()
    }

    /**
     * One display frame's share of the build: steps applied while the next one, as long as foreseen
     * ([SceneBuild.foresee]), still fits in [budgetNs] of the main thread (one at least; a step is never cut, so one
     * longer than the budget overruns it by itself); `true` while a build is still in progress after it.
     * Nothing is applied before the frame is prepared.
     */
    internal fun stepBuild(bridge: FilamentSceneBridge, budgetNs: Long): Boolean {
        // Only the view the scene is built into applies it (a scene moved to another view builds there).
        val b = build?.takeIf { it.bridge === bridge } ?: return false
        lastViewStepNs = System.nanoTime()
        lastBudgetNs = budgetNs
        if (!b.isPrepared) return true
        val start = System.nanoTime()
        runSteps(b, start) { next -> System.nanoTime() - start + b.foresee(next) <= budgetNs }
        return build != null
    }

    /**
     * The build in progress, finished now: its frame waited for, every step applied — before a synchronous step
     * ([tickOnce], [advance], [reset]), and the synchronous path ([attach]).
     */
    internal fun finishBuild() {
        val b = build ?: return
        val start = System.nanoTime()
        // Not started yet (other builds ahead of it on the build thread): prepared here, never waiting for theirs;
        // started: its own runtime call in progress, then the rest of its frame.
        if (b.start()) prepare(b) else b.awaitPrepared()
        b.syncWaitNs += System.nanoTime() - start
        runSteps(b, System.nanoTime(), blocking = true) { true }
    }

    /** Steps of [b] while [more] — one main-thread call from [startNs]; the build applied, or failed, at its end. */
    private fun runSteps(b: SceneBuild, startNs: Long, blocking: Boolean = false, more: (next: BuildStep) -> Boolean) {
        if (b.isCancelled) return
        val steps = b.steps ?: run {
            b.frame.failure?.let { failBuild(b, it); return }
            b.listener?.applying(b.frame.transparent)
            stepsOf(b).also { b.steps = it }
        }
        buildPacked = b.frame.modulePacked
        buildMeshPacked = b.frame.parametricPacked
        val gen = b.bridge.generators
        gen?.prepared = b.frame.fileFrames
        gen?.preparedPictures = b.frame.pictures
        try {
            do {
                val next = steps.firstOrNull() ?: break
                // Not ready (work on Filament's threads): asked again on the next share, waited for when blocking.
                if (next.ready?.invoke() == false) { if (blocking) next.wait() else break }
                val step = steps.removeFirstOrNull() ?: break
                b.stepCount++
                pulls = step.pulls ?: b.frame.before
                val t = System.nanoTime()
                try {
                    step.run()
                    b.stepTook(step, System.nanoTime() - t)
                } catch (e: Exception) {
                    // A step the bridge refused: the scene is not shown (the view lets go of the bridge).
                    failBuild(b, e)
                    return
                } finally {
                    pulls = null
                }
            } while (build === b && steps.firstOrNull()?.let(more) == true)
        } finally {
            buildPacked = null
            buildMeshPacked = null
            // The record step makes the generators: whatever the steps left, no frames outlive the build.
            gen?.prepared = null
            gen?.preparedPictures = null
            b.bridge.generators?.prepared = null
            b.bridge.generators?.preparedPictures = null
            b.mainCall(System.nanoTime() - startNs)
        }
        if (steps.isEmpty() && build === b) builtNow(b)
    }

    private fun builtNow(b: SceneBuild) {
        build = null
        b.appliedAt = System.nanoTime()
        buildReport = b.report() + mapOf(
            // What the build left to the main thread that its own thread makes: 0 = every mesh and frame was ready.
            "meshesPackedOnMain" to (b.bridge.generators?.meshesPackedHere ?: 0).toDouble(),
            "framesMadeOnMain" to (b.bridge.generators?.framesMadeHere ?: 0).toDouble(),
            "picturesReadOnMain" to (b.bridge.generators?.picturesReadHere ?: 0).toDouble(),
        )
        buildLongestStep = b.longestStep
        TrideLog.debug(TAG) { "built: $buildReport, longest step '${b.longestStep}'" }
        mainQueue.removeCallbacks(pump)
        // Knobs set after the settings step: the same view takes them now.
        if (knobs != knobsShown) applyRenderSettings(b.bridge, fresh = false)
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
        // The scene is not shown; its state, bindings and signals stay usable.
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
        mainQueue.removeCallbacks(pump)
        if (bridge === b.bridge) bridge = null
        // Applied in part: the view lets go of the bridge (its Filament objects) and shows nothing of it.
        if (b.steps != null) b.listener?.cancelled()
        // The calls held for it reach the runtime once the build thread let go of the scene (a serial queue: after
        // it), and the signals of a first tick it ran wait for the next step — never lost with the build.
        if (b.isPrepared) keepSignalsOf(b)
        SceneBuildQueue.after {
            mainQueue.post {
                if (closed) return@post
                keepSignalsOf(b)
                if (build == null) releaseHeldCalls()
            }
        }
    }

    /** The first tick a cancelled build ran: its signals held for the next step, its problems said (once). */
    private fun keepSignalsOf(b: SceneBuild) {
        if (!b.takeSignals()) return
        heldSignals += b.frame.signals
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

    /** The engine's own material version (its built-in package's), once per process. */
    private fun engineMaterialVersion(assets: KitAssets?): UInt? {
        engineVersion?.let { return it }
        return assets?.read("tride/materials/tride-generated.filamat")?.let { materialPackageInfo(it) }?.version?.also { engineVersion = it }
    }

    /**
     * The scene built from the core's [record] — one place per node row ([RecordScene]); a row's number is its node
     * index. The core says each node's visibility to the renderer.
     * A `requires` Android does not draw is said once (`partialDraw`).
     */
    private fun loadByRecord(built: RecordScene, record: TrideSceneRecord, bridge: FilamentSceneBridge) {
        lastBonePalettes.clear()
        partialDrawNotice = null
        bridge.loadPlaces(built.places)
        nodeIdToIndex.clear(); baselines.clear(); drawVisible.clear()
        for ((row, uid) in built.uidAt.withIndex()) {
            nodeIdToIndex[uid] = row
            val place = built.places[row]
            baselines[uid] = Baseline(place.translation, place.rotation, place.scale)
            drawVisible[row] = built.visibleAt[row]
        }
        recordScene = built
        for (notice in built.notices) reportLoad("record", notice)
        RecordScene.requiresNotice(record.requires)?.let(::notePartialDraw)
    }

    public fun nodeWorlds(): Map<String, FloatArray> {
        checkOpenOnMain()
        val b = bridge ?: return emptyMap()
        val out = java.util.TreeMap<String, FloatArray>()
        for ((id, index) in nodeIdToIndex) b.worldTransform(index)?.let { out[id] = it }
        return out
    }

    /** The last bone palette the core handed per mesh row and part (`BonePaletteCheck.key`). */
    private val lastBonePalettes = HashMap<Long, TrideBonePalette>()

    /**
     * The core's bone palettes of a tick: each on the skin renderable of its mesh's row and part, the part's
     * box beside — the generators keep it for a renderable built later.
     */
    private fun applyBonePalettes(palettes: List<TrideBonePalette>, bridge: FilamentSceneBridge) {
        if (recordScene == null || palettes.isEmpty()) return
        val gen = bridge.generators ?: return
        for (p in palettes) {
            lastBonePalettes[BonePaletteCheck.key(p.mesh.toInt(), p.part.toInt())] = p
            val bounds = p.bounds?.takeIf { it.min.size == 3 && it.max.size == 3 }?.let { (it.min + it.max).toFloatArray() }
            gen.setBonePalette(p.mesh.toInt(), p.part.toInt(), p.bones, bounds)
        }
        bridge.needsRender = true
    }

    public fun bonePaletteCheck(): BonePaletteCheck.Result? {
        checkOpenOnMain()
        val b = bridge ?: return null
        val built = recordScene ?: return null
        // A skin cut into parts: each part's palette names its own joints (the decoder's cut).
        val partJoints = HashMap<Long, List<Int>>()
        for (node in built.datablockNodes) {
            if (built.skinOf[node.nodeUid] == null) continue
            val row = built.rowOf[node.nodeUid] ?: continue
            val mesh = core.datablockMesh(node.datablockUid) ?: continue
            for (part in mesh.skinParts + mesh.parts.flatMap { it.skinParts }) {
                partJoints[BonePaletteCheck.key(row, part.part.toInt())] = part.joints.map { it.toInt() }
            }
        }
        return BonePaletteCheck.measure(lastBonePalettes.values, built.skins, partJoints) { b.worldTransform(it) }
    }

    /** Each light of the record on its node's place, its values the core's */
    private fun materializeLights(bridge: FilamentSceneBridge) {
        val built = recordScene ?: return
        bridge.addLights(built.lights.map { (l, row) ->
            LightSpec(
                id = l.id, type = l.lightType,
                color = doubleArrayOf(l.color.getOrElse(0) { 1.0 }, l.color.getOrElse(1) { 1.0 }, l.color.getOrElse(2) { 1.0 }),
                intensity = l.intensity, range = l.range, innerConeAngle = l.innerConeAngle, outerConeAngle = l.outerConeAngle,
                castShadows = l.castShadows, place = row,
            )
        })
    }

    /** Each camera of the record following its node's place, its lens the core's */
    private fun materializeCameras(bridge: FilamentSceneBridge) {
        val built = recordScene ?: return
        bridge.addCameras(built.cameras.map { (c, row) ->
            CameraSpec(
                id = c.id, perspective = c.kind != "orthographic", yfov = c.yfov, xmag = c.xmag, ymag = c.ymag,
                znear = c.znear, zfar = c.zfar, focusDistance = c.focusDistance, aperture = c.aperture,
                place = row, focusTargetPlace = c.focusTarget?.toInt(),
            )
        })
    }

    // ---------------------------------------------------------------------------------------------
    // Generators, parametric nodes, node materials — pulled from the runtime, drawn by FilamentGenerators
    // ---------------------------------------------------------------------------------------------

    /** The runtime's uniforms of `slug` on `family` at the scene's current values that moved since the last push, to every instance. */
    private fun pushMaterialGraphValues(slug: String, family: String, gen: FilamentGenerators) {
        val moved = sentUniforms.changes(slug, family, coreGraphValues(slug, family))
        if (moved.isNotEmpty()) gen.updateMaterialGraph(slug, family, moved)
    }

    /**
     * Node `uid` was bent anew, or left every deformer's reach: its datablock's node draws its bent mesh, else its
     * recipe's. Every mesh of the scene record is a datablock's, so a bent node without one draws nothing.
     */
    private fun refreshDeformed(uid: String, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        val node = parametricNodes.firstOrNull { it.nodeUid == uid } ?: run {
            warnOnce(TrideKitDiagnosticKind.LOAD, uid, "bent node $uid draws no datablock of the scene record — not drawn"); return
        }
        uploadParametricNode(node, gen)
    }

    /**
     * Datablock `uid` was rebuilt at its effective recipe — its nodes draw the new mesh, and a module
     * mesh registered under it (clones, L-system modules) is registered again (the bridge moves its
     * batches to the new buffers).
     */
    private fun refreshParametric(uid: String, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        for (n in parametricNodes) if (n.datablockUid == uid) uploadParametricNode(n, gen)
        val before = moduleParts[uid] ?: return
        val mesh = coreDatablock(uid) ?: return
        val parts = registerModuleMesh(uid, mesh, gen)
        if (parts == null) { warnOnce(TrideKitDiagnosticKind.LOAD, "$uid", "bridge rejected the rebuilt module mesh $uid"); return }
        // A group that went (a fillet switched off): its batches hide.
        val kept = parts.map { it.uid }.toSet()
        for (gone in before) {
            if (gone.uid in kept) continue
            for ((id, modules) in generatorModules) for (binding in modules) {
                if (binding.datablock == uid) gen.syncModuleInstances(id, binding.symbol + gone.suffix, gone.uid, ByteArray(0), null, null, PaletteLook(null, null))
            }
        }
    }

    /** One draw of a module mesh ([moduleParts]): `suffix` joins the batch's symbol, `uid` is the mesh's key. */
    private class ModulePart(val suffix: String, val uid: String)

    /**
     * A module mesh's draws: the mesh itself without draw groups, else one sub-mesh per group (the whole vertex
     * streams, the group's slice of the indices, content key `<hash>#<i>`, the group's look). Pure: the build thread
     * packs each.
     */
    private fun moduleDraws(uid: String, mesh: TrideDatablockMesh): List<Pair<ModulePart, TrideDatablockMesh>> {
        if (mesh.groups.isEmpty()) return listOf(ModulePart("", uid) to mesh)
        return mesh.groups.mapIndexed { i, group ->
            val start = group.indexStart.toInt() * 4
            ModulePart("#$i", "$uid#$i") to mesh.copy(
                material = group.material,
                materialParams = group.materialParams ?: mesh.materialParams,
                indices = mesh.indices.copyOfRange(start, start + group.indexCount.toInt() * 4),
                contentHash = "${mesh.contentHash}#$i",
                groups = emptyList(),
            )
        }
    }

    /**
     * Register a module mesh with the bridge ([moduleDraws]: whole, or per draw group) and cache each part's look —
     * with the streams a build packed ([buildPacked]) while one applies. `null` when the bridge rejects one.
     */
    private fun registerModuleMesh(uid: String, mesh: TrideDatablockMesh, gen: FilamentGenerators): List<ModulePart>? {
        val parts = ArrayList<ModulePart>()
        for ((part, sub) in moduleDraws(uid, mesh)) {
            if (!gen.registerModuleMesh(part.uid, sub, buildPacked?.get(CorePulls.key(part.uid, sub.contentHash)))) return null
            registeredModuleMeshes[part.uid] = sub.contentHash
            moduleMaterialParams[part.uid] = sub.materialParams
            sub.material?.let { moduleMaterialSlug[part.uid] = it } ?: moduleMaterialSlug.remove(part.uid)
            parts += part
        }
        moduleParts[uid] = parts
        return parts
    }

    private fun uploadParametricNode(n: TrideParametricNode, gen: FilamentGenerators) {
        val parent = nodeIdToIndex[n.nodeUid] ?: run {
            warnOnce(TrideKitDiagnosticKind.LOAD, "${n.nodeUid}", "parametric node ${n.nodeUid} is no place of the scene — not drawn"); return
        }
        // A node a deformer reaches draws its bent mesh, else its recipe's.
        val mesh = coreDeformed(n.nodeUid) ?: coreDatablock(n.datablockUid) ?: run {
            warnOnce(TrideKitDiagnosticKind.LOAD, "${n.datablockUid}", "parametric node ${n.nodeUid}: datablock ${n.datablockUid} could not be built — not drawn"); return
        }
        val id = "parametric:${n.nodeUid}"
        // The streams a build packed for this very mesh (once: each upload hands Filament buffers of its own).
        if (!upload(mesh, id, parent, n.nodeUid, gen, buildMeshPacked?.get(mesh)?.removeFirstOrNull())) {
            reportLoad(id, "parametric mesh '$id' could not be drawn")
        }
    }

    /**
     * One runtime mesh drawn as generated mesh `id` under node `parent`, in the mesh's look — or, a file mesh
     * ([isFileMesh]), as gltfio draws its primitives.
     */
    private fun upload(mesh: TrideDatablockMesh, id: String, parent: Int, objectUid: String, gen: FilamentGenerators, packed: PackedStreams? = null): Boolean {
        val geometry = parametricGeometry(mesh, id)
        val fileMesh = if (isFileMesh(mesh)) mesh else null
        // A mesh with targets starts at the weights the stream last set for its row, else the node's at rest.
        val weights = if (fileMesh != null && fileMesh.morphTargets.isNotEmpty()) {
            morphWeights.held(parent) ?: recordScene?.restWeights?.get(objectUid)?.let { w -> FloatArray(w.size) { w[it].toFloat() } }
        } else null
        // A node with a skin: its joints (at most Filament's 256) bend the mesh as a whole skin; a skin cut into parts
        // names its own (`skinParts`). The palettes come per tick.
        val skinBones = if (fileMesh != null) recordScene?.let { r -> r.skinOf[objectUid]?.let { min(r.skins[it].joints.size, 256) } } ?: 0 else 0
        val host = GeneratorHost(parent, mesh.material, mesh.materialParams, null, objectUid, materialObjectSeed(objectUid).toFloat(), fileMesh, weights, skinBones)
        return gen.upsertGeneratedMesh(id, geometry, host, packed)
    }

    /** A runtime mesh as the generated mesh [id] — a multi-material import keeps a draw group per primitive, each in its look. */
    private fun parametricGeometry(mesh: TrideDatablockMesh, id: String) =
        TrideGeneratedGeometry(id, 0uL, "triangles", mesh.positions, mesh.normals, mesh.uvs, ByteArray(0), mesh.colors, mesh.indices, mesh.groups, mesh.tangents)

    /**
     * A file mesh names what its primitives carry in the file — on the mesh without groups, else on every group, and
     * on every part; a mesh of parts alone, on its parts. A mesh the core built names nothing.
     */
    private fun isFileMesh(mesh: TrideDatablockMesh): Boolean {
        if (!mesh.parts.all { it.attributes != null }) return false
        if (mesh.positions.isEmpty() && mesh.attributes == null) return mesh.parts.isNotEmpty()
        return mesh.attributes != null && mesh.groups.all { it.attributes != null }
    }

    private fun hostFor(id: String): GeneratorHost {
        val uid = generatorHostUid[id]
        return GeneratorHost(generatorHostIndex[id], generatorMaterialSlug[id], generatorMaterialParams[id], generatorPulseLook[id],
            uid, uid?.let { materialObjectSeed(it).toFloat() } ?: 0f)
    }

    /**
     * Pull the trunk buffers of `id` and upload them (create or update in place), then its modules. A
     * `trunkEpoch` the uploaded trunk already came from skips the trunk: only the instances moved.
     */
    private fun uploadGeneratedMesh(id: String, bridge: FilamentSceneBridge, trunkEpoch: Long? = null) {
        if (uploadTrunk(id, bridge, trunkEpoch)) syncModuleInstances(id, bridge)
    }

    /**
     * The trunk of [id] (not when [trunkEpoch] is the one on screen); `false` = no bridge or no geometry: its modules
     * are not synced either.
     */
    private fun uploadTrunk(id: String, bridge: FilamentSceneBridge, trunkEpoch: Long?): Boolean {
        val gen = bridge.generators ?: return false
        if (trunkEpoch != null && uploadedTrunkEpoch[id] == trunkEpoch) return true
        val geometry = coreGeometry(id) ?: run { reportLoad(id, "generator '$id' has no geometry (its evaluation failed?)"); return false }
        // The streams the preparation thread packed: only the upload is left here.
        if (gen.upsertGeneratedMesh(id, geometry, hostFor(id), pulls?.packed?.get(id))) {
            if (trunkEpoch != null) uploadedTrunkEpoch[id] = trunkEpoch else uploadedTrunkEpoch.remove(id)
        } else {
            reportLoad(id, "generated mesh '$id' could not be drawn")
            uploadedTrunkEpoch.remove(id)
        }
        return true
    }

    private fun syncModuleInstances(id: String, bridge: FilamentSceneBridge) {
        for (binding in generatorModules[id] ?: return) syncModule(id, binding, bridge)
    }

    /** One module binding of generator [id]: its mesh registered once, its instances (and rows) synced. */
    private fun syncModule(id: String, binding: TrideModuleBindingDescriptor, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        if (moduleParts[binding.datablock] == null) {
            val mesh = coreDatablock(binding.datablock) ?: run {
                warnOnce(TrideKitDiagnosticKind.LOAD, "$id:${binding.symbol}", "generator '$id' module '${binding.symbol}': datablock ${binding.datablock} could not be decoded — not rendered"); return
            }
            if (registerModuleMesh(binding.datablock, mesh, gen) == null) { warnOnce(TrideKitDiagnosticKind.LOAD, "${binding.datablock}", "bridge rejected module mesh ${binding.datablock}"); return }
        }
        val transforms = coreTransforms(id, binding.symbol)
        // One batch per draw part over the same transforms and rows ([moduleParts]).
        for (part in moduleParts[binding.datablock].orEmpty()) {
            val slug = moduleMaterialSlug[part.uid]
            // The instance rows travel with the transforms, pulled only where the material samples them.
            val colors = if (gen.samplesInstanceColors(slug)) coreColors(id, binding.symbol) else null
            gen.syncModuleInstances(id, binding.symbol + part.suffix, part.uid, transforms, colors, generatorHostIndex[id],
                PaletteLook(slug, moduleMaterialParams[part.uid]))
        }
    }

    /** A generator's trunk, then each module binding, as steps (a build's; a frame runs them in a row). */
    private fun generatorSteps(id: String, bridge: FilamentSceneBridge, trunkEpoch: Long?): List<BuildStep> {
        var drawn = false
        val steps = arrayListOf(BuildStep("trunk $id") { drawn = uploadTrunk(id, bridge, trunkEpoch) })
        for (binding in generatorModules[id].orEmpty()) steps += BuildStep("module $id ${binding.symbol}") { if (drawn) syncModule(id, binding, bridge) }
        return steps
    }

    private fun uploadGeneratorFlow(id: String, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        if (generatorPulseLook[id] == null) return
        val table = coreFlow(id)
        if (!gen.setGeneratedMeshFlow(id, table) && table != null) warnOnce(TrideKitDiagnosticKind.LOAD, "$id", "bridge rejected the pulse table of '$id' (trunk not pulsed?)")
    }

    /**
     * A palette look was written — pull it as the scene draws it now and recolour every built-in instance.
     * [lookWritten] = the tick wrote a leaf other than a node-graph input ([isGraphLeaf]): without it the look
     * cannot have moved and is not pulled, unless the slug was never recoloured yet.
     */
    private fun recolourPalette(slug: String, lookWritten: Boolean, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        // A node material's uniforms come from the runtime's table.
        materialGraphFamilies[slug]?.forEach { pushMaterialGraphValues(slug, it, gen) }
        if (!lookWritten && slug in paletteSent) return
        val params = coreParams(slug) ?: run { warnOnce(TrideKitDiagnosticKind.LOAD, "$slug", "palette material '$slug' is animated but not in the scene — write ignored"); return }
        if (paletteSent[slug] == params) return
        paletteSent[slug] = params
        for ((id, material) in generatorMaterialSlug) if (material == slug) generatorMaterialParams[id] = params
        for ((datablock, material) in moduleMaterialSlug) if (material == slug) moduleMaterialParams[datablock] = params
        for ((id, look) in generatorPulseLook) if (look.material == slug) generatorPulseLook[id] = TridePulseLook(slug, params)
        gen.updatePaletteMaterial(slug, params)
    }

    /**
     * The app's pictures the photo slots of [slugs] (`null` = every slug with slots) show now, from the
     * runtime's groups (the host contract): the tick laid or took one off.
     */
    private fun refreshPhotoSlots(slugs: Set<String>?, bridge: FilamentSceneBridge) {
        val gen = bridge.generators ?: return
        val withSlots = gen.photoSlotSlugs()
        if (withSlots.isEmpty()) return
        for (slug in slugs?.filter { it in withSlots } ?: withSlots) {
            for (family in materialGraphFamilies[slug].orEmpty()) {
                val groups = coreGraph(slug, family)?.groups ?: continue
                // A slot that moved may leave a picture nothing binds: its input is pruned after the tick.
                if (gen.refreshPictures(slug, family, groups)) groups.mapNotNullTo(picturesToPrune) { it.hostImage }
            }
        }
    }

    /** Every node's visibility: each row the core's value (the bridge stops at the rows under it). */
    private fun applyNodeVisibility(bridge: FilamentSceneBridge) {
        for ((row, visible) in drawVisible) bridge.setNodeVisible(row, visible)
    }

    /**
     * The scene's render settings with the host's knobs, as the runtime lays them. [fresh] = a new view: it
     * starts from the authored leaves (a full frame brings the live ones back); otherwise the same view takes
     * the settings again and keeps what the frames wrote over them. `null` (a scene without settings, no knob):
     * the view draws as a new view does — one that took knobbed settings goes back to the options it was made
     * with (`restoreInitialRenderSettings`); the schema's defaults are not what a new view draws.
     */
    private fun applyRenderSettings(
        bridge: FilamentSceneBridge,
        fresh: Boolean,
        settings: TrideRenderSettings? = core.renderSettingsWith(knobs ?: TrideRenderOverrides()),
        with: TrideRenderOverrides? = knobs,
    ) {
        knobsShown = with?.copy()
        if (fresh) {
            liveRender = LiveRenderLeaves(settings?.fog?.let { doubleArrayOf(it.colorR.toDouble(), it.colorG.toDouble(), it.colorB.toDouble()) } ?: doubleArrayOf(0.0, 0.0, 0.0))
        }
        if (settings == null) {
            if (bridge.renderSettingsShown != null) bridge.restoreInitialRenderSettings()
            TrideLog.debug(TAG) { "renderSettings: not authored — Filament defaults" }
            return
        }
        bridge.applyRenderSettings(settings)
        // Dynamic resolution the host turned on needs Filament's frame times: said once if none come.
        if (with?.dynamicResolution?.enabled == true && settings.dynamicResolution.enabled) bridge.watchFrameTime()
    }

    /** The knobs the bridge's settings were laid with last. */
    private var knobsShown: TrideRenderOverrides? = null

    /**
     * The frame has alpha (static for the scene) — the view makes its surface translucent for it
     * before the scene is attached; `false` when the runtime hands no frame.
     */
    internal fun drawsTransparent(): Boolean = core.environmentFrame()?.transparent ?: false

    // ---------------------------------------------------------------------------------------------
    // Tick → frame → Filament
    // ---------------------------------------------------------------------------------------------

    /**
     * One tick shown as a frame; [complete] = the runtime hands out the whole frame (after its reset); [holdSignals] =
     * the tick's events and state changes wait for the next step ([heldSignals]); [countsTick] = a tick of the loop on
     * the main thread, counted in the view's frame statistics.
     */
    private fun tickAndDispatch(dtMs: Float, complete: Boolean = false, holdSignals: Boolean = false, countsTick: Boolean = false) {
        tickCount++
        // What each input sounds now — the tick reads it.
        audio.hear()
        // The camera the view draws through, before the tick: tagged objects turn toward it this frame.
        pushViewport(onlyIfMoved = true)
        val start = System.nanoTime()
        val result = try { core.tick(dtMs) } catch (e: Exception) {
            if (countsTick) bridge?.frameCounters?.ticked(System.nanoTime() - start)
            if (holdSignals) heldSignals += coreSignals.drain() else takeStepSignals(coreSignals.drain())
            reportNow(TrideKitDiagnosticKind.RUNTIME, "tick", e.message ?: e.toString()); return
        }
        if (countsTick) bridge?.frameCounters?.ticked(System.nanoTime() - start)
        // The listeners fired during the tick: this frame's signals, ahead of its problems.
        if (holdSignals) heldSignals += coreSignals.drain() else takeStepSignals(coreSignals.drain())
        trace("tick", result.mutations); trace("palettes", result.bonePalettes)
        publishDiagnostics(result.diagnostics)
        val b = bridge
        if (b != null && (result.mutations.isNotEmpty() || complete)) {
            dispatch(result.mutations, b, complete)
            b.needsRender = true
        }
        // The skins' palettes this tick moved, after the poses they were made from.
        if (b != null) applyBonePalettes(result.bonePalettes, b)
        prunePictures()
        policy.frameApplied()
        deliverSignals()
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
                preparation.unfinished++
                bridge?.frameCounters?.stepLate()
                carriedMs += dtMs
                return
            }
            inFlight = null
            apply(frame)
        }
        // A handler of the frame just shown may have paused the scene: no tick after its pause.
        if (closed || (whilePlaying && !isPlaying)) return
        val step = min(dtMs + carriedMs, 2 * maxStepMs)
        carriedMs = 0f
        // The adaptive-load feed is this tick's input: before the seal.
        policy.beforeTick(step, bridge?.frameCounters)
        submit(step)
    }

    /**
     * Queue a tick: what every sound sounds like and the view's camera go to the runtime's inbox, the seal closes
     * this tick's inputs (whatever is written after it lands in the next tick), the preparation thread ticks,
     * routes and reads what the dispatch will need.
     */
    private fun submit(dtMs: Float) {
        tickCount++
        audio.hear()
        pushViewport(onlyIfMoved = true)
        try {
            core.sealInputs()
        } catch (e: Exception) { reportNow(TrideKitDiagnosticKind.RUNTIME, "sealInputs", e.message ?: e.toString()) }
        val frame = PreparedFrame(dtMs)
        val b = bridge
        val plan = b?.let(::pullPlan)
        val route: ((List<TrideMutation>) -> RoutedMutations)? = if (b != null) ::route else null
        val runtime = core
        val signals = coreSignals
        inFlight = frame
        ScenePreparation.post { frame.prepare(runtime, signals, plan, route) }
    }

    /**
     * A frame the preparation thread finished, onto the bridge — the runtime is idle meanwhile (nothing is queued
     * until this returns). Its signals reach the handlers after its changes reached the bridge.
     */
    private fun apply(frame: PreparedFrame) {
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
        trace("tick", result.mutations); trace("palettes", result.bonePalettes)
        frame.failure?.let { report(TrideKitDiagnosticKind.RUNTIME, "prepare", "the frame's reads failed off the main thread: ${it.message ?: it}") }
        publishDiagnostics(result.diagnostics)
        val b = bridge
        if (b != null && result.mutations.isNotEmpty()) {
            pulls = frame.pulls
            try {
                dispatchRouted(frame.routed ?: route(result.mutations), b, false)
            } finally {
                pulls = null
            }
            b.needsRender = true
        }
        if (b != null) applyBonePalettes(result.bonePalettes, b)
        preparation.misses += frame.pulls.misses
        prunePictures()
        preparation.applyNs += System.nanoTime() - start
        policy.frameApplied()
        deliverSignals()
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

    /** One frame of the view with [dtMs], as the view's loop makes it, playing or not (tests). */
    internal fun wakeOnce(dtMs: Float, maxStepMs: Float = MAX_DT_MS) { checkOpenOnMain(); if (build == null) wake(dtMs, maxStepMs, whilePlaying = false) }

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
            "unfinished" to preparation.unfinished.toDouble(), "misses" to preparation.misses.toDouble(),
            "queueTickMs" to ms(preparation.tickNs), "queuePullMs" to ms(preparation.pullNs),
            "applyMs" to ms(preparation.applyNs), "settleWaitMs" to ms(preparation.settleWaitNs),
        )
    }

    /** The tick's changes decoded and routed (pure: any thread — the node tables it reads change only at an attach). */
    private fun route(mutations: List<TrideMutation>): RoutedMutations =
        routeMutations(mutations.map { PointerMutation(it.pointer, decode(it)) }, resolver)

    private fun decode(m: TrideMutation): Any? {
        val v = TypedValues.decode(m)
        if (v !is TypedValues.RawJson) return v
        return try {
            val raw = v.raw.trim()
            when {
                raw.startsWith("[") -> {
                    val arr = JSONArray(raw)
                    if ((0 until arr.length()).all { arr.opt(it) is Number }) DoubleArray(arr.length()) { arr.getDouble(it) } else raw
                }
                raw == "true" -> true
                raw == "false" -> false
                raw.startsWith("\"") -> JSONArray("[$raw]").getString(0)
                else -> raw.toDoubleOrNull() ?: raw
            }
        } catch (e: Exception) { v.raw }
    }

    private class LightAcc {
        var color: DoubleArray? = null; var intensity: Double? = null; var range: Double? = null
        var inner: Double? = null; var outer: Double? = null
    }
    private class Lens { var yfov: Double? = null; var znear: Double? = null; var zfar: Double? = null; var focus: Double? = null; var aperture: Double? = null }

    private fun dispatch(mutations: List<TrideMutation>, bridge: FilamentSceneBridge, complete: Boolean = false) =
        dispatchRouted(route(mutations), bridge, complete)

    private fun dispatchRouted(routed: RoutedMutations, bridge: FilamentSceneBridge, complete: Boolean) {
        for (step in dispatchSteps(routed, bridge, complete)) step.run()
    }

    /**
     * A tick's changes onto the bridge as steps, in order: nodes, then lights / cameras / environment / settings, each
     * announced trunk, the pulse tables, each rebuilt datablock and bent node, then the looks. A frame runs them in a
     * row; a build spreads its first tick's over display frames.
     */
    private fun dispatchSteps(routed: RoutedMutations, bridge: FilamentSceneBridge, complete: Boolean): List<BuildStep> {
        val steps = ArrayList<BuildStep>()
        steps += BuildStep("nodes") {
            for (p in routed.problems) warnOnce(TrideKitDiagnosticKind.POINTER, "${p.pointer}", "${p.pointer}: ${p.message} [${p.code}]")
        }
        // Nodes through the pointer grammar into the persistent accumulator, a portion of the writes a step (a scene's
        // whole first frame poses every node): each portion's moved nodes reach the bridge with it, a node a later
        // portion moves again is set again — the last setting is the frame's, as all at once.
        for (from in routed.node.indices step NODE_WRITES_PER_STEP) {
            val portion = routed.node.subList(from, minOf(from + NODE_WRITES_PER_STEP, routed.node.size))
            steps += BuildStep("nodes $from") { poseNodes(portion, bridge) }
        }
        steps += BuildStep("node visibility and weights") {
            for (w in routed.drawVisible) {
                val row = nodeIdToIndex[w.uid]
                if (row == null) {
                    warnOnce(TrideKitDiagnosticKind.POINTER, "/node/${w.uid}/drawVisible", "/node/${w.uid}/drawVisible: no node of the scene")
                    continue
                }
                if (drawVisible[row] == w.visible) continue
                drawVisible[row] = w.visible
                bridge.setNodeVisible(row, w.visible)
            }
            for ((gltfIndex, lanes) in accumulator.morphWeights) {
                val count = bridge.morphTargetCount(gltfIndex)
                if (count <= 0) { warnOnce(TrideKitDiagnosticKind.POINTER, "$gltfIndex", "node $gltfIndex has no morph targets — its weights are ignored"); continue }
                // A node's vector starts at its row's weights at rest: lanes nothing writes keep what the mesh was uploaded with.
                val rest = recordScene?.let { r -> r.uidAt.getOrNull(gltfIndex)?.let(r.restWeights::get) }
                val fold = morphWeights.fold(gltfIndex, count, rest, lanes)
                for (lane in fold.rejected) warnOnce(TrideKitDiagnosticKind.POINTER, "$gltfIndex/$lane", "node $gltfIndex has no morph target $lane")
                bridge.setMorphWeights(gltfIndex, fold.vector)
            }
            accumulator.morphWeights.clear()
        }
        steps += BuildStep("lights, cameras, environment, settings") {
            dispatchViewState(routed, bridge, complete)
            for (mm in routed.material) {
                if (mm.materialSlug == null) warnOnce(TrideKitDiagnosticKind.POINTER, "material-index", "/materials/{i}/… writes by index are not applied on Android yet (${mm.subPath})")
            }
        }
        // Palette looks written this tick (`/materialOverrides/{slug}/…`) → recolour from the runtime.
        val dirtyPalettes = LinkedHashSet<String>()
        val writtenLooks = HashSet<String>()
        for (mm in routed.material) {
            val slug = mm.materialSlug
            if (slug != null) {
                dirtyPalettes += slug
                if (complete || !isGraphLeaf(mm.subPath)) writtenLooks += slug
            }
        }
        // Generators: trunks announced this tick, then their pulse tables, then the palette recolours.
        val announced = LinkedHashMap<String, Long?>()
        for (a in routed.generatorGeometry) announced[a.id] = a.trunkEpoch
        for ((id, trunk) in announced) steps += generatorSteps(id, bridge, trunk)
        val flows = LinkedHashSet(routed.generatorFlow)
        if (flows.isNotEmpty()) steps += BuildStep("pulse tables") { for (id in flows) uploadGeneratorFlow(id, bridge) }
        // Rebuilt parametric datablocks — their nodes and their module meshes.
        val dirtyDatablocks = LinkedHashSet(routed.datablockGeometry)
        for (uid in dirtyDatablocks) steps += BuildStep("datablock $uid") { refreshParametric(uid, bridge) }
        // After the rebuilds: a bent node draws what its deformers make of the new base.
        val dirtyDeformed = LinkedHashSet(routed.deformedGeometry)
        for (uid in dirtyDeformed) steps += BuildStep("bent $uid") { refreshDeformed(uid, bridge) }
        steps += BuildStep("looks") {
            for (slug in dirtyPalettes) recolourPalette(slug, slug in writtenLooks, bridge)
            // The core's resolved glTF parameters, the scene meshes' instances, in batch order: a changed key makes
            // the slug's instances again (with every parameter taken so far), the parameters after it land on them.
            for (g in routed.gltfParams) when (g) {
                is GltfParamWrite -> if ((bridge.generators?.setGltfParameter(g.slug, g.name, g.values) ?: 0) == 0) {
                    warnOnce(TrideKitDiagnosticKind.POINTER, "/materialOverrides/${g.slug}/gltf/${g.name}",
                        "material '${g.slug}': no glTF instance of it declares '${g.name}' — not drawn")
                }
                // A material that does not declare it draws as glTF says (`setInstanceState`): nothing to tell.
                is InstanceStateWrite -> bridge.generators?.setInstanceState(g.slug, g.name, g.value)
                is MaterialKeyWrite -> if (bridge.generators?.rekeyStandard(g.slug, g.key) == null) {
                    warnOnce(TrideKitDiagnosticKind.POINTER, "/materialOverrides/${g.slug}/gltf/materialKey",
                        "material '${g.slug}': its key changed, but no scene mesh here draws it in its glTF form")
                }
            }
            // A glass write, once the meshes of the tick are made: a problem only where the built-in look draws it.
            bridge.generators?.let { gen ->
                for (p in glassProblems(routed.glass, gen::wearsBuiltInLook)) warnOnce(TrideKitDiagnosticKind.POINTER, p.pointer, "${p.pointer}: ${p.message} [${p.code}]")
            }
            refreshPhotoSlots(if (complete) null else dirtyPalettes, bridge)
            // A mesh re-uploaded under a hidden host must stay hidden.
            val anyHidden = drawVisible.values.any { !it }
            if ((announced.isNotEmpty() || dirtyDatablocks.isNotEmpty() || dirtyDeformed.isNotEmpty()) && anyHidden) applyNodeVisibility(bridge)
        }
        return steps
    }

    /** [writes] through the pointer grammar into the accumulator, then the nodes they moved onto the bridge. */
    private fun poseNodes(writes: List<PointerMutation>, bridge: FilamentSceneBridge) {
        for (m in writes) {
            when (val d = PointerDispatch.dispatch(m.pointer, m.value, resolver)) {
                is Dispatch.Ok -> accumulator.apply(d.mutation)
                is Dispatch.Fail -> warnOnce(TrideKitDiagnosticKind.POINTER, "${m.pointer}", "${m.pointer}: ${d.message}")
            }
        }
        for (id in accumulator.dirty) {
            val ov = accumulator.overrides[id] ?: continue
            val base = baselines[id] ?: continue
            val index = nodeIdToIndex[id] ?: continue
            bridge.setNodeTRS(index, ov.position ?: base.position, resolveLeafRotation(ov, base.rotation, CoreRotation::quatOfEulerXYZ), ov.scale ?: base.scale)
            // The node's own flag is not drawn: the core says each row's visibility (`drawVisible`, below).
        }
        accumulator.dirty.clear()
    }

    /** Lights, cameras, the active camera, the environment and the animatable render settings of a tick. */
    private fun dispatchViewState(routed: RoutedMutations, bridge: FilamentSceneBridge, complete: Boolean) {
        // Lights: their parameters, resolved by the core; a pair (the cones, the colour) arrives whole.
        if (routed.light.isNotEmpty()) {
            val accs = LinkedHashMap<String, LightAcc>()
            for (lm in routed.light) {
                if (!bridge.hasLight(lm.lightId)) { warnOnce(TrideKitDiagnosticKind.POINTER, lm.lightId, "light '${lm.lightId}' is not in the scene"); continue }
                val acc = accs.getOrPut(lm.lightId) { LightAcc() }
                when (lm.property) {
                    "color" -> when {
                        lm.component == null && lm.value is DoubleArray -> acc.color = lm.value
                        else -> warnOnce(TrideKitDiagnosticKind.POINTER, "${lm.lightId}/color", "light '${lm.lightId}': a colour lane alone — the core sends the colour whole; not applied")
                    }
                    "intensity" -> (lm.value as? Double)?.let { acc.intensity = it }
                    "range" -> (lm.value as? Double)?.let { acc.range = it }
                    "innerConeAngle" -> (lm.value as? Double)?.let { acc.inner = it }
                    "outerConeAngle" -> (lm.value as? Double)?.let { acc.outer = it }
                }
            }
            for ((id, acc) in accs) {
                acc.color?.let { bridge.setLightColor(id, it[0], it[1], it[2]) }
                acc.intensity?.let { bridge.setLightIntensity(id, it) }
                acc.range?.let { bridge.setLightRange(id, it) }
                val inner = acc.inner
                val outer = acc.outer
                if (inner != null && outer != null) bridge.setLightCone(id, inner, outer)
                else if (inner != null || outer != null) warnOnce(TrideKitDiagnosticKind.POINTER, "$id/cone", "light '$id': one cone angle alone — the core sends both; not applied")
            }
        }

        // Cameras: the lens on the component (the pose is the node's).
        if (routed.camera.isNotEmpty()) {
            val lenses = LinkedHashMap<String, Lens>()
            for (cm in routed.camera) {
                if (!bridge.hasCamera(cm.cameraId)) { warnOnce(TrideKitDiagnosticKind.POINTER, cm.cameraId, "camera '${cm.cameraId}' is not in the scene"); continue }
                when (cm.property) {
                    "yfov" -> (cm.value as? Double)?.let { lenses.getOrPut(cm.cameraId) { Lens() }.yfov = it }
                    "znear" -> (cm.value as? Double)?.let { lenses.getOrPut(cm.cameraId) { Lens() }.znear = it }
                    "zfar" -> (cm.value as? Double)?.let { lenses.getOrPut(cm.cameraId) { Lens() }.zfar = it }
                    "focusDistance" -> (cm.value as? Double)?.let { lenses.getOrPut(cm.cameraId) { Lens() }.focus = it }
                    "aperture" -> (cm.value as? Double)?.let { lenses.getOrPut(cm.cameraId) { Lens() }.aperture = it }
                }
            }
            for ((id, lens) in lenses) {
                if (lens.yfov != null || lens.znear != null || lens.zfar != null) bridge.setCameraProjection(id, lens.yfov, lens.znear, lens.zfar)
                lens.focus?.let { bridge.setCameraFocusDistance(id, it) }
                lens.aperture?.let { bridge.setCameraAperture(id, it) }
            }
        }
        routed.activeCamera?.let { bridge.setActiveCamera(it) }

        // Environment (the core's frame read again after a write to one), then the animatable render settings
        // (saturation, fog colour, bloom strength, pixelation).
        if (routed.environment.isNotEmpty()) coreEnvironment()?.let { bridge.updateEnvironment(it) }
        if (routed.renderSettings.isNotEmpty() || complete) {
            val moved = liveRender.fold(routed.renderSettings, complete)
            if (moved.saturation) bridge.setSaturation(liveRender.saturation)
            if (moved.fog) liveRender.fogShown.let { bridge.setFogColor(it[0], it[1], it[2]) }
            if (moved.bloom) bridge.setBloomStrength(liveRender.bloomStrength)
            if (moved.pixelation) bridge.setPixelation(liveRender.pixelationEnabled, liveRender.pixelationSize)
        }
    }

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
     * queued, after each tick and failed call, on the main thread, outside any runtime call.
     */
    private fun deliverSignals() {
        CoreNotices.pull()
        queueCoreNotices()
        if (inbox.isEmpty()) return
        val batch = ArrayList(inbox)
        inbox.clear()
        for (s in batch) when (s) {
            is SceneSignal.Event -> for (h in eventHandlers.values.toList()) h(s.event)
            is SceneSignal.State -> for (h in stateHandlers.values.toList()) h(s.change)
            is SceneSignal.Problem -> for (h in diagnosticHandlers.values.toList()) h(s.diagnostic)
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
    private fun notePartialDraw(notice: String) {
        partialDrawNotice = partialDrawNotice?.let { "$it; $notice" } ?: notice
        report(TrideKitDiagnosticKind.RUNTIME, "partialDraw", notice)
    }

    /** A problem of the showing view (a refused render rate): [onDiagnostic] hears it once, at once. */
    internal fun reportFromView(subject: String, message: String) =
        reportNow(TrideKitDiagnosticKind.RUNTIME, subject, message)

    /**
     * Logged (`WARNING`; an evaluation's under `tride.eval`) and queued for [onDiagnostic] once per (kind, subject,
     * message); delivered after the frame. The core's notices are in the log already ([CoreNotices.pull]):
     * [logged] keeps them out of it.
     */
    private fun report(kind: TrideKitDiagnosticKind, subject: String, message: String, code: String? = null, logged: Boolean = true) {
        val d = TrideKitDiagnostic(kind, subject, message, code)
        if (!reported.add(d)) return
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

    /** Loading problems met by the bridge and the generators (at attach and on later uploads). */
    private fun reportLoad(subject: String, message: String, code: String? = null) =
        report(TrideKitDiagnosticKind.LOAD, subject, message, code)

    private fun warnOnce(kind: TrideKitDiagnosticKind, subject: String, message: String) = report(kind, subject, message)
}
