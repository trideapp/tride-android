/**
 * The values and records `TrideKitScene` speaks in common code. `TrideValue` mirrors the runtime's value
 * (`Bool`, `Number`, `String`, `Vec3`): the runtime's own type belongs to each platform, so common code has
 * its own and the platform side converts at the edge (the platform SDKs keep the runtime's own type). The same
 * holds for the render knobs (`TrideKitRenderOverrides`, `TrideKitDynamicResolution`), the frame statistics
 * (`TrideFrameStats`) and the adaptive-load policy (`TrideKitAdaptation`, its reason, bottleneck and change): fields
 * and entries of the platform's types, converted at the edge.
 */
package studio.tride.kit.multiplatform

/** A binding's value. */
public sealed interface TrideValue {
    public data class Bool(val value: Boolean) : TrideValue

    public data class Number(val value: Double) : TrideValue

    /** An enum's option or a text. */
    public data class String(val value: kotlin.String) : TrideValue

    /** A vector or colour, read from the scene; the host cannot write one yet. */
    public data class Vec3(val value: List<Float>) : TrideValue
}

/** The kind of a binding the scene declares (`OTHER`: a kind this TrideKit does not know). */
public enum class TrideKitBindingKind { NUMBER, BOOL, ENUM, VEC3, QUAT, COLOR, TRIGGER, IMAGE, STRING, OTHER }

/** A binding the scene declares; `options` are an enum's values; `computed` = the scene derives it. */
public data class TrideKitBinding(
    val name: String,
    val kind: TrideKitBindingKind,
    val options: List<String>,
    val computed: Boolean,
)

/** An event the scene emits. */
public data class TrideKitEvent(val name: String, val payload: Map<String, TrideValue>)

/** A state transition in one layer. */
public data class TrideKitStateChange(
    val layerIndex: Int,
    val layerId: String,
    val from: String,
    val to: String,
    val transition: String,
)

/** A finger's phase; `CANCEL` = the gesture ended without a release. */
public enum class TridePointerPhase { DOWN, MOVE, UP, CANCEL }

/**
 * The host's render knobs over the scene's render settings; every `null` keeps the scene's value. MSAA and
 * dynamic resolution go both ways; bloom, shadows and depth of field only switch off (`true` keeps the scene's);
 * `temporalEffects = false` switches off dithering, temporal anti-aliasing and dynamic resolution.
 *
 * @property msaaSamples 2, 4 or 8; another count keeps the scene's, with one warning.
 */
public data class TrideKitRenderOverrides(
    val msaa: Boolean? = null,
    val msaaSamples: Int? = null,
    val bloom: Boolean? = null,
    val shadows: Boolean? = null,
    val depthOfField: Boolean? = null,
    val temporalEffects: Boolean? = null,
    val dynamicResolution: TrideKitDynamicResolution? = null,
)

/**
 * Filament's dynamic resolution as the host sets it: while the GPU is behind, the scene is drawn at fewer pixels
 * and scaled up. A scale is the share of the view's pixels along one axis; clamped as Filament does, [minScale]
 * within 1/1024…2 and [maxScale] within [minScale]…2, each clamp said once. Filament reads the GPU time of the
 * view: with several playing scenes on one screen the view drawn second counts its neighbour's work too, so use
 * it on a screen with one playing scene, the others paused.
 */
public data class TrideKitDynamicResolution(
    val enabled: Boolean,
    val minScale: Float = 0.5f,
    val maxScale: Float = 1f,
)

/**
 * The frames of the view a scene is shown in, since that view took the scene. The counters only grow.
 *
 * @property framesDrawn frames handed to Filament.
 * @property framesDroppedByGpu frames Filament skipped because the GPU had not finished the ones before (on the
 *   desktop also frames not drawn while both read-backs of the frames before were out): lower quality when this
 *   grows.
 * @property vsyncsMissed display periods by which frames that were due came late because the main thread was busy. A
 *   period is, on Android, the frame the display gives, measured as frames come (before 0.26 that of the rate it says);
 *   on the desktop that of the view's refresh rate. Until the measure is there a steady delay may be counted short.
 * @property stepsLate wakes that found the scene's background tick unfinished.
 * @property gpuMillis GPU time of the last frame Filament timed, in ms, at the clock the GPU ran at; `null` before
 *   three frames were timed or where the backend times none. Not spare capacity: a phone's GPU clock follows the
 *   load, and with several views on screen the one drawn second includes its neighbour's work (do not add the
 *   views' numbers).
 * @property targetFrameMillis the frame time the view aims at (its render rate on its display).
 * @property resolutionScaleX the share of the view's width dynamic resolution drew the last frame at; 1 when off.
 * @property resolutionScaleY the same for the height.
 * @property adaptationLevel the adaptive-load level the scene draws at: 0 = nothing lowered (always while off).
 * @property adaptationReason why the level is what it is: `NONE` at level 0.
 * @property bottleneck the side the frame losses of the last 2 s show, as the policy last saw them; `UNSEEN` while
 *   adaptation is off or no side loses alone.
 * @property gpuFramesTimed frames of this view Filament timed on the GPU, each once.
 * @property gpuMillisTotal the GPU time of those frames added up, in ms; `null` until one was timed (always where the
 *   backend times none). A window's mean GPU time of a frame: the difference of two reads over that of
 *   [gpuFramesTimed]. The caveats of [gpuMillis] hold.
 * @property ticks ticks of the scene's loop that reached this view (`tickOnce`, `advance`, `reset` not counted).
 * @property tickMillis the time the runtime spent in those ticks, in ms, on the thread that ran them.
 */
public data class TrideFrameStats(
    val framesDrawn: Long,
    val framesDroppedByGpu: Long,
    val vsyncsMissed: Long,
    val stepsLate: Long,
    val gpuMillis: Double?,
    val targetFrameMillis: Double,
    val resolutionScaleX: Float,
    val resolutionScaleY: Float,
    val adaptationLevel: Int = 0,
    val adaptationReason: TrideKitAdaptationReason = TrideKitAdaptationReason.NONE,
    val bottleneck: TrideKitBottleneck = TrideKitBottleneck.UNSEEN,
    val gpuFramesTimed: Long = 0L,
    val gpuMillisTotal: Double? = null,
    val ticks: Long = 0L,
    val tickMillis: Double = 0.0,
)

/**
 * Whether and how a scene lowers its load when the device heats up or loses frames (`TrideKitScene.adaptation`):
 * `OFF` (the default), `BALANCED` (frame rate first, then sharpness, cloners, effects), `SHARP` (sharpness last),
 * `SMOOTH` (frame rate last).
 */
public enum class TrideKitAdaptation { OFF, BALANCED, SHARP, SMOOTH }

/** Why the adaptive-load level is what it is: the heat, frame losses (CPU, GPU or both), the app's own level. */
public enum class TrideKitAdaptationReason { NONE, HEAT, CPU, GPU, LOSSES, MANUAL }

/** The side the frame losses show: none alone, the CPU (late ticks, missed vsyncs), the GPU (dropped frames). */
public enum class TrideKitBottleneck { UNSEEN, CPU, GPU }

/** A change of the adaptive-load level, for the app's analytics: the rate and pixel scale the view draws at now. */
public data class TrideKitAdaptationChange(
    val level: Int,
    val previousLevel: Int,
    val reason: TrideKitAdaptationReason,
    val bottleneck: TrideKitBottleneck,
    val fps: Int,
    val pixelScale: Float,
)

/** A subscription; `cancel()` stops it. */
public fun interface TrideKitSubscription {
    public fun cancel()
}
