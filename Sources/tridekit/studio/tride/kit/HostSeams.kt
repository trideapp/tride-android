/**
 * What the shared bridge (this source folder, compiled into the Android AAR and the desktop JVM jar)
 * asks of its platform: the main thread's queue, the preparation and build threads, the log, the library's own assets.
 *
 * Public API (internal):
 *   - `HostQueue` — a thread's job queue (`post`, `postDelayed`, `removeCallbacks`; Android: a `Handler`).
 *   - `KitAssets` — the library's packaged files by path (`tride/materials/…`, `tride/ibl/…`), and a folder's names
 *     where the platform lists them without reading a byte (Android's `AssetManager.list`).
 *   - Each platform's `HostPlatform.kt` defines, with these exact names: `mainQueue`, `isMainThread()`,
 *     `preparationQueue(name)`, `buildQueue(name)` (below the preparation thread's priority),
 *     `answersThread(name, job)` (a daemon below the main thread's priority), `hostLogLine(level, tag, message)`, `hostDebugPinned(tag)`,
 *     `runtimeUnavailable(error)`, `isEmulator()`, `filamentVersion`, `loadHostNatives()` (before the core or
 *     Filament is touched), `fallbackBackend` (the engine a failed backend falls back to, or none),
 *     `hostEngineOptions(builder, backend)` and `hostKeepsPipelines(backend)` (what the platform adds to an engine it
 *     makes: Android's Vulkan pipeline cache file), `hostPipelinesUnsaved()` (pipelines wait for that file's write),
 *     `hostDestroySwapChain(engine, swapChain)` (the window reference
 *     the destroyed swap chain held, or 0) and `hostReleaseWindow(window)`; and its own `HostImageDecoder` and
 *     `hostHeat()` (`HostHeat.kt`: the device's heat for the adaptive-load policy, `UNKNOWN` where there is none).
 *
 * Non-obvious constraints:
 *   - The seams carry no logic of the bridge: a decision taken on one platform only is a seam's answer (the
 *     emulator), never a branch in shared code (R-SingleRustCore, R-NoSpecialCases).
 */
package studio.tride.kit

/** A thread's queue of jobs: the same job object is what [removeCallbacks] takes back. */
internal interface HostQueue {
    fun post(job: Runnable): Boolean

    fun postDelayed(job: Runnable, delayMs: Long): Boolean

    fun removeCallbacks(job: Runnable)
}

/** The library's packaged files: `null` = not there (or unreadable). */
internal fun interface KitAssets {
    fun read(path: String): ByteArray?

    /** The file names in [folder], listed without reading them; `null` where the platform cannot list. */
    fun names(folder: String): Set<String>? = null
}
