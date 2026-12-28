/**
 * The desktop JVM side of the shared bridge's seams (`HostSeams.kt`): the AWT event thread as the
 * main thread (Compose Desktop's UI thread), one daemon thread for the scene's preparation and one for its build,
 * java.util.logging,
 * the jar's own resources.
 *
 * Public API (internal): `mainQueue`, `isMainThread()`, `preparationQueue(name)`, `buildQueue(name)`, `answersThread(name, job)`, `hostLogLine`,
 * `hostDebugPinned`, `runtimeUnavailable`, `isEmulator()`, `loadHostNatives`, `fallbackBackend`, `hostEngineOptions`,
 * `hostKeepsPipelines`, `hostPipelinesUnsaved`, `hostDestroySwapChain`, `hostReleaseWindow`, `desktopBackend`, `filamentVersion`, `ResourceKitAssets`.
 *
 * Non-obvious constraints:
 *   - `mainQueue` runs jobs on the AWT event thread through `javax.swing.Timer`s, so `removeCallbacks` takes back
 *     every pending run of the same job object, as Android's `Handler` does.
 *   - `-Dlog.tag.tride=DEBUG` pins the log at `DEBUG` (Android: `setprop log.tag.tride DEBUG`).
 *   - `TrideKitLog.level` decides what is written; a line it lets through goes to `java.util.logging` at `INFO` or
 *     above (`DEBUG` lines as `INFO`), so the default console handler (`INFO`) shows it.
 */
package studio.tride.kit

import com.google.android.filament.Engine
import com.google.android.filament.SwapChain
import java.awt.EventQueue
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.swing.Timer

/** The AWT event thread's queue. */
private object EventThreadQueue : HostQueue {
    private val pending = IdentityHashMap<Runnable, MutableList<Timer>>()

    override fun post(job: Runnable): Boolean = postDelayed(job, 0)

    override fun postDelayed(job: Runnable, delayMs: Long): Boolean {
        val timer = Timer(delayMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), null)
        timer.isRepeats = false
        timer.addActionListener {
            synchronized(pending) { pending[job]?.let { it.remove(timer); if (it.isEmpty()) pending.remove(job) } }
            job.run()
        }
        synchronized(pending) { pending.getOrPut(job) { ArrayList() } += timer }
        timer.start()
        return true
    }

    override fun removeCallbacks(job: Runnable) {
        val timers = synchronized(pending) { pending.remove(job) } ?: return
        for (t in timers) t.stop()
    }
}

/** The main (UI) thread's queue: the AWT event thread. */
internal val mainQueue: HostQueue get() = EventThreadQueue

internal fun isMainThread(): Boolean = EventQueue.isDispatchThread()

/** A single daemon thread [name] above normal priority (Android: display priority), and its queue. */
internal fun preparationQueue(name: String): HostQueue = daemonQueue(name, Thread.NORM_PRIORITY + 2)

/** A single daemon thread [name] at normal priority (below the preparation thread's), and its queue. */
internal fun buildQueue(name: String): HostQueue = daemonQueue(name, Thread.NORM_PRIORITY)

/** A new daemon thread [name] for [job], below the build thread's priority. */
internal fun answersThread(name: String, job: Runnable): Thread =
    Thread(job, name).apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }

private fun daemonQueue(name: String, threadPriority: Int): HostQueue {
    val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, name).apply { isDaemon = true; priority = threadPriority }
    }
    return object : HostQueue {
        private val pending = IdentityHashMap<Runnable, MutableList<ScheduledFuture<*>>>()

        override fun post(job: Runnable): Boolean = postDelayed(job, 0)

        override fun postDelayed(job: Runnable, delayMs: Long): Boolean {
            val future = executor.schedule({
                synchronized(pending) { pending.remove(job) }
                job.run()
            }, delayMs, TimeUnit.MILLISECONDS)
            synchronized(pending) { pending.getOrPut(job) { ArrayList() } += future }
            return true
        }

        override fun removeCallbacks(job: Runnable) {
            val futures = synchronized(pending) { pending.remove(job) } ?: return
            for (f in futures) f.cancel(false)
        }
    }
}

/** One line to java.util.logging, under the tag's logger. */
internal fun hostLogLine(level: TrideKitLogLevel, tag: String, message: String) {
    val jul = when (level) {
        TrideKitLogLevel.OFF -> return
        TrideKitLogLevel.ERROR -> Level.SEVERE
        TrideKitLogLevel.WARNING -> Level.WARNING
        // TrideKit's own level already chose the line: FINE would be dropped by the default handler.
        TrideKitLogLevel.INFO, TrideKitLogLevel.DEBUG -> Level.INFO
    }
    Logger.getLogger(tag).log(jul, message)
}

/** `-Dlog.tag.<tag>=DEBUG` is set. */
internal fun hostDebugPinned(tag: String): Boolean = System.getProperty("log.tag.$tag").equals("DEBUG", ignoreCase = true)

/** The native library did not load: this OS and architecture against the ones TrideKit for desktop ships. */
internal fun runtimeUnavailable(error: LinkageError): IllegalStateException = IllegalStateException(
    "Tride's native library is not available on ${System.getProperty("os.name")} ${System.getProperty("os.arch")}: " +
        "TrideKit for desktop ships ${DesktopNatives.SHIPPED.joinToString()} — check TrideKitPlatform.isSupported first",
    error,
)

/** No desktop is an emulator: the Android emulator's GL workarounds never apply here. */
internal fun isEmulator(): Boolean = false

/** The one native library (Filament's JNI and the core), before either is touched. */
internal fun loadHostNatives() {
    DesktopNatives.load()
}

/** No fallback: the desktop library carries one backend (Windows: Vulkan, macOS: Metal); OpenGL is not built. */
internal val fallbackBackend: Engine.Backend? = null

/** Nothing added to an engine on the desktop: the pipeline cache file is Android's. */
internal val hostEngineOptions: (Engine.Builder, Engine.Backend) -> Unit = { _, _ -> }

/** No engine keeps its pipelines across runs on the desktop. */
internal val hostKeepsPipelines: (Engine.Backend) -> Boolean = { _ -> false }

/** No pipeline cache file on the desktop: nothing waits for a write. */
internal val hostPipelinesUnsaved: () -> Boolean = { false }

/** [swapChain] destroyed; a desktop swap chain has no window (headless), so no reference comes back. */
internal fun hostDestroySwapChain(engine: Engine, swapChain: SwapChain): Long {
    engine.destroySwapChain(swapChain)
    return 0L
}

/** Nothing to give back on the desktop ([hostDestroySwapChain] hands over none). */
internal val hostReleaseWindow: (Long) -> Unit = { _ -> }

/** The backend this desktop library carries. */
internal val desktopBackend: Engine.Backend
    get() = if (DesktopNatives.platform?.startsWith("windows") == true) Engine.Backend.VULKAN else Engine.Backend.METAL

/** The Filament version TrideKit was built with. */
internal val filamentVersion: String get() = FILAMENT_VERSION

/**
 * The jar's resources: `tride/ibl/…` as they are, `tride/materials/<name>.filamat` from the folder of [backend]'s
 * packages (`tride/materials/vulkan/`: Android's, `-a vulkan`; `tride/materials/metal/`: iOS's, `-a metal`).
 */
internal class ResourceKitAssets(private val backend: Engine.Backend) : KitAssets {
    override fun read(path: String): ByteArray? {
        val resource = if (path.startsWith(MATERIALS)) "$MATERIALS${backend.name.lowercase()}/${path.removePrefix(MATERIALS)}" else path
        return ResourceKitAssets::class.java.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
    }

    private companion object {
        const val MATERIALS = "tride/materials/"
    }
}
