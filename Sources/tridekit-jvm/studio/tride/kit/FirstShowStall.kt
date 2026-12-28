/**
 * `FirstShowStall` — when the app hears that the rest of a first show does not come (`scene.first-frame-stalled`):
 * once a show, as the frame executor's `stalled` rises. What to say is the executor's (`FrameExecutor.stalledProblem`).
 *
 * Non-obvious constraints:
 *   - A show begins at a load, at a reset ([newShow]) and with a full frame the core begins after the last one was whole.
 *   - A `stalled` that stays up across a new show is the old frame's, told already: the executor counts the new one's
 *     10 s from its first portion, which takes `stalled` back.
 */
package studio.tride.kit

internal class FirstShowStall {
    private var told = false
    private var stalled = false

    /** A new first show begins. */
    fun newShow() { told = false }

    /** The executor's word after an `apply`: whether the app hears it now. */
    fun tells(stalled: Boolean, ready: Boolean): Boolean {
        val rises = stalled && !ready && !this.stalled
        this.stalled = stalled
        if (ready) told = false
        if (!rises || told) return false
        told = true
        return true
    }
}
