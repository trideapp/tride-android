/**
 * Frame statistics a host reads from its scene (`TrideKitScene.frameStats()`): what the view the scene is shown
 * in drew, what Filament skipped because the GPU was behind, how late the main thread woke the view, how often the
 * background tick was not ready, the GPU time and dynamic resolution scale Filament reports, the GPU time of each
 * frame and the core's tick time added up, and where the adaptive-load policy stands (level, reason, bottleneck:
 * `Adaptation.kt`).
 *
 * Public API: `TrideFrameStats` (the numbers). Internal: `FrameCounters` — the view's counters, one set per scene
 * shown in a view (a new view or another scene starts them at zero).
 *
 * Non-obvious constraints:
 *   - The counters only grow: a host takes the difference of two reads over the window it wants, and a second
 *     reader steals nothing.
 *   - `vsyncsMissed` counts display periods by which a frame that was due came after the vsync the render rate
 *     (`FramePacer`) would have woken it on: 50 or 45 on 60 Hz and 30 on 120 Hz are on time by construction; a view
 *     with nothing to draw counts nothing. Its period: `FramePeriod.lateNs` where the host measures frames.
 *   - `gpuMillis` is the GPU time of the last frame Filament timed at the clock the GPU ran at then: a phone's GPU
 *     clock follows the load, so the number can fall while the frame rate falls too. On the shared engine the
 *     view drawn second carries its neighbour's GPU work too: the views' numbers are not added. It is no measure
 *     of spare capacity; lower quality on `framesDroppedByGpu` (the GPU) and `vsyncsMissed` (the main thread).
 *   - `gpuFramesTimed` / `gpuMillisTotal`: the view reads Filament's frame history after each frame drawn; a frame's
 *     time arrives two or more frames late, so a window's last frames count in the next one.
 *   - Counting costs a few integer additions a frame and one read of Filament's frame history; `gpuMillis` and the
 *     scale are read when the host asks.
 */
package studio.tride.kit

/**
 * The frames of the view the scene is shown in, since that view took the scene.
 *
 * @property framesDrawn frames handed to Filament.
 * @property framesDroppedByGpu frames Filament skipped because the GPU had not finished the ones before
 *   (`Renderer.beginFrame` answered `false`); on the desktop also frames not drawn because both read-backs of the
 *   frames before were still out.
 * @property vsyncsMissed display periods by which frames that were due came late: the main thread was busy. A period
 *   is, on Android, the frame the display gives, measured as frames come (before 0.26 that of the rate it says); on
 *   the desktop that of `displayRefreshRate`. Until the measure is there a steady delay may be counted short.
 * @property stepsLate wakes that found the scene's background tick unfinished (always 0 when the scene ticks on
 *   the main thread).
 * @property gpuMillis GPU time of the last frame Filament timed (the median of its recent frames), in ms, at the
 *   clock the GPU ran at; `null` before three frames were timed or where the backend times none. Not spare
 *   capacity: a GPU that speeds its clock up under load shows a smaller number, and with several views on screen
 *   the one drawn second includes its neighbour's work (do not add the views' numbers).
 * @property targetFrameMillis the frame time the view aims at: `1000 × interval / refreshRate` of its render rate
 *   on its display, as Filament's dynamic resolution aims at it.
 * @property resolutionScaleX the share of the view's width dynamic resolution drew the last frame at; 1 when it
 *   is off.
 * @property resolutionScaleY the same for the height.
 * @property adaptationLevel the adaptive-load level the scene draws at (`TrideKitScene.adaptation`): 0 = nothing
 *   lowered, always 0 while adaptation is off.
 * @property adaptationReason why the level is what it is: `NONE` at level 0.
 * @property bottleneck the side the frame losses of the last 2 s show, as the policy last saw them; `UNSEEN` while
 *   adaptation is off (nothing is fed then) or no side loses alone.
 * @property gpuFramesTimed frames of this view Filament timed on the GPU, each once (its `FrameInfo.gpuFrameDuration`
 *   above 0).
 * @property gpuMillisTotal the GPU time of those frames added up, in ms; `null` until one was timed, and always on a
 *   backend that times none. The mean GPU time of a frame over a window is the difference of two reads over the
 *   difference of [gpuFramesTimed] (none when that is 0). The caveats of [gpuMillis] hold: the time at the clock the
 *   GPU ran at, and the view drawn second on the shared engine carries its neighbour's work.
 * @property ticks ticks of the scene's loop that reached this view: with `TrideKitTickMode.BACKGROUND` each frame the
 *   preparation thread finished and the view applied (a failed tick counts with 0 ms), with `MAIN_THREAD` each tick
 *   of a frame of the view. `tickOnce`, `advance` and `reset` are not counted.
 * @property tickMillis the time the runtime spent in those ticks, in ms, by the clock, on the thread that ran them.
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

/** The counters of one scene in one view (main thread). */
internal class FrameCounters {
    var framesDrawn = 0L
        private set
    var framesDroppedByGpu = 0L
        private set
    var vsyncsMissed = 0L
        private set
    var stepsLate = 0L
        private set
    var gpuFramesTimed = 0L
        private set
    var gpuNanosTotal = 0L
        private set
    var ticks = 0L
        private set
    var tickNanos = 0L
        private set

    /** The Renderer the cursor's frame numbers belong to, and the newest frame seen (-1 = none yet). */
    private var gpuRenderer: Any? = null
    private var gpuCursor = -1L

    /** A frame was due on a wake that came [lateVsyncs] display periods after its vsync (`FramePacer.lateVsyncs`). */
    fun frameDue(lateVsyncs: Int) {
        if (lateVsyncs > 0) vsyncsMissed += lateVsyncs
    }

    /** Filament's answer to `beginFrame`: drawn, or skipped because the GPU was behind. */
    fun frameBegun(drawn: Boolean) {
        if (drawn) framesDrawn++ else framesDroppedByGpu++
    }

    /** A wake found the background tick unfinished. */
    fun stepLate() {
        stepsLate++
    }

    /** A tick of the scene's loop reached the view; the runtime spent [nanos] in it. */
    fun ticked(nanos: Long) {
        ticks++
        tickNanos += nanos
    }

    /**
     * A Renderer's frame history, newest first: [n] entries, frame [ids] and their GPU time in ns ([gpuNanos], 0 or
     * less = not timed). Frame numbers are the Renderer's own: the first history of these counters or of another
     * [renderer] sets the cursor to its newest frame and adds nothing (its frames came before); then each frame past
     * the cursor adds once if it was timed. Filament keeps the frames it finished, in order, up to 16: read after
     * every frame drawn, none is missed.
     */
    fun gpuFrames(renderer: Any, ids: IntArray, gpuNanos: LongArray, n: Int) {
        var newest = gpuCursor
        if (renderer !== gpuRenderer) {
            gpuRenderer = renderer
            newest = -1L
            for (i in 0 until n) newest = maxOf(newest, ids[i].toLong())
            gpuCursor = newest
            return
        }
        for (i in 0 until n) {
            val id = ids[i].toLong()
            if (id <= gpuCursor) continue
            newest = maxOf(newest, id)
            if (gpuNanos[i] > 0) {
                gpuFramesTimed++
                gpuNanosTotal += gpuNanos[i]
            }
        }
        gpuCursor = newest
    }

    fun reset() {
        framesDrawn = 0L
        framesDroppedByGpu = 0L
        vsyncsMissed = 0L
        stepsLate = 0L
        gpuFramesTimed = 0L
        gpuNanosTotal = 0L
        ticks = 0L
        tickNanos = 0L
        gpuRenderer = null
        gpuCursor = -1L
    }
}
