/**
 * The host's render rate on the frame loop: which vsyncs wake the scene and the view.
 *
 * Internal API:
 *   - `RenderRate.resolve(requested)` — `null` keeps the default; 0 or less is refused (the default stays,
 *     the view reports it once); a rate above the screen's is the screen's (a vsync wakes at most once).
 *   - `RenderRate.filamentPace(drawRate, displayHz)` — what Filament hears of the pace, so its dynamic resolution
 *     aims at `1000 × interval / refreshRate` ms, the frame time the view really has: the display's refresh rate
 *     (whole Hz; 0 or less = 60) and `interval = round(refreshRate / drawRate)`, 1…255; `drawRate` = the render
 *     rate, else 60 — no rate keeps Filament's 16.7 ms on 60 and 120 Hz screens. The rule of TrideKit iOS.
 *   - `PreferredRate(pacer, tag)` — a view's `preferredFps`: `set(value, scene)` gives the pacer its rate and
 *     reports a refused value once (to the scene shown, else the log). Android's view and the desktop's share it.
 *   - `FramePacer(fps)` — `admit(frameTimeNanos)`: a wake is due once the time since the last one reaches the
 *     rate's interval less half a display frame, so 30 on a 60 Hz or a 120 Hz screen wakes every second or
 *     fourth vsync, steadily, through jitter; the leftover is kept within half an interval (a rate that does
 *     not divide the screen's averages out, a stall is not caught up with a burst). `maxStepMs` — the step
 *     cap: two frames of the rate, two 60 Hz frames without one.
 *   - `setDisplayRate(hz)` and `lateVsyncs` — after a wake, the display periods it came after the vsync the rate
 *     would have woken on (vsyncs the loop never heard: the main thread was busy); 0 on time, after a reset, and
 *     where every vsync of a rate that does not divide the screen's comes in (50 or 45 on 60 Hz).
 *
 * Non-obvious constraints:
 *   - No rate = every vsync, exactly the loop before the render rate existed.
 *   - The scene's logic stays 60 Hz: the core steps over the time a wake hands it (the scene's fixed step). Touches
 *     are queued in the core (`pointer`) and resolve on the next wake.
 *   - The same rule as TrideKit iOS (`FramePacer` in `TickDriver.swift`) and the web player.
 */
package studio.tride.kit

import kotlin.math.ceil
import kotlin.math.roundToInt

internal object RenderRate {
    data class Resolved(val fps: Int?, val refused: Boolean)

    fun resolve(requested: Int?): Resolved = when {
        requested == null -> Resolved(null, false)
        requested > 0 -> Resolved(requested, false)
        else -> Resolved(null, true)
    }

    fun filamentPace(drawRate: Int?, displayHz: Float): Pair<Float, Int> {
        val refresh = displayHz.roundToInt().takeIf { it > 0 } ?: 60
        val draws = maxOf(1, drawRate ?: 60)
        val interval = (refresh.toDouble() / draws).roundToInt().coerceIn(1, 255)
        return refresh.toFloat() to interval
    }

    fun refusalMessage(requested: Int): String =
        "preferredFps $requested is not a frame rate (it must be above 0) — the view keeps its default rate"
}

internal class PreferredRate(private val pacer: FramePacer, private val tag: String) {
    private var refusedReported = false

    fun set(value: Int?, scene: TrideKitScene?) {
        val rate = RenderRate.resolve(value)
        if (rate.refused && value != null && !refusedReported) {
            refusedReported = true
            val message = RenderRate.refusalMessage(value)
            scene?.takeUnless { it.isClosed }?.reportFromView("preferredFps", message) ?: TrideLog.warning(tag) { message }
        }
        pacer.setRate(rate.fps)
    }
}

internal class FramePacer(fps: Int? = null) {
    /** Wakes a second; `null` = every vsync. */
    var fps: Int? = fps
        private set
    private var lastNanos = 0L
    private var started = false
    private var budgetNanos = 0L

    private val intervalNanos: Long? get() = fps?.let { 1_000_000_000L / it }

    /** One display period; 60 Hz until the view says its display's rate. */
    private var periodNanos = 1_000_000_000.0 / 60.0

    /** Display periods the last admitted wake came late by (0 when on time or not admitted). */
    var lateVsyncs: Int = 0
        private set

    /** The display's refresh rate (0 or less = 60), the period [lateVsyncs] counts in. */
    fun setDisplayRate(hz: Float) {
        periodNanos = 1_000_000_000.0 / (if (hz > 0f) hz.toDouble() else 60.0)
    }

    /** The longest step a wake hands the core, in ms. */
    val maxStepMs: Float get() = fps?.let { maxOf(DEFAULT_MAX_STEP_MS, 2000f / it) } ?: DEFAULT_MAX_STEP_MS

    fun setRate(fps: Int?) {
        this.fps = fps
        budgetNanos = 0L
    }

    fun reset() {
        started = false
        budgetNanos = 0L
    }

    /** `true` when the vsync at [frameTimeNanos] wakes the scene. */
    fun admit(frameTimeNanos: Long): Boolean {
        lateVsyncs = 0
        val interval = intervalNanos
        if (interval == null || !started) {
            // Without a rate every vsync is due: each one the loop did not hear is a period late.
            if (interval == null && started) lateVsyncs = (vsyncsIn(frameTimeNanos - lastNanos) - 1).coerceAtLeast(0)
            started = true
            lastNanos = frameTimeNanos
            budgetNanos = 0L
            return true
        }
        val frame = frameTimeNanos - lastNanos
        if (frame <= 0L) return false
        lastNanos = frameTimeNanos
        val late = lateWithin(frame, interval)
        budgetNanos += frame
        if (budgetNanos < interval - frame / 2) return false
        budgetNanos = (budgetNanos - interval).coerceIn(-interval / 2, interval / 2)
        lateVsyncs = late
        return true
    }

    /** Display periods in [nanos], whole (jitter rounds away). */
    private fun vsyncsIn(nanos: Long): Int = (nanos / periodNanos).roundToInt()

    /**
     * The vsyncs since the last callback span [frame]; those the loop did not hear are the first `n − 1`. The rate
     * would have woken on the first of them where the budget reaches its threshold, as [admit] takes a single
     * period; the wake now came the rest of the periods after it.
     */
    private fun lateWithin(frame: Long, interval: Long): Int {
        val n = vsyncsIn(frame)
        if (n <= 1) return 0
        val need = interval - periodNanos / 2 - budgetNanos
        val due = if (need <= 0.0) 1 else ceil(need / periodNanos).toInt().coerceAtLeast(1)
        return if (due < n) n - due else 0
    }

    companion object {
        /** Two 60 Hz frames (the loop's cap without a render rate). */
        const val DEFAULT_MAX_STEP_MS = 33.4f
    }
}
