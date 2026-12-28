/**
 * A display frame gives the scenes' loads half of it on the main thread, for all calls that apply a build or an executor
 * (steps, pump, wake).
 *
 * Internal API:
 *   - `FramePeriod.of(displayId, queue)` — a display's frame as its vsyncs come, one for every view on it (main thread):
 *     `heard(frameTimeNs, displayHz)` at each vsync gives its length, ns, `lateNs` the one late frames are counted in;
 *     `asked()` once a view asked for the next.
 *   - `FrameShare` — the share as one scene sees it: `displayFrame` told by its view; `wholeNs`; `left`; `wait` (0: begin
 *     now); `untilNextFrame`; `charge(startNs, endNs, load)`; `fits`; `tailTook` / `tailNs`; `longestCallNs` / `longestFrameNs`.
 *
 * Non-obvious constraints:
 *   - Times are `System.nanoTime`, the clock of Choreographer's `frameTimeNanos`.
 *   - `Display.refreshRate` is the shortest frame a display shows (an S21 says 120 while its frames come every
 *     16.7 ms), so the frame is measured: the least whole number of display periods between two vsyncs among the last
 *     [FramePeriod.WINDOW] that say it. A busy main thread hears its vsyncs as far apart as a slow display's: a long
 *     interval counts only when the thread was seen free after each vsync the display could have given in it.
 *   - One main thread, one half: a scene counts the loads of all scenes ([MainCalls.loads]) and its own playing wakes.
 *     A neighbour's wakes are not counted: a heavy one would keep a load from ever beginning. On the desktop each
 *     view's frame begins at its own call (`TrideKitOffscreen`), so the loads of two views there do not add up.
 *   - A call that can wait (the steps, the pump) begins with at least half of the share left: a step, a package, a
 *     picture goes whole whatever its budget. A wake goes with what there is. A call across frames counts by its part.
 *   - The share is the call's: its tail after the last `apply` is foreseen (a longer one at once, a shorter one by a
 *     quarter); an `apply`'s budget and a build's steps end that much sooner (at most half a share).
 */
package studio.tride.kit

import kotlin.math.roundToInt

/**
 * One display's frame as its vsyncs come. Main thread; [queue]: its jobs, run in the order they are due with the vsyncs
 * (Android: `vsyncQueue`).
 *
 * A vsync asked for is handed over as soon as the thread is free. So a job due half a display period after the next one
 * could come ([asked]) runs before any vsync is heard only when the display gave none: that is silence of the display.
 * With the thread busy the vsync waits in front of the job, and the interval says how long the thread was busy.
 */
internal class FramePeriod(private val queue: HostQueue, private val now: () -> Long = System::nanoTime) {
    /** One period of the display's own rate, ns; 0 before a view says. */
    private var displayNs = 0L
    /** Display periods of the last frames measured, a ring; [measured] of them so far. */
    private val recent = IntArray(WINDOW)
    private var measured = 0
    private var vsyncNs = 0L
    /** A view asked for the vsync after the last one heard. */
    private var asked = false
    /** The display periods after the last vsync that brought none, the thread free. */
    private var silent = 0
    /** The longest frame the vsyncs heard so far allow, display periods; 0 before a rate is said. See [lateNs]. */
    private var longest = 0

    /**
     * One frame of the display for a count of late ones, ns. Until the frame is measured the display may give fewer
     * frames than it says, and a busy thread hears the same either way: the count takes the longest frame, up to one of
     * 60 Hz, that every vsync heard so far lies on, so no frame in time counts as late. The share takes the shortest.
     */
    val lateNs: Long get() = displayNs * (if (measured < WINDOW) longest else periods())

    private val silence: Runnable = Runnable {
        silent++
        if (silent < LONGEST - 1) listen()
    }

    /**
     * A view on the display heard a vsync at [frameTimeNs]; [displayHz] is the display's refresh rate (0 or less: 60)
     * until a view says it ([displayChanged]). The frame's length now, ns. Views that hear the same vsync say the same.
     */
    fun heard(frameTimeNs: Long, displayHz: Float): Long {
        if (displayNs == 0L) say(said(displayHz))
        if (frameTimeNs <= vsyncNs) return displayNs * periods()
        if (asked) {
            queue.removeCallbacks(silence)
            measure(((frameTimeNs - vsyncNs).toDouble() / displayNs).roundToInt().coerceAtLeast(1))
        }
        vsyncNs = frameTimeNs
        asked = false
        silent = 0
        return displayNs * periods()
    }

    /**
     * A view asked for the next vsync, in the frame of the last one heard. An interval nobody asked in is no measure;
     * one asked in after the display's next vsync was due is none of a slow display: that one may have come unasked.
     */
    fun asked() {
        if (asked || vsyncNs == 0L) return
        asked = true
        if (now() < vsyncNs + displayNs) listen()
    }

    /** The display's refresh rate is [displayHz] now: a new rate starts the measure afresh, the same one keeps it. */
    fun displayChanged(displayHz: Float) {
        val display = said(displayHz)
        if (display == displayNs) return
        say(display)
        // The interval in progress is counted in the old periods.
        asked = false
        queue.removeCallbacks(silence)
    }

    private fun say(periodNs: Long) {
        displayNs = periodNs
        measured = 0
        // A quarter of a period to spare: a screen of 119.88 Hz halves to 59.94.
        longest = ((said(60f) + periodNs / 4) / periodNs).toInt().coerceAtLeast(1)
    }

    /**
     * [apart] display periods lay between two vsyncs. The display was silent through them: its frame is that long. Else
     * the thread was busy, and the vsyncs still lie on the display's frames: a length they do not lie on is too long.
     */
    private fun measure(apart: Int) {
        if (apart > LONGEST) return
        val given = silent >= apart - 1
        longest = if (given) apart else common(apart, longest)
        val length = if (given) apart else common(apart, periods())
        if (!given && length == periods()) return
        recent[measured % WINDOW] = length
        measured++
    }

    private fun listen() {
        val due = vsyncNs + silent * displayNs + displayNs * 3 / 2
        queue.postDelayed(silence, ((due - now()).coerceAtLeast(0L) + 999_999L) / 1_000_000L)
    }

    private fun periods(): Int = if (measured < WINDOW) 1 else recent.min()

    companion object {
        /** The shortest frame of the displays the hosts run on (120 Hz), ns. */
        const val FASTEST_NS = 8_333_333L

        /** The frames a slower rate must last before the frame's length follows it. */
        const val WINDOW = 4

        /** The longest frame measured, display periods: 10 frames a second of 120. A longer interval says nothing. */
        const val LONGEST = 12

        private val displays = HashMap<Int, FramePeriod>()

        /** The frames of the display [displayId], one for all its views; none for a view in no window yet (`null`). */
        fun of(displayId: Int?, queue: HostQueue, now: () -> Long = System::nanoTime): FramePeriod? =
            displayId?.let { displays.getOrPut(it) { FramePeriod(queue, now) } }

        /** One frame of a display that refreshes [displayHz] times a second (0 or less: 60), ns. */
        fun said(displayHz: Float): Long = (1_000_000_000.0 / (if (displayHz > 0f) displayHz else 60f)).toLong()

        /** The greatest common divisor. */
        private fun common(a: Int, b: Int): Int = if (b == 0) a else common(b, a % b)
    }
}

/** What a main-thread call takes after its last `apply`, foreseen. Main thread. */
internal class CallTail {
    var foreseenNs = 0L
        private set

    /** A call took [ns] after its last `apply` returned. */
    fun took(ns: Long) {
        foreseenNs = if (ns >= foreseenNs) ns else foreseenNs - (foreseenNs - ns) / 4
    }

    companion object {
        /** The process's scenes share one measure. */
        val process = CallTail()
    }
}

/** The last main-thread calls by the time they ran, a ring. Main thread. */
internal class MainCalls {
    private val starts = LongArray(KEPT)
    private val ends = LongArray(KEPT)
    private var count = 0L

    /** A call ran from [startNs] to [endNs], after the ones before it. */
    fun ran(startNs: Long, endNs: Long) {
        val at = (count % KEPT).toInt()
        starts[at] = startNs
        ends[at] = endNs
        count++
    }

    /** How long the calls ran since [fromNs]. */
    fun since(fromNs: Long): Long {
        var sum = 0L
        for (i in count - 1 downTo maxOf(0L, count - KEPT)) {
            val at = (i % KEPT).toInt()
            if (ends[at] <= fromNs) break
            sum += ends[at] - maxOf(starts[at], fromNs)
        }
        return sum
    }

    companion object {
        /** More calls than a frame has: one is a tenth of a ms at least, a share 8 ms. */
        private const val KEPT = 128

        /** The calls of the process's loads. */
        val loads = MainCalls()
    }
}

internal class FrameShare(private val tail: CallTail = CallTail.process, private val loads: MainCalls = MainCalls.loads) {
    /** One display frame, ns. */
    var periodNs: Long = FramePeriod.FASTEST_NS
        private set
    /** A moment a display frame began; 0 before the first. */
    private var vsyncNs = 0L
    /** The calls of the scene that are no load: its playing wakes. */
    private val own = MainCalls()

    var longestCallNs = 0L
        private set
    var longestFrameNs = 0L
        private set

    /** Half a display frame, ns. */
    val wholeNs: Long get() = periodNs / 2

    /** What a call is foreseen to take after its last `apply`, ns: never more than half a share. */
    val tailNs: Long get() = minOf(tail.foreseenNs, wholeNs / 2)

    /** A call took [ns] after its last `apply` returned. */
    fun tailTook(ns: Long) = tail.took(ns)

    /**
     * A piece of work foreseen to take [foreseenNs] may begin at [nowNs] in a share that ends at [endsNs]: it and the
     * call's tail fit. The same room an `apply` leaves: a build's step and the executor's `apply` end alike.
     */
    fun fits(nowNs: Long, foreseenNs: Long, endsNs: Long): Boolean = nowNs + foreseenNs + tailNs <= endsNs

    /** The display began a frame at [frameTimeNs]; its frames are [periodNs] long. */
    fun displayFrame(frameTimeNs: Long, periodNs: Long) {
        vsyncNs = frameTimeNs
        this.periodNs = periodNs.coerceAtLeast(1L)
    }

    /** What is left at [nowNs] of the share of its frame, 0 when it is used up. */
    fun left(nowNs: Long): Long = (wholeNs - spent(begin(nowNs))).coerceAtLeast(0L)

    /** How long a call that can wait should: 0 to begin now, else until the next frame. */
    fun wait(nowNs: Long): Long = if (left(nowNs) >= wholeNs / 2) 0L else untilNextFrame(nowNs)

    fun untilNextFrame(nowNs: Long): Long = (begin(nowNs) + periodNs - nowNs).coerceAtLeast(0L)

    /** A call ran from [startNs] to [endNs]; [load]: every scene's share counts it, else this one's only (a playing wake). */
    fun charge(startNs: Long, endNs: Long, load: Boolean = true) {
        val before = spent(begin(endNs))
        (if (load) loads else own).ran(startNs, endNs)
        longestCallNs = maxOf(longestCallNs, endNs - startNs)
        longestFrameNs = maxOf(longestFrameNs, before + endNs - startNs)
    }

    /** What the calls took of the frame that began at [frame]. */
    private fun spent(frame: Long): Long = loads.since(frame) + own.since(frame)

    /** The beginning of the frame [nowNs] is in, on the grid of the last vsync. */
    private fun begin(nowNs: Long): Long = vsyncNs + Math.floorDiv(nowNs - vsyncNs, periodNs) * periodNs
}
