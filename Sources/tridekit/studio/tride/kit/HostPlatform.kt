/**
 * The Android side of the shared bridge's seams (`HostSeams.kt`): the main `Looper`, a display-priority
 * `HandlerThread` for the scene's preparation, Logcat, the app's `AssetManager`, the ABIs the device runs.
 *
 * Public API (internal): `mainQueue`, `isMainThread()`, `preparationQueue(name)`, `hostLogLine`,
 * `hostDebugPinned`, `runtimeUnavailable`, `loadHostNatives`, `fallbackBackend`, `filamentVersion`, `AndroidKitAssets`; `isEmulator()` lives with
 * the view (`FilamentSurfaceView.kt`).
 *
 * Non-obvious constraints:
 *   - Behaviour is the one TrideKit-Android had before the bridge was shared: the same `Handler` calls, the
 *     same priorities, the same Logcat priorities and tags, the same message for a missing runtime.
 */
package studio.tride.kit

import android.content.res.AssetManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import com.google.android.filament.Engine

/** A `Handler` as a [HostQueue]. */
private class HandlerQueue(private val handler: Handler) : HostQueue {
    override fun post(job: Runnable): Boolean = handler.post(job)

    override fun postDelayed(job: Runnable, delayMs: Long): Boolean = handler.postDelayed(job, delayMs)

    override fun removeCallbacks(job: Runnable) = handler.removeCallbacks(job)
}

/** The main thread's queue. */
internal val mainQueue: HostQueue by lazy { HandlerQueue(Handler(Looper.getMainLooper())) }

internal fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

/** A new thread [name] at display priority, and its queue. */
internal fun preparationQueue(name: String): HostQueue {
    val thread = HandlerThread(name, Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    return HandlerQueue(Handler(thread.looper))
}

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

/** The Filament version TrideKit was built with. */
internal val filamentVersion: String get() = BuildConfig.FILAMENT_VERSION

/** The AAR's assets (`assets/tride/…`). */
internal class AndroidKitAssets(private val assets: AssetManager) : KitAssets {
    override fun read(path: String): ByteArray? = try { assets.open(path).use { it.readBytes() } } catch (e: Exception) { null }
}
