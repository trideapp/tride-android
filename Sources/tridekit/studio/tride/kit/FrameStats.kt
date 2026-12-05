/**
 * Frame statistics a host reads from its scene (`TrideKitScene.frameStats()`): what the view the scene is shown
 * in drew, what Filament skipped because the GPU was behind, how late the main thread woke the view, how often the
 * background tick was not ready, and the GPU time and dynamic resolution scale Filament reports.
 *
 * Public API: `TrideFrameStats` (the numbers). Internal: `FrameCounters` — the view's counters, one set per scene
 * shown in a view (a new view or another scene starts them at zero).
 *
 * Non-obvious constraints:
 *   - The counters only grow: a host takes the difference of two reads over the window it wants, and a second
 *     reader steals nothing.
 *   - `vsyncsMissed` counts display periods by which a frame that was due came after the vsync the render rate
 *     (`FramePacer`) would have woken it on: a rate that does not divide the screen's (50 or 45 on 60 Hz) and a
 *     low rate (30 on 120 Hz) are on time by construction; a view with nothing to draw counts nothing.
 *   - `gpuMillis` is the GPU time of the last frame Filament timed at the clock the GPU ran at then: a phone's GPU
 *     clock follows the load, so the number can fall while the frame rate falls too. On the shared engine the
 *     view drawn second carries its neighbour's GPU work too: the views' numbers are not added. It is no measure
 *     of spare capacity; lower quality on `framesDroppedByGpu` (the GPU) and `vsyncsMissed` (the main thread).
 *   - Counting costs a few integer additions a frame; the GPU time and the scale are read when the host asks.
 */
package studio.tride.kit

/**
 * The frames of the view the scene is shown in, since that view took the scene.
 *
 * @property framesDrawn frames handed to Filament.
 * @property framesDroppedByGpu frames Filament skipped because the GPU had not finished the ones before
 *   (`Renderer.beginFrame` answered `false`); on the desktop also frames not drawn because both read-backs of the
 *   frames before were still out.
 * @property vsyncsMissed display periods by which frames that were due came late: the main thread was busy.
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

    fun reset() {
        framesDrawn = 0L
        framesDroppedByGpu = 0L
        vsyncsMissed = 0L
        stepsLate = 0L
    }
}
