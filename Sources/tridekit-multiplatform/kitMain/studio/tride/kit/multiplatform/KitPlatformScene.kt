/**
 * The platform side of `TrideKitScene` on Android and on the desktop JVM: every call goes to TrideKit's
 * `studio.tride.kit.TrideKitScene` — the AAR's on Android, `:tridekit-jvm`'s on desktop, one source for both;
 * no scene logic here. Values and records convert at the edge, the runtime's `TrideValue` ⇄ the
 * common one, the render knobs and frame statistics field by field. This folder is a source root of both `androidMain` and `jvmMain`.
 */
package studio.tride.kit.multiplatform

import studio.tride.core.TrideDynamicResolutionOverride as CoreDynamicResolution
import studio.tride.core.TridePointerPhase as CorePointerPhase
import studio.tride.core.TrideRenderOverrides as CoreRenderOverrides
import studio.tride.core.TrideValue as CoreValue
import studio.tride.kit.TrideKitAdaptation as KitAdaptation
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

    override fun setRenderOverrides(overrides: TrideKitRenderOverrides?) = kit.setRenderOverrides(overrides?.toCore())

    override fun frameStats(): TrideFrameStats? = kit.frameStats()?.let { s ->
        TrideFrameStats(
            s.framesDrawn, s.framesDroppedByGpu, s.vsyncsMissed, s.stepsLate, s.gpuMillis, s.targetFrameMillis,
            s.resolutionScaleX, s.resolutionScaleY, s.adaptationLevel,
            TrideKitAdaptationReason.valueOf(s.adaptationReason.name), TrideKitBottleneck.valueOf(s.bottleneck.name),
            s.gpuFramesTimed, s.gpuMillisTotal, s.ticks, s.tickMillis,
        )
    }

    override var adaptation: TrideKitAdaptation
        get() = TrideKitAdaptation.valueOf(kit.adaptation.name)
        set(value) { kit.adaptation = KitAdaptation.valueOf(value.name) }

    override var adaptationLevel: Int?
        get() = kit.adaptationLevel
        set(value) { kit.adaptationLevel = value }

    override var minFps: Int?
        get() = kit.minFps
        set(value) { kit.minFps = value }

    override var minPixelScale: Float?
        get() = kit.minPixelScale
        set(value) { kit.minPixelScale = value }

    override fun onAdaptationChange(handler: (TrideKitAdaptationChange) -> Unit): TrideKitSubscription {
        val subscription = kit.onAdaptationChange { c ->
            handler(TrideKitAdaptationChange(
                c.level, c.previousLevel, TrideKitAdaptationReason.valueOf(c.reason.name),
                TrideKitBottleneck.valueOf(c.bottleneck.name), c.fps, c.pixelScale,
            ))
        }
        return TrideKitSubscription { subscription.cancel() }
    }

    override fun close() = kit.close()
}

// A sample count no UByte holds goes to the core as 0, which it refuses as it refuses 3 (the scene's count stays).
internal fun TrideKitRenderOverrides.toCore(): CoreRenderOverrides = CoreRenderOverrides(
    msaa = msaa,
    msaaSamples = msaaSamples?.let { if (it in 0..255) it.toUByte() else 0u },
    bloom = bloom,
    shadows = shadows,
    depthOfField = depthOfField,
    temporalEffects = temporalEffects,
    dynamicResolution = dynamicResolution?.let { CoreDynamicResolution(it.enabled, it.minScale, it.maxScale) },
)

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
