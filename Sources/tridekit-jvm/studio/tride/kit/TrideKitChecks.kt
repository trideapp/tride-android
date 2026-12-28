/**
 * `TrideKitChecks` — marks calls that exist for checks of TrideKit itself (the parity gate, the test app,
 * tests), not for apps: an app that calls one opts in and accepts that it may change or go.
 *
 * Internal: `FaultPoints` — a read after a tick, or a build's step, made to throw by a test.
 */
package studio.tride.kit

@RequiresOptIn(message = "For checks of TrideKit itself (the parity gate, tests); not a stable API.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class TrideKitChecks

/**
 * Checks: [at] is called where a read after a tick off the main thread ([READS]), a standing scene's pack ([PACK]) or a
 * step of a build (its name) may throw, on the thread that makes it; what it throws is thrown there. `null`: nothing is asked.
 */
internal object FaultPoints {
    const val READS: String = "reads"
    const val PACK: String = "pack"

    @Volatile
    var at: ((place: String) -> Unit)? = null
}
