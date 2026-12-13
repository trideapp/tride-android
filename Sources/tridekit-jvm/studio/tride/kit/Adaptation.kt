/**
 * The scene lowers its load when the device heats up or loses frames — a ready policy the app turns on with one
 * line: `scene.adaptation = TrideKitAdaptation.BALANCED`. Off by default: then nothing here runs.
 *
 * Public API: `TrideKitAdaptation`, `TrideKitAdaptationReason`, `TrideKitBottleneck`, `TrideKitAdaptationChange`
 * (`TrideKitScene.onAdaptationChange`). Internal: `SceneAdaptation` — a scene's side (mode, floors, the view's
 * ceilings, the feed, the decision); `AdaptationViewHost` — the view that applies the decision.
 *
 * Non-obvious constraints:
 *   - The level is the core's (`TrideScene.adapt`, one function for every host): TrideKit only feeds it the heat
 *     (`hostHeat`: Android's thermal headroom at most every 10 s, the thermal status as confirmation; none on Android
 *     7–9 and the desktop JVM, said once) and the view's frame counters, about once a second of the frame loop's
 *     time, and applies what it returns: the rate to the view's frame loop, the pixel scale to its buffer. The
 *     core takes the cloners' share itself.
 *   - A decision is the one the tick that took the feed made: applied with that tick's frame. Never above the
 *     view's `preferredFps` (60 when unset) and `pixelScale` (the screen's density when unset).
 *   - The default floor of the pixel scale is half the screen's density, never below 1 (`adaptationPixelScaleFloor`).
 *   - Main thread, as every call that steps or draws.
 */
package studio.tride.kit

import studio.tride.core.TrideAdaptation
import studio.tride.core.TrideAdaptationDecision
import studio.tride.core.TrideAdaptationLimits
import studio.tride.core.TrideAdaptationProfile
import studio.tride.core.TrideAdaptationReason
import studio.tride.core.TrideBottleneck
import studio.tride.core.TrideFrameCounts
import studio.tride.core.TrideHeat
import studio.tride.core.TrideScene
import studio.tride.core.adaptationPixelScaleFloor
import java.lang.ref.WeakReference

/** Whether and how a scene lowers its load (`TrideKitScene.adaptation`). */
public enum class TrideKitAdaptation {
    /** Today's behaviour: nothing is lowered (the default). */
    OFF,

    /** 60 → 30 frames a second first, then sharpness (pixel scale), then the costliest cloners, then effects. */
    BALANCED,

    /** Sharpness last: frame rate, cloners, effects, sharpness — text and fine detail stay crisp. */
    SHARP,

    /** Frame rate last: sharpness, cloners, effects, frame rate — a scene under a finger stays responsive. */
    SMOOTH,
}

/** Why the adaptive-load level is what it is (`TrideFrameStats.adaptationReason`). */
public enum class TrideKitAdaptationReason {
    /** Level 0: nothing lowered. */
    NONE,

    /** The device's heat. */
    HEAT,

    /** Frame losses on the CPU side (late background ticks, missed vsyncs), on the GPU side, or on both. */
    CPU,
    GPU,
    LOSSES,

    /** The app's level (`TrideKitScene.adaptationLevel`). */
    MANUAL,
}

/** The side the frame losses show (`TrideFrameStats.bottleneck`). */
public enum class TrideKitBottleneck {
    /** No losses, or both sides lose. */
    UNSEEN,

    /** Late background ticks or missed vsyncs: the scene's logic or the main thread. */
    CPU,

    /** Frames the GPU dropped. */
    GPU,
}

/**
 * A change of the adaptive-load level (`TrideKitScene.onAdaptationChange`), for the app's analytics.
 *
 * @property level the level now (0 = nothing lowered); [previousLevel] the one before.
 * @property fps frames a second the view draws now; [pixelScale] its drawable pixels per dp.
 */
public data class TrideKitAdaptationChange(
    val level: Int,
    val previousLevel: Int,
    val reason: TrideKitAdaptationReason,
    val bottleneck: TrideKitBottleneck,
    val fps: Int,
    val pixelScale: Float,
)

/** The view showing a scene: it takes the rate and the pixel scale again when the policy's decision changes. */
internal fun interface AdaptationViewHost {
    fun adaptationChanged()
}

/** A scene's side of the policy (main thread); [report] says a failed call once. */
internal class SceneAdaptation(private val core: TrideScene, private val report: (String) -> Unit) {
    var mode: TrideKitAdaptation = TrideKitAdaptation.OFF
        set(value) { field = value; sendMode() }
    var manualLevel: Int? = null
        set(value) { field = value?.coerceAtLeast(0); sendMode() }
    var minFps: Int? = null
        set(value) { field = value; sendLimits() }
    var minPixelScale: Float? = null
        set(value) { field = value; sendLimits() }

    /** The device's heat now (checks stand in for the OS). */
    var heat: () -> TrideHeat = ::hostHeat

    /** The view's ceilings and its screen's scale. */
    private var maxFps = 60
    private var maxPixelScale = 1f
    private var screenScale = 1f
    private var sentMode: TrideAdaptation = TrideAdaptation.Off
    private var sentLimits: TrideAdaptationLimits? = null
    private var sinceFeedMs = 0f
    /** The next frame feeds at once (a profile turned on, new limits). */
    private var feedNow = false
    /** A feed went out since the decision was last read: the next applied frame carries its tick's. */
    private var fed = false
    /** The decision the view applies now; `null` = none (the view's own rate and scale). */
    var decision: TrideAdaptationDecision? = null
        private set
    private val handlers = LinkedHashMap<Long, (TrideKitAdaptationChange) -> Unit>()
    private var viewRef: WeakReference<AdaptationViewHost>? = null
    var view: AdaptationViewHost?
        get() = viewRef?.get()
        set(value) { viewRef = value?.let(::WeakReference) }

    val isOn: Boolean get() = sentMode != TrideAdaptation.Off

    /** The rate the view draws and wakes the scene at; `null` = the view's own. */
    val adaptedFps: Int? get() = decision?.takeIf { isOn }?.let { minOf(it.fps.toInt(), maxFps) }

    /** The pixel scale the view draws at; `null` = the view's own. */
    val adaptedPixelScale: Float? get() = decision?.takeIf { isOn }?.let { minOf(it.pixelScale, maxPixelScale) }

    fun addHandler(id: Long, handler: (TrideKitAdaptationChange) -> Unit) { handlers[id] = handler }

    fun removeHandler(id: Long) { handlers.remove(id) }

    /** The view's own rate (`preferredFps`, else 60): the ceiling. */
    fun setRateCeiling(fps: Int) {
        if (maxFps == fps) return
        maxFps = fps
        sendLimits()
    }

    /** The view's own pixel scale (`pixelScale`, else the density) and the screen's density. */
    fun setScaleCeiling(scale: Float, screen: Float) {
        if (maxPixelScale == scale && screenScale == screen) return
        maxPixelScale = scale
        screenScale = screen
        sendLimits()
    }

    /** Before a frame's tick: about once a second of the loop's time, the heat and [counters] go with its inputs. */
    fun beforeTick(dtMs: Float, counters: FrameCounters?) {
        if (!isOn) return
        sinceFeedMs += dtMs
        if (!feedNow && sinceFeedMs < FEED_EVERY_MS) return
        feedNow = false
        sinceFeedMs = 0f
        sendLimits()
        val counts = TrideFrameCounts(
            stepsLate = (counters?.stepsLate ?: 0L).coerceAtLeast(0L).toULong(),
            vsyncsMissed = (counters?.vsyncsMissed ?: 0L).coerceAtLeast(0L).toULong(),
            framesDroppedByGpu = (counters?.framesDroppedByGpu ?: 0L).coerceAtLeast(0L).toULong(),
        )
        try {
            core.adapt(heat(), counts)
            fed = true
        } catch (e: Exception) { report(e.message ?: e.toString()) }
    }

    /** After a frame was applied: the decision of the tick that took the last feed. */
    fun frameApplied() {
        if (!fed) return
        fed = false
        takeDecision()
    }

    /** The level, reason and bottleneck `frameStats` carries. */
    fun stats(): Triple<Int, TrideKitAdaptationReason, TrideKitBottleneck> {
        val d = decision ?: return Triple(0, TrideKitAdaptationReason.NONE, TrideKitBottleneck.UNSEEN)
        return Triple(d.level.toInt(), reason(d.reason), bottleneck(d.bottleneck))
    }

    /** The core's mode for [mode] and [manualLevel]: a level is the app's on the mode's order (balanced's while off). */
    private fun coreMode(): TrideAdaptation {
        val profile = when (mode) {
            TrideKitAdaptation.OFF -> null
            TrideKitAdaptation.BALANCED -> TrideAdaptationProfile.BALANCED
            TrideKitAdaptation.SHARP -> TrideAdaptationProfile.SHARP
            TrideKitAdaptation.SMOOTH -> TrideAdaptationProfile.SMOOTH
        }
        manualLevel?.let { return TrideAdaptation.Manual(profile ?: TrideAdaptationProfile.BALANCED, it.coerceIn(0, 255).toUByte()) }
        return profile?.let { TrideAdaptation.Profile(it) } ?: TrideAdaptation.Off
    }

    private fun limits(): TrideAdaptationLimits = TrideAdaptationLimits(
        maxFps = maxFps.coerceAtLeast(1).toUInt(),
        minFps = (minFps ?: 0).coerceAtLeast(0).toUInt(),
        maxPixelScale = maxPixelScale,
        minPixelScale = minPixelScale ?: adaptationPixelScaleFloor(screenScale),
    )

    /** The app's mode to the core: off and a manual level decide at once, a profile with the next frame's feed. */
    private fun sendMode() {
        val next = coreMode()
        if (next == sentMode) return
        if (sentMode == TrideAdaptation.Off) sentLimits = null
        sentMode = next
        // The limits first: `setAdaptation` lands the waiting inputs before the mode.
        sendLimits()
        try {
            core.setAdaptation(next)
        } catch (e: Exception) { report(e.message ?: e.toString()) }
        feedNow = isOn
        takeDecision()
    }

    /** The ceilings and floors to the core when they changed and adaptation is on (a tick's input). */
    private fun sendLimits() {
        if (!isOn) return
        val limits = limits()
        if (limits == sentLimits) return
        try {
            core.setAdaptationLimits(limits)
            sentLimits = limits
            // A decision on the new limits comes with the next frame's feed.
            feedNow = true
        } catch (e: Exception) { report(e.message ?: e.toString()) }
    }

    /** The runtime's decision now: a new one reaches the view and, for a new level, the handlers. */
    private fun takeDecision() {
        val shown = core.adaptationDecision()?.takeIf { isOn }
        if (shown == decision) return
        val before = decision?.level?.toInt() ?: 0
        decision = shown
        view?.adaptationChanged()
        // The effects rung's host half: no cheaper bloom to switch to yet (the core says its own half).
        if (shown?.lighterBloom == true) report("a cheaper bloom is not built yet - the scene's bloom stays as designed")
        val level = shown?.level?.toInt() ?: 0
        if (level == before) return
        val change = TrideKitAdaptationChange(
            level = level,
            previousLevel = before,
            reason = shown?.let { reason(it.reason) } ?: TrideKitAdaptationReason.NONE,
            bottleneck = shown?.let { bottleneck(it.bottleneck) } ?: TrideKitBottleneck.UNSEEN,
            fps = shown?.fps?.toInt() ?: maxFps,
            pixelScale = shown?.pixelScale ?: maxPixelScale,
        )
        TrideLog.info(TrideLog.KIT) { "adaptation level $before → $level (${change.reason})" }
        for (handler in handlers.values.toList()) handler(change)
    }

    private companion object {
        /** Frame-loop time between two feeds. */
        const val FEED_EVERY_MS = 1000f

        fun reason(r: TrideAdaptationReason): TrideKitAdaptationReason = when (r) {
            TrideAdaptationReason.NONE -> TrideKitAdaptationReason.NONE
            TrideAdaptationReason.HEAT -> TrideKitAdaptationReason.HEAT
            TrideAdaptationReason.CPU -> TrideKitAdaptationReason.CPU
            TrideAdaptationReason.GPU -> TrideKitAdaptationReason.GPU
            TrideAdaptationReason.LOSSES -> TrideKitAdaptationReason.LOSSES
            TrideAdaptationReason.MANUAL -> TrideKitAdaptationReason.MANUAL
        }

        fun bottleneck(b: TrideBottleneck): TrideKitBottleneck = when (b) {
            TrideBottleneck.UNSEEN -> TrideKitBottleneck.UNSEEN
            TrideBottleneck.CPU -> TrideKitBottleneck.CPU
            TrideBottleneck.GPU -> TrideKitBottleneck.GPU
        }
    }
}
