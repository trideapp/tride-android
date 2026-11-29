/**
 * The platform side of `TrideKitScene` on Android and on the desktop JVM: every call goes to TrideKit's
 * `studio.tride.kit.TrideKitScene` — the AAR's on Android, `:tridekit-jvm`'s on desktop, one source for both;
 * no scene logic here. Values and records convert at the edge, the runtime's `TrideValue` ⇄ the
 * common one. This folder is a source root of both `androidMain` and `jvmMain`.
 */
package studio.tride.kit.multiplatform

import studio.tride.core.TridePointerPhase as CorePointerPhase
import studio.tride.core.TrideValue as CoreValue
import studio.tride.kit.TrideKitScene as KitScene

internal class KitPlatformScene(val kit: KitScene) : PlatformScene {
    override val isPlaying: Boolean get() = kit.isPlaying

    override fun play() = kit.play()

    override fun pause() = kit.pause()

    override fun tickOnce(dtMs: Float) = kit.tickOnce(dtMs)

    override fun reset() = kit.reset()

    override fun availableBindings(): List<TrideKitBinding> = kit.availableBindings().map { b ->
        // A kind this package does not know yet reads as OTHER, as TrideKit does for the runtime's.
        val kind = TrideKitBindingKind.entries.firstOrNull { it.name == b.kind.name } ?: TrideKitBindingKind.OTHER
        TrideKitBinding(b.name, kind, b.options, b.computed)
    }

    override fun setBinding(name: String, value: TrideValue) = kit.setBinding(name, value.toCore())

    override fun getBinding(name: String): TrideValue = kit.getBinding(name).toCommon()

    override fun trigger(name: String) = kit.trigger(name)

    override fun pointer(phase: TridePointerPhase, x: Float, y: Float) =
        kit.pointer(CorePointerPhase.valueOf(phase.name), x, y)

    override fun onEvent(handler: (TrideKitEvent) -> Unit): TrideKitSubscription {
        val subscription = kit.onEvent { e -> handler(TrideKitEvent(e.name, e.payload.mapValues { it.value.toCommon() })) }
        return TrideKitSubscription { subscription.cancel() }
    }

    override fun onStateChange(handler: (TrideKitStateChange) -> Unit): TrideKitSubscription {
        val subscription = kit.onStateChange { c ->
            handler(TrideKitStateChange(c.layerIndex, c.layerId, c.from, c.to, c.transition))
        }
        return TrideKitSubscription { subscription.cancel() }
    }

    override fun close() = kit.close()
}

internal fun TrideValue.toCore(): CoreValue = when (this) {
    is TrideValue.Bool -> CoreValue.Bool(value)
    is TrideValue.Number -> CoreValue.Number(value)
    is TrideValue.String -> CoreValue.String(value)
    is TrideValue.Vec3 -> CoreValue.Vec3(value)
}

internal fun CoreValue.toCommon(): TrideValue = when (this) {
    is CoreValue.Bool -> TrideValue.Bool(value)
    is CoreValue.Number -> TrideValue.Number(value)
    is CoreValue.String -> TrideValue.String(value)
    is CoreValue.Vec3 -> TrideValue.Vec3(value)
}
