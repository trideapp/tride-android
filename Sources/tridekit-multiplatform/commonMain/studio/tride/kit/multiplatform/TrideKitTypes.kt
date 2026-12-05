/**
 * The values and records `TrideKitScene` speaks in common code. `TrideValue` mirrors the runtime's value
 * (`Bool`, `Number`, `String`, `Vec3`): the runtime's own type belongs to each platform, so common code has
 * its own and the platform side converts at the edge (the platform SDKs keep the runtime's own type). The same
 * holds for the render knobs (`TrideKitRenderOverrides`, `TrideKitDynamicResolution`) and the frame statistics
 * (`TrideFrameStats`): fields of the platform's types, converted at the edge.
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
 * @property vsyncsMissed display periods by which frames that were due came late because the main thread was busy.
 * @property stepsLate wakes that found the scene's background tick unfinished.
 * @property gpuMillis GPU time of the last frame Filament timed, in ms, at the clock the GPU ran at; `null` before
 *   three frames were timed or where the backend times none. Not spare capacity: a phone's GPU clock follows the
 *   load, and with several views on screen the one drawn second includes its neighbour's work (do not add the
 *   views' numbers).
 * @property targetFrameMillis the frame time the view aims at (its render rate on its display).
 * @property resolutionScaleX the share of the view's width dynamic resolution drew the last frame at; 1 when off.
 * @property resolutionScaleY the same for the height.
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
)

/** A subscription; `cancel()` stops it. */
public fun interface TrideKitSubscription {
    public fun cancel()
}
