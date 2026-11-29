/**
 * `TrideKitScene` — one Tride scene for Kotlin Multiplatform common code: the names of
 * TrideKit's `TrideKitScene` on Android and iOS, the part common code needs (clock, bindings, triggers, the
 * finger, events, state changes). Everything else — pictures, sound, scrolling, render knobs — stays in the
 * platform SDK.
 *
 * Public API: `TrideKitScene(bytes)`, `play` / `pause` / `isPlaying`, `tickOnce(dtMs)`, `reset`,
 * `availableBindings`, `setBinding` / `getBinding`, `trigger`, `pointer(phase, x, y)`, `onEvent`,
 * `onStateChange`, `close`; `TrideKitPlatform.isSupported`.
 *
 * Non-obvious constraints:
 *   - Main thread only, as both platforms require.
 *   - A target that does not draw scenes (a desktop other than windows-x64 / macos-arm64, Windows without
 *     Vulkan) throws `TrideUnsupportedPlatformException` from the constructor — check
 *     `TrideKitPlatform.isSupported` first, or treat it as a file that did not load.
 *   - A scene is closed after its `TrideSceneView` is released.
 */
package studio.tride.kit.multiplatform

/** Whether this target draws Tride scenes: `true` on Android, windows-x64 (with Vulkan) and macos-arm64. */
public object TrideKitPlatform {
    public val isSupported: Boolean get() = platformSupportsScenes
}

/** Thrown by `TrideKitScene(bytes)` on a target that does not draw scenes. */
public class TrideUnsupportedPlatformException(message: String) : Exception(message)

/**
 * A `.trd` scene: throws on a broken file, a file from a newer editor, or a target that does not draw scenes
 * (`TrideUnsupportedPlatformException`).
 */
public class TrideKitScene(bytes: ByteArray) : AutoCloseable {
    internal val platform: PlatformScene = openPlatformScene(bytes)

    /** Whether the scene's clock runs: while it does, its view steps the scene on every display frame. */
    public val isPlaying: Boolean get() = platform.isPlaying

    public fun play(): Unit = platform.play()

    public fun pause(): Unit = platform.pause()

    /** One step by hand, e.g. `tickOnce(0f)` while paused to apply new values. */
    public fun tickOnce(dtMs: Float): Unit = platform.tickOnce(dtMs)

    /** Back to the scene's start: initial states, declared defaults, authored poses. */
    public fun reset(): Unit = platform.reset()

    /** What the scene declares. */
    public fun availableBindings(): List<TrideKitBinding> = platform.availableBindings()

    /** Writes a value; a name the scene does not declare or a value of the wrong kind throws. */
    public fun setBinding(name: String, value: TrideValue): Unit = platform.setBinding(name, value)

    public fun getBinding(name: String): TrideValue = platform.getBinding(name)

    /** Fires a trigger (a one-shot signal). */
    public fun trigger(name: String): Unit = platform.trigger(name)

    /** A finger the app hands to the scene, in dp (iOS points) from the view's top-left corner. */
    public fun pointer(phase: TridePointerPhase, x: Float, y: Float): Unit = platform.pointer(phase, x, y)

    /** The scene's events, on the main thread after the frame they happened in. */
    public fun onEvent(handler: (TrideKitEvent) -> Unit): TrideKitSubscription = platform.onEvent(handler)

    /** State transitions per layer, on the main thread after the frame they happened in. */
    public fun onStateChange(handler: (TrideKitStateChange) -> Unit): TrideKitSubscription =
        platform.onStateChange(handler)

    /** Releases the runtime — after the scene's view is gone. */
    override fun close(): Unit = platform.close()
}

/** What a target does with a scene: the platform SDK behind `TrideKitScene`. */
internal interface PlatformScene : AutoCloseable {
    val isPlaying: Boolean
    fun play()
    fun pause()
    fun tickOnce(dtMs: Float)
    fun reset()
    fun availableBindings(): List<TrideKitBinding>
    fun setBinding(name: String, value: TrideValue)
    fun getBinding(name: String): TrideValue
    fun trigger(name: String)
    fun pointer(phase: TridePointerPhase, x: Float, y: Float)
    fun onEvent(handler: (TrideKitEvent) -> Unit): TrideKitSubscription
    fun onStateChange(handler: (TrideKitStateChange) -> Unit): TrideKitSubscription
}

internal expect val platformSupportsScenes: Boolean

internal expect fun openPlatformScene(bytes: ByteArray): PlatformScene
