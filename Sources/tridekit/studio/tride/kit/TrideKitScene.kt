/**
 * `TrideKitScene` on Android — a `.trd` scene for an Android app: load it from its bytes, show it in a
 * `FilamentSurfaceView`, write its inputs and hear its events, states and diagnostics after the frame that
 * shows them. Every call goes to the scene's one implementation (`SceneImpl`, shared with the desktop JVM);
 * Android adds sound through Media3 and pictures from a `Bitmap` or a `Uri`.
 *
 * Public API: `TrideKitScene(trdBytes)`, `buildInfo`, `defaultTickMode`, `DEFAULT_AUDIO_INPUT`; play / pause /
 * `tickOnce` / `reset` / `advance` / `close`; inputs and bindings (`setInputs`, `setBinding`, `trigger`, …),
 * layers, `onEvent` / `onStateChange` / `onDiagnostic`, `setViewport` / `pointer` / `pick`, `bindInput` /
 * `scroll`, render knobs, pictures (`setImage`, `imageLoading`, `clearImage`), sound (`attachAudioTrack`,
 * `attachAudioTap`, `detachAudio`), the adaptive-load policy (`adaptation`, `adaptationLevel`, `minFps`,
 * `minPixelScale`, `onAdaptationChange`), checks (opt-in `TrideKitChecks`). The words of each call are on it.
 *
 * Non-obvious constraints:
 *   - The calls shared with the desktop are the same text in `tridekit-jvm`'s `TrideKitScene`
 *     (`TrideKitSceneFacadeTest`); behaviour lives in `SceneImpl`, never here.
 *   - Members as in 0.21.0, so Kotlin and Java apps built against it keep compiling and linking.
 */
package studio.tride.kit

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.MainThread
import studio.tride.core.TrideBoundInput
import studio.tride.core.TrideDragAxes
import studio.tride.core.TrideInputMapping
import studio.tride.core.TrideInputSource
import studio.tride.core.TridePointerPhase
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideRenderSettings
import studio.tride.core.TrideValue

public class TrideKitScene(trdBytes: ByteArray) : AutoCloseable {
    // ---- The calls both platforms share: the same text in tridekit and tridekit-jvm (TrideKitSceneFacadeTest). ----

    /** The scene's implementation, shared by both platforms; every call below goes to it. */
    internal val impl: SceneImpl = SceneImpl.load(trdBytes)

    public companion object {
        /** The input a scene hears when the app names none: its probes are `audio.music.<probe>`. */
        public const val DEFAULT_AUDIO_INPUT: String = SceneImpl.DEFAULT_AUDIO_INPUT

        /**
         * Which Tride runtime this app carries: its release version, the commit it was built from (empty
         * in a local build) and the `.trd` format it reads. No scene needed — the runtime library answers.
         */
        @JvmStatic
        public val buildInfo: TrideKitBuildInfo get() = SceneImpl.buildInfo

        /**
         * The tick mode of every scene made from now on: [TrideKitTickMode.BACKGROUND] by default. One line takes an
         * app back to the main-thread tick — `TrideKitScene.defaultTickMode = TrideKitTickMode.MAIN_THREAD` before
         * the first scene loads; the switch stays until a later release removes it and says so in its notes.
         */
        @JvmStatic
        public var defaultTickMode: TrideKitTickMode
            get() = SceneImpl.defaultTickMode
            set(value) { SceneImpl.defaultTickMode = value }
    }

    /** The scene ticks with the view's frames ([play]); `false` after [pause] and [close]. */
    public val isPlaying: Boolean get() = impl.isPlaying

    /**
     * Which thread ticks this scene: [TrideKitTickMode.BACKGROUND] — TrideKit's preparation thread, the frame shown
     * one display frame later; [TrideKitTickMode.MAIN_THREAD] — the main thread, as before 0.19.0. Starts at
     * [defaultTickMode]. A change applies the frame in flight first and takes effect at the next frame. Main thread.
     */
    public var tickMode: TrideKitTickMode
        get() = impl.tickMode
        set(value) { impl.tickMode = value }

    /**
     * Why the scene is drawn only in part — a kind of content or a material this TrideKit does not draw, a damaged map —
     * the reasons joined by `; `; `null` = nothing said so far. What the renderer could not draw is known after the first
     * frame, later than the view's `scene` setter returns: the same text goes to [onDiagnostic] (`partialDraw`) then.
     */
    public val partialDrawNotice: String? get() = impl.partialDrawNotice

    /**
     * The bindings the scene declares. Any thread: it only asks the runtime. A kind this TrideKit does not know
     * comes back as `OTHER`, and a `LOAD` diagnostic says so on the main thread, after the call.
     */
    public fun availableBindings(): List<TrideKitBinding> = impl.availableBindings()

    /** Throws [MissingBindingsException] when the scene does not declare every name in [required]. */
    public fun validateBindings(required: List<String>): Unit = impl.validateBindings(required)

    /**
     * Every input of the scene with its limits and labels, and the values [setInputs] takes, as JSON:
     * `{"inputs":[{name, kind, value, default, options?, min?, max?, maxLength?, multiline?, computed?, doc?,
     * settings?, missingGlyphs?}], "values":{name: value}}` — the bytes every host gets. An input with
     * `settings` is the one a settings screen shows; `kind` `"string"` is text.
     */
    public fun inputsJson(): String = impl.inputsJson()

    /**
     * Write a batch of input values at once. [json] is an object of input names and values
     * (`{"greeting":"Hi","amount":7500}`); the scene checks them all and the good ones land together for the next
     * tick. A value outside its limits is refused with a code, never cut or clamped (the input keeps its text),
     * and listed in the report. With [strict] nothing is written unless every value is good. A picture for an
     * image input goes through `setImage`, not here. Throws `TrideException.InvalidBinding` when [json] is not a
     * JSON object (nothing is written).
     */
    public fun setInputs(json: String, strict: Boolean = false): TrideKitInputsReport = impl.setInputs(json, strict)

    /**
     * Write a binding; the next tick reads it. Throws `TrideException` for an undeclared name, a wrong type or a
     * value outside the input's limits (never clamped).
     */
    public fun setBinding(name: String, value: TrideValue): Unit = impl.setBinding(name, value)

    /** A binding's current value (a computed one as the scene derived it). Throws `TrideException` for an undeclared name. */
    public fun getBinding(name: String): TrideValue = impl.getBinding(name)

    /** Fire a trigger; the next tick reads it. Throws `TrideException` for an undeclared name. */
    public fun trigger(name: String): Unit = impl.trigger(name)

    /**
     * A node's pose, visibility or weights (`/node/{uid}/translation`) or the scene's state
     * (`/scene/active_camera`) as JSON text, or `null`.
     */
    public fun readProperty(pointer: String): String? = impl.readProperty(pointer)

    /** The current state of the last state-machine layer (the runtime's main one); per layer: `currentState(layerId)`. */
    public fun currentState(): String = impl.currentState()

    /**
     * The render settings the scene sets, before any knob (`null` = the scene sets none: Filament's defaults).
     * Any thread: it only asks the runtime.
     */
    public val sceneRenderSettings: TrideRenderSettings? get() = impl.sceneRenderSettings

    /** The host's render knobs now (a copy); `null` = none, the scene's settings as they are. */
    public val renderOverrides: TrideRenderOverrides? get() = impl.renderOverrides

    /**
     * Lays the host's render knobs over the scene's render settings: MSAA on or off and its samples (2, 4 or
     * 8), bloom / shadows / depth of field off (`true` keeps the scene's — a knob never turns on what the scene
     * has off), dynamic resolution on or off with its scales (`TrideDynamicResolutionOverride`: Filament draws
     * the scene at fewer pixels while the GPU is behind; scales clamped as Filament does, minScale 1/1024…2,
     * maxScale minScale…2, each clamp said once; `temporalEffects = false` switches it off whatever this says).
     * A field left `null` keeps the scene's value; `null` clears every knob. Applied at once on the
     * view showing the scene, without a reload: the scene plays on and its animated bloom strength, saturation,
     * fog colour and pixelation stay as they are. A bad sample count keeps the scene's, with one warning.
     */
    public fun setRenderOverrides(overrides: TrideRenderOverrides?): Unit = impl.setRenderOverrides(overrides)

    /**
     * The frames of the view the scene is shown in, counted since that view took the scene: drawn, skipped by
     * Filament because the GPU was behind, display periods the main thread came late by, wakes the background
     * tick was not ready for, the GPU time of the last frame Filament timed, the frames it timed with their GPU time
     * added up, the scene's ticks with the runtime's time in them, and the dynamic resolution scale. `null` while no
     * view shows the scene (and after [close]). The counters only grow: take the difference of two reads over the
     * window you want (the mean GPU time of a frame is that of `gpuMillisTotal` over that of `gpuFramesTimed`) —
     * lower quality (`pixelScale`, `preferredFps`, render knobs) when `framesDroppedByGpu` (the GPU is behind) or
     * `vsyncsMissed` (the main thread is) grow, or turn on dynamic resolution and let Filament do it. Not on `gpuMillis`: a phone's GPU clock follows the load, so the time
     * falls when the GPU speeds up, and with several views on the screen the one drawn second counts its
     * neighbour's work too (do not add the views' numbers). Dynamic resolution reads the same time: use it on a
     * screen with one playing scene, the others paused. Main thread.
     */
    public fun frameStats(): TrideFrameStats? = impl.frameStats()

    /**
     * Whether and how the scene lowers its load when the device heats up or loses frames: [TrideKitAdaptation.OFF]
     * (the default, today's behaviour), `BALANCED`, `SHARP` or `SMOOTH` — the order the steps come in. TrideKit
     * feeds the device's heat (Android 11+: the thermal headroom, the status as confirmation; Android 10: the status;
     * Android 7–9 and the desktop: none, frame losses only) and the view's frame losses to the runtime's policy and
     * applies its level: the view's frame rate (never above its `preferredFps`), its pixel scale (never above its
     * `pixelScale`), the scene's costliest cloners and its noise and Curl detail. [frameStats] carries the level, its
     * reason and the bottleneck. Main thread.
     */
    public var adaptation: TrideKitAdaptation
        get() = impl.adaptation
        set(value) { impl.adaptation = value }

    /**
     * The app's own level (0 … 4) on the order [adaptation] names (`BALANCED`'s while it is off): for debugging and
     * apps that decide themselves. `null` (the default) leaves the level to the policy. Main thread.
     */
    public var adaptationLevel: Int?
        get() = impl.adaptationLevel
        set(value) { impl.adaptationLevel = value }

    /** The lowest frame rate the policy goes to; `null` = no floor (it stops at 30). Above `preferredFps` = that rate. */
    public var minFps: Int?
        get() = impl.minFps
        set(value) { impl.minFps = value }

    /**
     * The lowest pixel scale the policy goes to; `null` = half the screen's density, never below 1 (1.5 on a 3×
     * screen). Above the view's `pixelScale` = that scale.
     */
    public var minPixelScale: Float?
        get() = impl.minPixelScale
        set(value) { impl.minPixelScale = value }

    /** Every change of the adaptive-load level, on the main thread with the frame that applies it (off from a level above 0 is a change to 0). */
    public fun onAdaptationChange(handler: (TrideKitAdaptationChange) -> Unit): Subscription = impl.onAdaptationChange(handler)

    /** How many state-machine layers the scene has. */
    public val layerCount: Int get() = impl.layerCount

    /** The id of layer [index] (`0 until layerCount`), or `null` out of range. */
    public fun layerId(index: Int): String? = impl.layerId(index)

    /** The display name of layer [index], or `null` out of range. */
    public fun layerName(index: Int): String? = impl.layerName(index)

    /** The current state of the layer with id [layerId], or `null` when the scene has no such layer. */
    public fun currentState(layerId: String): String? = impl.currentState(layerId)

    /** Every scene event, after the frame it happened in. */
    public fun onEvent(handler: (TrideKitEvent) -> Unit): Subscription = impl.onEvent(handler)

    /** Every state-machine transition, after the frame it happened in. */
    public fun onStateChange(handler: (TrideKitStateChange) -> Unit): Subscription = impl.onStateChange(handler)

    /**
     * Problems the scene meets (load, evaluation, changes this kit cannot show, failed calls); the log gets them
     * too, once, at `WARNING` ([TrideKitLog]). The core's notices (`RUNTIME`, code `core.notice`) come here
     * whatever the log's level: a handler subscribed after the scene handed some out gets those at once, the rest
     * after the next tick.
     */
    public fun onDiagnostic(handler: (TrideKitDiagnostic) -> Unit): Subscription = impl.onDiagnostic(handler)

    /**
     * The view's size in dp (px ÷ `displayMetrics.density`) — the space [pointer] and [pick] speak, the points
     * of iOS and the browser's CSS px: a tap is a press that travels at most 10 of them. The view reports it
     * itself.
     */
    public fun setViewport(width: Float, height: Float): Unit = impl.setViewport(width, height)

    /** A finger in dp from the view's top-left corner; the view forwards its own touches. */
    public fun pointer(phase: TridePointerPhase, x: Float, y: Float): Unit = impl.pointer(phase, x, y)

    /**
     * Bind [source] to the scene's number input [input]: from the next tick the runtime writes it from the source,
     * mapped by [mapping] (`null`: the speed 0…2 screens / s, the pass 0…1, onto 0…1), and `setBinding` on it is refused
     * until [unbindInput]. Binding again replaces; `reset()` keeps it, a new scene starts with none. A refusal (an
     * input the scene lacks, not a number, computed or driven by the scene's pointer interactions, an empty or
     * non-finite range) throws.
     */
    public fun bindInput(input: String, source: TrideInputSource, mapping: TrideInputMapping? = null): Unit =
        impl.bindInput(input, source, mapping)

    /** The app writes [input] again; it keeps its value. `true` when it was bound. */
    public fun unbindInput(input: String): Boolean = impl.unbindInput(input)

    /** The app's bindings, in the order they were made. */
    public fun boundInputs(): List<TrideBoundInput> = impl.boundInputs()

    /**
     * Your scrolling container: how far it is scrolled ([offset]), its visible height ([extent]) and where the scene
     * sits in it ([sceneTop], [sceneHeight]), in one unit (px or dp). Call it whenever any of them changes while a
     * scroll source is bound ([bindInput]); the bound inputs read the speed and the scene's pass on the next tick. A
     * value that is not finite, an [extent] of 0 or less or a negative [sceneHeight] is refused with a diagnostic; the
     * last report stays.
     */
    public fun scroll(offset: Double, extent: Double, sceneTop: Double, sceneHeight: Double): Unit =
        impl.scroll(offset, extent, sceneTop, sceneHeight)

    /** The directions the scene's drag interactions claim — `y`: it wants vertical swipes a scroll would take. */
    public fun dragAxes(): TrideDragAxes = impl.dragAxes()

    /** The nodes under a point (dp from the view's top-left) that a scene listener targets (empty when no listener does). */
    public fun pick(x: Float, y: Float): List<TrideKitHit> = impl.pick(x, y)

    /** The scene stops hearing [input] (its probes read 0); a track attached here stops and is released. */
    @MainThread
    public fun detachAudio(input: String): Unit = impl.detachAudio(input)

    /** The inputs the scene hears now. */
    public val audioInputs: List<String>
        @MainThread get() = impl.audioInputs

    /**
     * Hand the scene a picture for image input [name] as encoded [bytes] (JPEG, PNG, WebP; HEIF from
     * Android 8). The scene sees `loading` at once — a picture it shows already stays until this one lands —
     * and TrideKit decodes it off the main thread: at most 2048 px on the long side, turned upright by its
     * EXIF orientation, sRGB. The next tick lays it over every image field the input is bound to (a paused
     * scene shows it after its next `tickOnce`). The scene hears `image.<name>` through [onEvent]; a picture
     * that cannot be decoded is [TrideImageResult.Failed] (the scene sees `failed`, its placeholder shows,
     * [onDiagnostic] hears it once). The latest call per input wins. Throws `TrideException.InvalidImage`
     * when [name] is not an image input. Runs its scene calls on the main thread whatever the caller's.
     */
    public suspend fun setImage(name: String, bytes: ByteArray): TrideImageResult = impl.setImage(name, bytes)

    /**
     * The app started getting a picture for image input [name] itself (a download): the scene sees
     * `loading` (a picture it shows stays). Hand the bytes to [setImage] when they arrive; a call of
     * [setImage] still under way for [name] is overtaken ([TrideImageResult.Superseded]). Throws
     * `TrideException.InvalidImage` when [name] is not an image input.
     */
    @MainThread
    public fun imageLoading(name: String): Unit = impl.imageLoading(name)

    /**
     * Image input [name] back to no picture (`empty`): the next tick shows the placeholders, a [setImage]
     * still under way is overtaken, the pixels are let go. Throws `TrideException.InvalidImage` when [name]
     * is not an image input.
     */
    @MainThread
    public fun clearImage(name: String): Unit = impl.clearImage(name)

    /** Tick with the view's frames; the runtime is told its loop resumes (the scroll speed is measured afresh). */
    public fun play(): Unit = impl.play()

    /** Stop ticking; the last frame stays. Allowed after [close]. */
    public fun pause(): Unit = impl.pause()

    /** One tick of [dtMs] milliseconds, shown as a frame (playing or not). */
    public fun tickOnce(dtMs: Float): Unit = impl.tickOnce(dtMs)

    /**
     * Back to the scene's start: every state machine to its initial state (entered again), every binding
     * to its declared default, every node to its authored pose — then one zero tick, shown as a frame.
     * A scene's own trigger named `reset` is a different thing: fire it with `trigger("reset")`.
     */
    public fun reset(): Unit = impl.reset()

    /**
     * Run a host script (the JSON steps of `Docs/API.md`) and show its final state as one frame. Text that
     * is not a host script is `Stopped(0, "not a host script: …")`; a runtime failure throws `TrideException`.
     */
    public fun advance(scriptJson: String): TrideKitAdvance = impl.advance(scriptJson)

    /** Idempotent; afterwards every call but [pause] / [close] throws `IllegalStateException`. */
    public override fun close(): Unit = impl.close()

    /**
     * The world matrix (16 numbers, column-major) of every node the attached view draws (a light or a camera is its
     * node), as its TransformManager composes it, by node uid; one the view has no entity for is left out.
     * Empty without a view. For checks: the drawn worlds against the core's node table (the parity gate).
     */
    @TrideKitChecks
    public fun nodeWorlds(): Map<String, FloatArray> = impl.nodeWorlds()

    /**
     * The executor's counters: a line of totals, then `kind applied refused skipped muted live` per kind of the
     * frame table; empty without a view. For checks.
     */
    @TrideKitChecks
    public fun frameExecutorCounts(): String = impl.frameExecutorCounts()

    /**
     * The background tick's counters since load: frames of the view, frames applied, frames that found the tick
     * unfinished, and ms the preparation thread ticked and took the packet, the main thread applied and waited; and ms: the longest main-thread call that applied the scene's build or its frame executor,
     * the most such calls of one display frame took together, the share a frame has. For hosts measuring the scene.
     */
    @TrideKitChecks
    public fun preparationReport(): Map<String, Double> = impl.preparationReport()

    // ---- End of the calls both platforms share. ----

    /**
     * The scene hears a track the app plays: [uri] is decoded by the platform and handed to the scene
     * whole (seeking is free), and played through Media3 ExoPlayer — control it with the returned track.
     * Its probes are `audio.<input>.<probe>`; a track already on [input] is replaced. Released with
     * [detachAudio] or [close]. Throws `IllegalArgumentException` when [input] is not a scene input name.
     */
    @MainThread
    public fun attachAudioTrack(context: Context, uri: Uri, input: String = DEFAULT_AUDIO_INPUT, loop: Boolean = false): TrideKitAudioTrack {
        impl.checkOpenOnMain()
        requireAudioInput(input)
        val track = TrideKitAudioTrack(context.applicationContext, uri, loop)
        impl.audio.attach(input, track.source, owned = true)
        return track
    }

    /**
     * The scene hears what an ExoPlayer plays — a file or an endless stream such as internet radio —
     * through [tap], which the player's audio sink carries (`TrideKitAudioTap.renderersFactory`). The app
     * keeps the player; [detachAudio] stops listening. Throws `IllegalArgumentException` for a bad [input].
     */
    @MainThread
    public fun attachAudioTap(tap: TrideKitAudioTap, input: String = DEFAULT_AUDIO_INPUT) {
        impl.checkOpenOnMain()
        impl.audio.attach(input, tap.source, owned = false)
    }

    /**
     * [setImage] from the app's own [bitmap], already upright (any config; a HARDWARE one is copied):
     * scaled to fit 2048 px. The bitmap is read off the main thread — do not recycle it before this returns.
     */
    public suspend fun setImage(name: String, bitmap: Bitmap): TrideImageResult = impl.loadImage(name) { HostImageDecoder.fromBitmap(bitmap) }

    /**
     * [setImage] from [uri] — `content://` (the photo picker, MediaStore), `file://`, `android.resource://` —
     * read and decoded off the main thread; a uri that cannot be opened is [TrideImageResult.Failed].
     */
    public suspend fun setImage(name: String, context: Context, uri: Uri): TrideImageResult {
        val resolver = context.applicationContext.contentResolver
        return impl.loadImage(name) {
            val bytes = try {
                resolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                throw HostImageDecodeException("could not read $uri: ${e.message ?: e}", e)
            } ?: throw HostImageDecodeException("could not open $uri")
            HostImageDecoder.decode(bytes)
        }
    }
}
