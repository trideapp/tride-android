/**
 * The Android side of the shared bridge's seams (`HostSeams.kt`): the main `Looper`, a display-priority
 * `HandlerThread` for the scene's preparation, a default-priority one for its build, Logcat, the app's `AssetManager`, the ABIs the device runs.
 *
 * Public API (internal): `mainQueue`, `vsyncQueue`, `isMainThread()`, `preparationQueue(name)`, `buildQueue(name)`, `answersThread(name, job)`, `hostLogLine`,
 * `hostDebugPinned`, `runtimeUnavailable`, `loadHostNatives`, `fallbackBackend`, `hostEngineOptions`, `hostKeepsPipelines`,
 * `hostPipelinesUnsaved`, `hostDestroySwapChain`, `hostReleaseWindow`, `filamentVersion`, `AndroidKitAssets`; `rememberHostContext` (the first view); `isEmulator()` lives with the view
 * (`FilamentSurfaceView.kt`).
 *
 * Non-obvious constraints:
 *   - Behaviour is the one TrideKit-Android had before the bridge was shared: the same `Handler` calls, the
 *     same priorities, the same Logcat priorities and tags, the same message for a missing runtime.
 */
package studio.tride.kit

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.util.Log
import com.google.android.filament.Engine
import com.google.android.filament.SwapChain
import java.io.File

/** A `Handler` as a [HostQueue]. */
private class HandlerQueue(private val handler: Handler) : HostQueue {
    override fun post(job: Runnable): Boolean = handler.post(job)

    override fun postDelayed(job: Runnable, delayMs: Long): Boolean = handler.postDelayed(job, delayMs)

    override fun removeCallbacks(job: Runnable) = handler.removeCallbacks(job)
}

/** The main thread's queue. */
internal val mainQueue: HostQueue by lazy { HandlerQueue(Handler(Looper.getMainLooper())) }

/**
 * The main thread's queue whose jobs run in the order they are due with the vsyncs `Choreographer` hands over: a pending
 * layout holds a plain message back until the next frame (its sync barrier), an asynchronous one it does not.
 */
internal val vsyncQueue: HostQueue by lazy {
    val handler = Handler(Looper.getMainLooper())
    object : HostQueue {
        override fun post(job: Runnable): Boolean = postDelayed(job, 0L)

        override fun postDelayed(job: Runnable, delayMs: Long): Boolean =
            handler.sendMessageDelayed(Message.obtain(handler, job).apply { isAsynchronous = true }, delayMs)

        override fun removeCallbacks(job: Runnable) = handler.removeCallbacks(job)
    }
}

internal fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

/** A new thread [name] at display priority, and its queue. */
internal fun preparationQueue(name: String): HostQueue {
    val thread = HandlerThread(name, Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    return HandlerQueue(Handler(thread.looper))
}

/** A new thread [name] below display priority (a scene's build yields to the frames' ticks), and its queue. */
internal fun buildQueue(name: String): HostQueue {
    val thread = HandlerThread(name, Process.THREAD_PRIORITY_DEFAULT).apply { start() }
    return HandlerQueue(Handler(thread.looper))
}

/**
 * A new daemon thread [name] for [job], the lowest priority of the app's own CPU share: waking, it does not take the main
 * thread's core. At `THREAD_PRIORITY_BACKGROUND` itself Android moves a thread to the small cores and a decode takes longer.
 */
internal fun answersThread(name: String, job: Runnable): Thread = Thread({
    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_MORE_FAVORABLE)
    job.run()
}, name).apply { isDaemon = true }

/** One line to Logcat. */
internal fun hostLogLine(level: TrideKitLogLevel, tag: String, message: String) {
    val priority = when (level) {
        TrideKitLogLevel.OFF -> return
        TrideKitLogLevel.ERROR -> Log.ERROR
        TrideKitLogLevel.WARNING -> Log.WARN
        TrideKitLogLevel.INFO -> Log.INFO
        TrideKitLogLevel.DEBUG -> Log.DEBUG
    }
    Log.println(priority, tag, message)
}

/** `setprop log.tag.<tag> DEBUG` is set. */
internal fun hostDebugPinned(tag: String): Boolean = try {
    Log.isLoggable(tag, Log.DEBUG)
} catch (_: RuntimeException) {
    false // a JVM without Android's Log (unit tests)
}

/** The ABIs `libtride_ffi.so` is built for. */
private val SUPPORTED_ABIS = listOf("arm64-v8a", "x86_64")

/** The runtime's library did not load: the device's ABIs against the ones TrideKit ships. */
internal fun runtimeUnavailable(error: LinkageError): IllegalStateException = IllegalStateException(
    "Tride runtime is not available for this device (ABIs ${Build.SUPPORTED_ABIS.orEmpty().joinToString()}): " +
        "TrideKit ships ${SUPPORTED_ABIS.joinToString()} — set ndk.abiFilters to these in the app module",
    error,
)

/** Nothing to load ahead: the core's `.so` and Filament's load themselves (JNA, `System.loadLibrary`). */
internal fun loadHostNatives() = Unit

/** A Vulkan engine that cannot be made falls back to OpenGL ES. */
internal val fallbackBackend: Engine.Backend? = Engine.Backend.OPENGL

/** The file a Vulkan engine keeps its pipeline cache in across runs, once a view gave the app's cache. */
@Volatile private var pipelineCacheFile: File? = null

/**
 * The app's cache directory, from the first view, before its engine is made. Named without touching the disk
 * (`Context.getCacheDir` checks and makes it: a StrictMode disk violation on the main thread): Android's
 * `dataDir/cache`. Filament makes the directory when it first writes the file.
 */
internal fun rememberHostContext(context: Context) {
    if (pipelineCacheFile == null) pipelineCacheFile = pipelineCachePath(context)
    rememberPowerManager(context)
}

/** `cacheDir/tride/vk-pipeline-cache.bin` of the app, without a disk access. */
internal fun pipelineCachePath(context: Context): File? =
    context.applicationContext.applicationInfo.dataDir?.let { File(File(File(it, "cache"), "tride"), "vk-pipeline-cache.bin") }

private fun pipelineCacheFor(backend: Engine.Backend): File? = pipelineCacheFile?.takeIf { backend == Engine.Backend.VULKAN }

/** What this platform adds to an engine it makes: a Vulkan engine keeps its pipelines in a file. */
internal fun hostEngineOptions(builder: Engine.Builder, backend: Engine.Backend) {
    pipelineCacheFor(backend)?.let { builder.pipelineCacheFile(it.path) }
}

/** An engine of [backend] made now keeps its pipelines across runs ([hostEngineOptions]). */
internal fun hostKeepsPipelines(backend: Engine.Backend): Boolean = pipelineCacheFor(backend) != null

/** The process's Vulkan engine has pipelines its file does not hold yet, as of the driver's last collection. */
internal fun hostPipelinesUnsaved(): Boolean = Engine.isPipelineCacheUnsaved()

/**
 * [swapChain] destroyed; the reference to its window that Filament took when it was made comes back (0 for none):
 * Filament keeps it otherwise, and the window, its buffers and a sync fence's descriptor with it, for good.
 */
internal fun hostDestroySwapChain(engine: Engine, swapChain: SwapChain): Long = engine.destroySwapChainKeepingWindow(swapChain)

/** A window reference [hostDestroySwapChain] handed over, given back once the driver is past the destroy. */
internal fun hostReleaseWindow(window: Long) = Engine.releaseNativeWindow(window)

/** The Filament version TrideKit was built with. */
internal val filamentVersion: String get() = BuildConfig.FILAMENT_VERSION

/** The AAR's assets (`assets/tride/…`). */
internal class AndroidKitAssets(private val assets: AssetManager) : KitAssets {
    override fun read(path: String): ByteArray? = try { assets.open(path).use { it.readBytes() } } catch (e: Exception) { null }

    override fun names(folder: String): Set<String>? = try { assets.list(folder)?.toSet() } catch (e: Exception) { null }
}
