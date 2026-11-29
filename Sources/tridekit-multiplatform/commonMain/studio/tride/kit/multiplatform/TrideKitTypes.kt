/**
 * The values and records `TrideKitScene` speaks in common code. `TrideValue` mirrors the runtime's value
 * (`Bool`, `Number`, `String`, `Vec3`): the runtime's own type belongs to each platform, so common code has
 * its own and the platform side converts at the edge (the platform SDKs keep the runtime's own type).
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

/** A subscription; `cancel()` stops it. */
public fun interface TrideKitSubscription {
    public fun cancel()
}
