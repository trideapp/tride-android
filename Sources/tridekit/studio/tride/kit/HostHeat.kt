/**
 * The device's heat on Android for the adaptive-load policy: `hostHeat()`, the seam
 * `SceneAdaptation` reads; `rememberPowerManager` (the first view's context, `rememberHostContext`).
 *
 * Non-obvious constraints:
 *   - API 30+: `PowerManager.getThermalHeadroom(10)` (the forecast 10 s ahead), at most once every 10 s per process
 *     (ADPF: older devices answer NaN more often), mapped by the thresholds of API 35
 *     (`thermalHeadroomThresholds`: light → Fair, moderate → Serious, severe → Critical), else 0.85 / 0.95 / 1.0.
 *     The thermal status (API 29+) only confirms: the heat is the higher of the two (on a Galaxy S21 the status
 *     stayed 0 while the frequency caps already cut).
 *   - API 29: the status alone. API 24–28 and no view yet: `UNKNOWN` — the policy sees frame losses only; said
 *     once in the log.
 *   - The 10 s throttle reads `SystemClock.elapsedRealtime` (the OS's rate limit is wall time); the policy's own
 *     clocks stay the scene's steps.
 */
package studio.tride.kit

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import studio.tride.core.TrideHeat

/** The process's `PowerManager`, from the first view. */
@Volatile private var powerManager: PowerManager? = null

internal fun rememberPowerManager(context: Context) {
    if (powerManager == null) powerManager = context.applicationContext.getSystemService(PowerManager::class.java)
}

/** The process's last headroom reading, its heat and when it was read. */
private object Headroom {
    var readAtMs = Long.MIN_VALUE
    var heat = TrideHeat.UNKNOWN
}

private const val HEADROOM_EVERY_MS = 10_000L

/** The device's heat now. */
internal fun hostHeat(): TrideHeat {
    val power = powerManager
    if (power == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        TrideLog.warningOnce(TrideLog.KIT) {
            "adaptation: no thermal signal on this device (Android ${Build.VERSION.SDK_INT}, below 10, or no view yet) - " +
                "the scene lowers its load on frame losses only"
        }
        return TrideHeat.UNKNOWN
    }
    val status = statusHeat(power.currentThermalStatus)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return status
    return maxOf(headroomHeat(power), status)
}

/** The headroom's heat, read again once [HEADROOM_EVERY_MS] passed; a NaN reading keeps the last. */
@RequiresApi(Build.VERSION_CODES.R)
private fun headroomHeat(power: PowerManager): TrideHeat = synchronized(Headroom) {
    val now = SystemClock.elapsedRealtime()
    if (Headroom.readAtMs == Long.MIN_VALUE || now - Headroom.readAtMs >= HEADROOM_EVERY_MS) {
        Headroom.readAtMs = now
        val headroom = power.getThermalHeadroom(10)
        if (!headroom.isNaN()) Headroom.heat = headroomToHeat(headroom, thresholds(power))
    }
    Headroom.heat
}

/** The headroom at which Fair, Serious and Critical begin. */
private fun thresholds(power: PowerManager): FloatArray {
    val defaults = floatArrayOf(0.85f, 0.95f, 1.0f)
    if (Build.VERSION.SDK_INT < 35) return defaults
    val map = power.thermalHeadroomThresholds
    return floatArrayOf(
        map[PowerManager.THERMAL_STATUS_LIGHT] ?: defaults[0],
        map[PowerManager.THERMAL_STATUS_MODERATE] ?: defaults[1],
        map[PowerManager.THERMAL_STATUS_SEVERE] ?: defaults[2],
    )
}

/** A headroom reading on [thresholds] (Fair, Serious, Critical). */
internal fun headroomToHeat(headroom: Float, thresholds: FloatArray): TrideHeat = when {
    headroom >= thresholds[2] -> TrideHeat.CRITICAL
    headroom >= thresholds[1] -> TrideHeat.SERIOUS
    headroom >= thresholds[0] -> TrideHeat.FAIR
    else -> TrideHeat.NOMINAL
}

/** A thermal status as heat, on the headroom's scale: light Fair, moderate Serious, severe and above Critical. */
internal fun statusHeat(status: Int): TrideHeat = when {
    status >= PowerManager.THERMAL_STATUS_SEVERE -> TrideHeat.CRITICAL
    status >= PowerManager.THERMAL_STATUS_MODERATE -> TrideHeat.SERIOUS
    status >= PowerManager.THERMAL_STATUS_LIGHT -> TrideHeat.FAIR
    else -> TrideHeat.NOMINAL
}
