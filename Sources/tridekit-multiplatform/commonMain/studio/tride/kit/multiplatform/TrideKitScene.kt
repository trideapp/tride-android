/**
 * `TrideKitScene` — one Tride scene for Kotlin Multiplatform common code: the names of
 * TrideKit's `TrideKitScene` on Android and iOS, the part common code needs (clock, bindings, triggers, the
 * finger, events, state changes, render knobs, frame statistics, adaptive load). Everything else — pictures, sound,
 * scrolling — stays in the platform SDK.
 *
 * Public API: `TrideKitScene(bytes)`, `play` / `pause` / `isPlaying`, `tickOnce(dtMs)`, `reset`,
 * `availableBindings`, `setBinding` / `getBinding`, `trigger`, `pointer(phase, x, y)`, `onEvent`,
 * `onStateChange`, `setRenderOverrides`, `frameStats`, `adaptation` / `adaptationLevel` / `minFps` /
 * `minPixelScale` / `onAdaptationChange` (the adaptive-load policy), `close`; `TrideKitPlatform.isSupported`.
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

    /**
     * Lays the host's render knobs over the scene's render settings, as TrideKit's platform scene does: MSAA on
     * or off and its samples (2, 4 or 8), bloom / shadows / depth of field off (`true` keeps the scene's),
     * dynamic resolution on or off with its scales, `temporalEffects = false` for frames that do not depend on
     * the ones before (it switches dynamic resolution off too). A field left `null` keeps the scene's value;
     * `null` clears every knob. Applied at once on the view showing the scene, without a reload.
     */
    public fun setRenderOverrides(overrides: TrideKitRenderOverrides?): Unit = platform.setRenderOverrides(overrides)

    /**
     * The frames of the view the scene is shown in, counted since that view took the scene; `null` while no view
     * shows it. The counters only grow: take the difference of two reads over the window you want (the mean GPU time
     * of a frame is that of `gpuMillisTotal` over that of `gpuFramesTimed`). Lower quality
     * (`pixelScale`, `preferredFps`, the render knobs) when `framesDroppedByGpu` or `vsyncsMissed` grow, or turn
     * on dynamic resolution and let Filament do it — not on `gpuMillis` (see [TrideFrameStats]).
     */
    public fun frameStats(): TrideFrameStats? = platform.frameStats()

    /**
     * Whether and how the scene lowers its load when the device heats up or loses frames: `OFF` (the default),
     * `BALANCED`, `SHARP` or `SMOOTH`. The platform feeds the heat (Android 10+; none on the desktop: frame losses
     * only) and the view's frame losses to the runtime's policy and applies its level: the view's frame rate and
     * pixel scale (never above its `preferredFps` / `pixelScale`), the scene's costliest cloners and its noise and Curl
     * detail.
     */
    public var adaptation: TrideKitAdaptation
        get() = platform.adaptation
        set(value) { platform.adaptation = value }

    /** The app's own level (0 … 4) on the order [adaptation] names; `null` (the default) leaves it to the policy. */
    public var adaptationLevel: Int?
        get() = platform.adaptationLevel
        set(value) { platform.adaptationLevel = value }

    /** The lowest frame rate the policy goes to; `null` = no floor (it stops at 30). */
    public var minFps: Int?
        get() = platform.minFps
        set(value) { platform.minFps = value }

    /** The lowest pixel scale the policy goes to; `null` = half the screen's density, never below 1. */
    public var minPixelScale: Float?
        get() = platform.minPixelScale
        set(value) { platform.minPixelScale = value }

    /** Every change of the adaptive-load level, on the main thread with the frame that applies it. */
    public fun onAdaptationChange(handler: (TrideKitAdaptationChange) -> Unit): TrideKitSubscription =
        platform.onAdaptationChange(handler)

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
    fun setRenderOverrides(overrides: TrideKitRenderOverrides?)
    fun frameStats(): TrideFrameStats?
    var adaptation: TrideKitAdaptation
    var adaptationLevel: Int?
    var minFps: Int?
    var minPixelScale: Float?
    fun onAdaptationChange(handler: (TrideKitAdaptationChange) -> Unit): TrideKitSubscription
}

internal expect val platformSupportsScenes: Boolean

internal expect fun openPlatformScene(bytes: ByteArray): PlatformScene
