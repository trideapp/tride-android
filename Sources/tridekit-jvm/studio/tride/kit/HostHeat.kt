/**
 * The device's heat on the desktop JVM for the adaptive-load policy: none — the JVM has no thermal
 * API, so `hostHeat()` answers `UNKNOWN` and the policy sees frame losses only; said once in the log.
 */
package studio.tride.kit

import studio.tride.core.TrideHeat

internal fun hostHeat(): TrideHeat {
    TrideLog.warningOnce(TrideLog.KIT) {
        "adaptation: no thermal signal on the desktop JVM - the scene lowers its load on frame losses only"
    }
    return TrideHeat.UNKNOWN
}
