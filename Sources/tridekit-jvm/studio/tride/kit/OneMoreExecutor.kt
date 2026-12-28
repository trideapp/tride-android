/**
 * What becomes of a show whose frame executor ended: its stream was refused for good, and no packet draws any more. The
 * show gets one more, which starts from a full frame; one refused as well is the scene's problem and no third is made.
 * The next show of the scene, in this view or another, begins anew. The rule of TrideKit iOS and the web player
 * (`one-more-executor.ts`), their words too. Kept and carried out by `SceneImpl` (`streamRefused`).
 */
package studio.tride.kit

internal class OneMoreExecutor(
    /** The library's files the show was built with. */
    val assets: KitAssets?,
) {
    var allowed = true

    /** The view has shown a whole frame of the scene. */
    var shownWhole = false

    /** The executor whose end was dealt with: it says so in every answer. */
    var ended: FrameExecutor? = null

    companion object {
        const val ENDED = "the renderer refused a part of the scene's data"
    }
}
