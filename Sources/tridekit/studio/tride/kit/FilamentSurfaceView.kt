/**
 * `FilamentSurfaceView` — the view a scene is drawn in: a `FrameLayout` with a `TextureView` (the default) or a
 * `SurfaceView` (`SurfaceKind`) that owns a `FilamentSceneBridge`, drives the scene's tick and the frame from one
 * `Choreographer` callback and forwards one finger to the scene (`OneFinger`).
 *
 * Public API, each documented where it is declared: `scene`, `synchronousBuild`, `onLoadError`, `renderPolicy`,
 * `preferredFps`, `pixelScale`, `renderOverrides`, `orbitFreeCamera` / `useSceneCamera`, `pixelCopy`, `onFrameDrawn`,
 * `dispose` (a View host calls it; `TrideSceneView` does it itself).
 *
 * Non-obvious constraints:
 *   - A transparent `SurfaceView` goes on top of the window; a scene with the other opacity gets a new surface.
 *   - `Backend.AUTO`: Vulkan with 1.1 hardware on Android 10+, else OpenGL ES (the emulator too). A Vulkan driver that
 *     fails inside Filament aborts the process, so the choice is made before the engine exists.
 *   - The scene hears sizes and the finger in dp: the core's tap tolerance is in points.
 *   - One engine per process and backend (`SharedEngine`), one scene per bridge: another scene gets a new bridge on the
 *     same swap chain (`replaceBridge`).
 *   - A `SurfaceView`'s window waits for the engine's queue in `surfaceDestroyed`; a `TextureView`'s for nothing. A
 *     resize makes the swap chain again (`SwapChainSize`): Vulkan reads the window's size from a stale cache.
 *   - Everything here runs on the main thread; the tick and the build have threads of their own.
 *   - The loop runs while the view's window is shown. By its distance from the screen (`ScreenDistance`) a view draws,
 *     stands after its first frame, or gives back its swap chain, Renderer and targets; memory trims: `MemoryTrim`.
 */
package studio.tride.kit

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.google.android.filament.Engine
import com.google.android.filament.Fence
import com.google.android.filament.android.UiHelper
import studio.tride.core.TridePointerPhase
import studio.tride.core.TrideRenderOverrides
import studio.tride.core.TrideScreenPlace
import studio.tride.core.TrideViewPlace
import studio.tride.core.screenPlace as coreScreenPlace
import kotlin.math.max

private const val TAG = TrideLog.VIEW

public class FilamentSurfaceView @JvmOverloads constructor(
    context: Context,
    backend: Backend = Backend.AUTO,
    /** What the scene is drawn into: a `TextureView` (default) or a `SurfaceView` — see the file's notes. */
    public val surfaceKind: SurfaceKind = SurfaceKind.TEXTURE_VIEW,
) : FrameLayout(context) {

    public enum class Backend { AUTO, VULKAN, OPENGL }
    /**
     * `ON_DEMAND` draws what changed; `CONTINUOUS` also every frame while the scene plays. A still scene stands under
     * both: with screen-space reflections or temporal anti-aliasing a few frames after a change, when its picture settled.
     */
    public enum class RenderPolicy { ON_DEMAND, CONTINUOUS }
    /** `TEXTURE_VIEW` composes with the app's views; `SURFACE_VIEW` is its own layer (a transparent one on top). */
    public enum class SurfaceKind { TEXTURE_VIEW, SURFACE_VIEW }

    internal var bridge: FilamentSceneBridge
        private set
    /** The engine the view asked for (`AUTO` resolved): every bridge of this view is built on it. */
    private val requestedBackend: Engine.Backend
    /** The current bridge took a scene: the next one needs a fresh bridge. */
    private var bridgeUsed = false
    /** The swap chain's buffer in pixels (the last `onResized`); 0 before the first. */
    private var bufferWidth = 0
    private var bufferHeight = 0
    /** The window size the swap chain was made for: a resize to another makes it again. */
    private val swapChainSize = SwapChainSize()

    /** The backend the engine runs on: `VULKAN` or `OPENGL` (never `AUTO`). */
    public val backend: Backend
        get() = if (bridge.backend == Engine.Backend.VULKAN) Backend.VULKAN else Backend.OPENGL
    private var uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    /** The child the scene is drawn into ([surfaceKind]); made again for a scene of the other opacity. */
    private lateinit var target: View
    /** The surface's opacity — what `uiHelper` was attached with. */
    private var opaque = true
    /** The window `UiHelper` handed over last; `null` while there is none. */
    private var currentSurface: Surface? = null
    private val choreographer = Choreographer.getInstance()
    private var attachedToWindow = false
    private var disposed = false
    /** The frame callback is posted ([startLoop] … [stopLoop]). */
    private var looping = false
    /** The loop ran and stood since: the scene hears it resume ([TrideKitScene.loopResumed]). */
    private var loopStood = false
    /** The core's answer for the view's last place ([measureDistance]), handed back with the next one. */
    private var lastPlace: TrideScreenPlace? = null
    /** The place [lastPlace] answers: the same place gives the same answer, so it is not asked again (JNA). */
    private var lastViewPlace: TrideViewPlace? = null
    /** Where the view stood from the screen when last asked; `null` before the first time. */
    internal val screenDistance: ScreenDistance? get() = lastPlace?.distance
    /** A frame was drawn on the current swap chain: a near view stands after it. */
    private var drewOnSwapChain = false
    /** The surface there is now shows a picture, its swap chain given back or not; a new surface is empty. */
    private var surfaceHasPicture = false
    /** A background trim unloaded the scene while the view was out of its window: built again on its return. */
    internal var sceneUnloaded = false
        private set
    private val visibleRect = android.graphics.Rect()
    private val windowLocation = IntArray(2)

    public var renderPolicy: RenderPolicy = RenderPolicy.ON_DEMAND

    public var pixelScale: Float? = null
        set(value) {
            if (field == value) return
            field = value
            tellPolicyCeilings()
            applyPixelScale()
        }

    /**
     * Frames drawn a second, and the most the scene's logic is woken — it still runs 60 steps a second, so
     * animations and timings stay the same. `null` = every vsync (as before); above the screen's rate = the
     * screen's; 0 or less = the default and one diagnostic. Changes at once, on the same view and scene.
     */
    public var preferredFps: Int? = null
        set(value) {
            if (field == value) return
            field = value
            tellPolicyCeilings()
            applyRate()
        }
    private val pacer = FramePacer()
    private val preferredRate = PreferredRate(pacer, TAG)

    /** The shown scene's adaptive-load policy, while it is open. */
    private val policy: SceneAdaptation? get() = scene?.takeUnless { it.isClosed }?.impl?.policy

    /** The policy decided anew: the frame loop's rate and the buffer's scale follow (held here: the policy's is weak). */
    private val adaptationHost = AdaptationViewHost { applyRate(); applyPixelScale() }

    /** The view's own rate and pixel scale are the policy's ceilings: 60 and the density when unset. */
    private fun tellPolicyCeilings() {
        val p = policy ?: return
        p.view = adaptationHost
        p.setRateCeiling(RenderRate.resolve(preferredFps).fps ?: 60)
        p.setScaleCeiling(pixelScale ?: density, density)
    }

    /** The frame loop's rate: the policy's while it decides (never above [preferredFps]), else [preferredFps]. */
    private fun applyRate() {
        val adapted = policy?.adaptedFps
        if (adapted != null) pacer.setRate(adapted) else preferredRate.set(preferredFps, scene)
        handPace()
    }

    /** The buffer's pixels per dp: the policy's while it decides, else [pixelScale] (`null` = the density). */
    private val drawnPixelScale: Float? get() = policy?.adaptedPixelScale ?: pixelScale

    /**
     * The host's render knobs (MSAA, bloom, shadows, depth of field) over the scene's render settings; a field
     * left `null` keeps the scene's value. Set, they go to the shown scene at once and to every scene set
     * later; left `null` (never set), a scene keeps the knobs given to it directly. See
     * `TrideKitScene.setRenderOverrides`.
     */
    public var renderOverrides: TrideRenderOverrides? = null
        set(value) {
            val next = value?.copy()
            if (field == next) return
            field = next
            scene?.takeUnless { it.isClosed }?.setRenderOverrides(next)
        }

    /** The rate the frame loop wakes at; `null` = every vsync. */
    internal val wakeRate: Int? get() = pacer.fps

    /** Vsyncs the loop heard, and the ones that woke it (instrumentation: the render-rate tests count them). */
    internal var vsyncCount: Long = 0L
        private set
    internal var wakeCount: Long = 0L
        private set

    /** Frames Filament has drawn in this view so far (none before a scene is set; counting goes on across scenes). */
    public var frameCount: Long = 0L
        private set

    /**
     * Called once Filament's driver has executed a drawn frame, with the running count — the host's
     * "on screen" signal. Not at the end of the frame call: the driver works behind it, and a first frame
     * that compiles many materials can take seconds there (the view shows nothing until then). One frame
     * is followed at a time, so the counts reported can skip, but the newest frame is always reported in
     * the end; the first scene's first frame is reported as 1. After another scene is set, its frames are
     * the ones past the count at that moment.
     */
    public var onFrameDrawn: ((Long) -> Unit)? = null

    /** A fence behind the oldest unreported frame; one at a time, polled on each vsync. */
    private var frameFence: Fence? = null
    private var fencedFrame = 0L
    /** Frames up to this count were the scenes' before the shown one: followed (the swap chain's), not reported. */
    private var reportFloor = 0L

    /** The engine asks it before destroying a retired Renderer (`SharedEngine.retire`). */
    private val frameQueue = SharedEngine.FrameQueue { !disposed && ownFrameQueued() }

    /**
     * This view's newest frame may not be executed yet: its fence has not signalled, or it has none yet. A loop
     * that stood (out of the window, the app hidden) with frames past its fence fences the newest here: no later
     * frame of its own would, and the engine's retired Renderers waited for it for good.
     */
    private fun ownFrameQueued(): Boolean {
        val fence = frameFence
        if (fence != null && fence.wait(Fence.Mode.DONT_FLUSH, 0) != Fence.FenceStatus.CONDITION_SATISFIED) return true
        if (fencedFrame >= frameCount) return false
        if (looping) return true
        // The older fence signalled (its report skipped: the newest is reported once the loop runs again).
        fence?.let { bridge.engine.destroyFence(it) }
        frameFence = bridge.engine.createFence()
        bridge.engine.flush()
        fencedFrame = frameCount
        return true
    }

    /**
     * The scene could not be built (no record, a read that failed): posted to the main thread after the call that
     * met it returned; the view shows nothing of it.
     */
    public var onLoadError: ((Exception) -> Unit)? = null

    /**
     * `true`: the scene is built on the main thread inside the `scene` setter (its failure thrown from it). The setter
     * does the whole work but never waits long for what does not come — a part of the first frame that is late more than
     * 0.1 s, pictures being read for more than 0.5 s (all scenes and calls of five seconds together): the view then finishes the scene with its next frames and shows it
     * once whole, as with `false`.
     * `false`: built off the main thread and applied on the view's frames — an option for now, off until it keeps
     * half a frame on every scene. Default [defaultSynchronousBuild].
     */
    public var synchronousBuild: Boolean = defaultSynchronousBuild

    private var shownScene: TrideKitScene? = null

    public var scene: TrideKitScene?
        get() = shownScene
        set(value) {
            val old = shownScene
            if (old === value) return
            // Refused before anything moves: the shown scene stays.
            if (value != null) {
                val refused = when {
                    disposed -> "FilamentSurfaceView is disposed: a new view shows the scene"
                    value.isClosed -> "TrideKitScene is closed"
                    else -> null
                }
                if (refused != null) {
                    // The composable hands this to onLoadError only when the host gave one: the log always says it.
                    TrideLog.error(TAG) { "the scene is not shown: $refused" }
                    throw IllegalStateException(refused)
                }
            }
            if (old != null) {
                if (finger.isDown && !old.isClosed) old.pointer(TridePointerPhase.CANCEL, lastX, lastY)
                finger.reset()
                old.detach(bridge)
                if (old.impl.policy.view === adaptationHost) old.impl.policy.view = null
            }
            sceneUnloaded = false
            freeOrbit = null
            shownScene = null
            if (value == null) return
            if (bridgeUsed) replaceBridge()
            bridgeUsed = true
            // The view's knobs before the build: the first frame is drawn with them.
            renderOverrides?.let { value.setRenderOverrides(it) }
            shownScene = value
            tellPolicyCeilings()
            applyRate()
            buildScene(value, again = false)
            reportSize()
        }

    /**
     * [shown] built into the view's bridge — on the build thread, applied on the view's frames ([synchronousBuild]:
     * here, whole). [again] = the scene unloaded in the background comes back: a failure leaves it the view's scene.
     */
    private fun buildScene(shown: TrideKitScene, again: Boolean) {
        val target = bridge
        val listener = object : SceneBuildListener {
            override fun applying(transparent: Boolean) {
                // The surface's opacity is the scene's (static per scene): another one gets a new surface first.
                if (!disposed && bridge === target && transparent == opaque) makeSurface(!transparent)
            }

            override fun cancelled() {
                // Let go after it began to apply (the scene closed, or built in another view): its Filament objects go
                // with the bridge, and none of its frames is drawn (`doFrame` draws a scene built in this bridge only).
                if (!disposed && bridge === target && shownScene === shown && bridgeUsed) replaceBridge()
            }

            override fun built() {
                if (disposed || bridge !== target || shownScene !== shown) return
                // The view's own camera, orbited while the scene was built (or before it was unloaded), and its size
                // with the scene's camera now known.
                freeOrbit?.let { (yaw, pitch, scale) -> orbitFreeCamera(yaw, pitch, scale) }
                reportSize()
            }

            override fun failed(error: Exception) {
                if (shownScene !== shown) return
                // A scene the bridge refused is not shown: nothing it set up reaches this view's frames.
                shown.detach(target)
                TrideLog.error(TAG) { "the scene is not shown${if (again) " again" else ""}: ${error.message}" }
                // Built once already: a refusal now leaves the view empty, the scene and its runtime usable.
                if (again) return
                shownScene = null
                // After the call that met it (a `tickOnce` finishing the build): a handler closing the scene does
                // not pull it from under that call.
                val heard = onLoadError ?: return
                mainHandler.post { heard(error) }
            }
        }
        val assets = AndroidKitAssets(context.assets)
        // An empty opaque `SurfaceView` is a black hole in the window, so an empty surface takes the scene's opacity
        // here; one with a picture keeps it while the next scene is built in the background (`applying`).
        if ((synchronousBuild || !surfaceHasPicture) && shown.drawsTransparent() == opaque) makeSurface(opaque = !opaque)
        if (!synchronousBuild) { shown.build(target, assets, listener); return }
        try {
            shown.attach(target, assets, listener)
        } catch (e: Exception) {
            // A synchronous build that fails is thrown by the setter, and the scene is not the view's.
            if (shownScene === shown && !again) {
                shown.detach(target)
                shownScene = null
                TrideLog.error(TAG) { "the scene is not shown: ${e.message}" }
                throw e
            }
            listener.failed(e)
        }
    }

    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    /**
     * A fresh bridge for the next scene on the view's swap chain and Renderer (they stay, nothing waits) and the
     * buffer size the old one drew at. The old scene's frames in flight stay followed — the window may go while
     * one is queued — but are not reported as the new scene's.
     */
    private fun replaceBridge() {
        reportFloor = frameCount
        val target = bridge.takeTarget()
        bridge.dispose()
        bridge = FilamentSceneBridge(requestedBackend, target)
        bridge.loopStanding = loopStood
        handPace()
        bridgeUsed = false
        if (bufferWidth > 0 && bufferHeight > 0) bridge.resize(bufferWidth, bufferHeight, pixelsPerDp(bufferWidth))
    }

    private val finger = OneFinger()
    private var lastX = 0f
    private var lastY = 0f

    init {
        val requested = when (backend) {
            Backend.VULKAN -> Engine.Backend.VULKAN
            Backend.OPENGL -> Engine.Backend.OPENGL
            Backend.AUTO -> if (!isEmulator() && supportsVulkan(context)) Engine.Backend.VULKAN else Engine.Backend.OPENGL
        }
        requestedBackend = requested
        rememberHostContext(context)
        bridge = FilamentSceneBridge(requested)
        bridge.shared.watch(frameQueue)
        MemoryTrim.register(this)
        TrideLog.debug(TAG) { "FilamentSurfaceView: backend=${bridge.backend} (requested $requested) surface=$surfaceKind hardware=${Build.HARDWARE}" }
    }

    private val surfaceCallback = object : UiHelper.RendererCallback {
        override fun onNativeWindowChanged(surface: Surface) {
            // A `TextureView` that changes its size tells of the surface it had: its picture still stands.
            if (surface !== currentSurface) surfaceHasPicture = false
            currentSurface = surface
            // Far from the screen, the window waits for the view to come near.
            if (measureDistance() == ScreenDistance.FAR) giveBackSurface() else makeSwapChain(surface)
        }
        override fun onDetachedFromSurface() {
            swapChainSize.gone()
            currentSurface = null
            surfaceHasPicture = false
            bridge.detachSurface(waitForDriver = surfaceKind == SurfaceKind.SURFACE_VIEW)
        }
        override fun onResized(width: Int, height: Int) {
            // A TextureView's buffer is its own laid-out size (`onMeasure`), which `UiHelper` reports.
            bufferWidth = width
            bufferHeight = height
            // The swap chain made for the size before would draw this frame at that size (`SwapChainSize`). A
            // TextureView's is made again by `UiHelper` on its resize.
            val stale = swapChainSize.resized(width, height)
            val surface = currentSurface
            if (stale && surfaceKind == SurfaceKind.SURFACE_VIEW && surface != null) bridge.attachSurface(surface, uiHelper.swapChainFlags)
            bridge.resize(width, height, pixelsPerDp(width))
            reportSize()
        }
    }

    private fun newTarget(): View = when (surfaceKind) {
        SurfaceKind.TEXTURE_VIEW -> TextureView(context)
        SurfaceKind.SURFACE_VIEW -> SurfaceView(context)
    }

    /**
     * `uiHelper` on [view] with the view's opacity, then [view] into the layout: a `SurfaceView`'s z-order
     * (`setZOrderOnTop`, set by `attachTo`) holds only when set before the view reaches the window.
     */
    private fun attachSurface(view: View) {
        uiHelper.isOpaque = opaque
        uiHelper.renderCallback = surfaceCallback
        when (view) {
            is TextureView -> {
                uiHelper.attachTo(view)
                view.surfaceTextureListener = ReleaseBehindDriver(view.surfaceTextureListener)
            }
            is SurfaceView -> uiHelper.attachTo(view)
        }
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** A new surface of the given opacity: the old one leaves Filament (its swap chain first) and the layout. */
    private fun makeSurface(opaque: Boolean) {
        uiHelper.detach()
        keepTextureUntilDriverDone()
        removeView(target)
        this.opaque = opaque
        uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
        target = newTarget()
        surfaceHasPicture = false
        attachSurface(target)
        applyPixelScale()
        TrideLog.debug(TAG) { "FilamentSurfaceView: ${if (opaque) "opaque" else "transparent"} $surfaceKind for the scene" }
    }

    /**
     * `UiHelper`'s TextureView listener, but the SurfaceTexture outlives the swap chain on it: released once the
     * driver has destroyed that swap chain, so the window going waits for nothing and the driver never touches
     * an abandoned queue.
     */
    private inner class ReleaseBehindDriver(private val inner: TextureView.SurfaceTextureListener?) : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) { inner?.onSurfaceTextureAvailable(st, width, height) }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) { inner?.onSurfaceTextureSizeChanged(st, width, height) }
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) { inner?.onSurfaceTextureUpdated(st) }
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            inner?.onSurfaceTextureDestroyed(st)
            bridge.shared.afterQueue { st.release() }
            return false
        }
    }

    /** `UiHelper` let go of the TextureView (its listener cleared): the texture still goes behind the driver. */
    private fun keepTextureUntilDriverDone() {
        (target as? TextureView)?.surfaceTextureListener = ReleaseBehindDriver(null)
    }

    /** The swap chain's buffer in pixels, as `UiHelper` last reported it (checks). */
    internal val bufferSize: Pair<Int, Int> get() = bufferWidth to bufferHeight

    /**
     * The scene's last frame into [bitmap] (the view's size; the app's views around it are not in it): `PixelCopy`
     * from a `SurfaceView`, the `TextureView`'s own copy (`getBitmap`, on [handler]'s thread) — [listener] hears
     * `PixelCopy.SUCCESS` or why not. The view is no `SurfaceView` itself: a host reads its frames here.
     */
    public fun pixelCopy(bitmap: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
        when (val v = target) {
            is SurfaceView -> PixelCopy.request(v, bitmap, listener, handler)
            is TextureView -> handler.post {
                if (!v.isAvailable) listener.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA)
                else { v.getBitmap(bitmap); listener.onPixelCopyFinished(PixelCopy.SUCCESS) }
            }
        }
    }

    /** The surface is opaque (the shown scene's frame has no alpha); checks. */
    internal val surfaceOpaque: Boolean get() = opaque

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (disposed || !looping) return
            vsyncCount++
            // The display's clock for the scene's share of a frame and for late wakes: its frames as their vsyncs come,
            // one measure for every view on the display; a check's rate is taken at its word.
            val measure = if (displayRateForChecks == null && scene != null) displayFrames() else null
            val measured = measure?.heard(frameTimeNanos, pacedDisplayHz)
            scene?.takeUnless { it.isClosed }?.displayFrame(frameTimeNanos, measured ?: FramePeriod.said(pacedDisplayHz))
            pacer.setDisplayRate(pacedDisplayHz, measure?.lateNs)
            val building = scene?.isBuildingInto(bridge) == true
            // A scene being built here: this vsync's share of its build, nothing ticked or drawn until it is whole.
            if (building) scene?.stepBuild(bridge)
            if (!building && pacer.admit(frameTimeNanos)) {
                wakeCount++
                val distance = measureDistance()
                if (distance == ScreenDistance.FAR) giveBackSurface() else currentSurface?.let { if (!bridge.hasSwapChain) makeSwapChain(it, sized = true) }
                val shown = scene
                shown?.onFrame(frameTimeNanos, pacer.maxStepMs)
                // Nothing is drawn before a scene is: an empty frame reported "on screen" let a host drop its
                // placeholder seconds before the scene's first frame (its shaders still compiling).
                // CONTINUOUS draws every frame only while the scene plays: a paused one draws what changes and the frames
                // its picture settles in, as ON_DEMAND does. A near view draws one frame on its swap chain (its compile
                // off the swipe), then stands: the rest of them on screen.
                val due = when (distance) {
                    ScreenDistance.ON_SCREEN ->
                        bridge.needsRender || renderPolicy == RenderPolicy.CONTINUOUS && shown?.isPlaying == true
                    ScreenDistance.NEAR -> !drewOnSwapChain
                    ScreenDistance.FAR -> false
                }
                // A frame due on a wake the busy main thread delayed: the scene's `vsyncsMissed`.
                if (shown != null && due) bridge.frameCounters.frameDue(pacer.lateVsyncs)
                // Only a scene built in this bridge is drawn: not one being built, let go of, closed or moved away.
                if (shown != null && shown.attachedBridge === bridge && uiHelper.isReadyToRender && due && bridge.render(frameTimeNanos)) {
                    frameCount++
                    drewOnSwapChain = true
                    surfaceHasPicture = true
                }
            }
            frameFence?.let { fence ->
                if (fence.wait(Fence.Mode.DONT_FLUSH, 0) == Fence.FenceStatus.CONDITION_SATISFIED) {
                    bridge.engine.destroyFence(fence)
                    frameFence = null
                    if (fencedFrame > reportFloor) onFrameDrawn?.invoke(fencedFrame)
                }
            }
            // One fence at a time, always behind the newest frame: frames drawn while an older fence was
            // pending get theirs once it signals — an on-demand view's last frame is reported too.
            if (frameFence == null && fencedFrame < frameCount) {
                // The fence's command sits behind the frame; flush it, or a held frame (no next frame to
                // flush the stream) never reaches the driver's signal.
                frameFence = bridge.engine.createFence()
                bridge.engine.flush()
                fencedFrame = frameCount
            }
            if (looping) {
                choreographer.postFrameCallback(this)
                measure?.asked()
            }
        }
    }

    /**
     * The view's distance from the screen now, the core's rule (`screenPlace`): its rectangle in its window, the window's
     * size and the platform's verdict whether a pixel shows after its parents' clips (`isShown`,
     * `getGlobalVisibleRect`; before the first layout the platform cannot tell). The answer is handed back next time
     * (the far boundary's band).
     */
    private fun measureDistance(): ScreenDistance {
        val root = rootView
        getLocationInWindow(windowLocation)
        val shown = if (isLaidOut) isShown && getGlobalVisibleRect(visibleRect) else null
        val place = TrideViewPlace(
            windowLocation[0].toDouble(), windowLocation[1].toDouble(), width.toDouble(), height.toDouble(),
            root.width.toDouble(), root.height.toDouble(), shown,
        )
        val answer = lastPlace?.takeIf { place == lastViewPlace } ?: coreScreenPlace(lastPlace, place)
        lastPlace = answer
        lastViewPlace = place
        return answer.distance
    }

    /**
     * The swap chain on [surface] (and a Renderer, when the view gave its own back); [sized] = the window keeps the
     * size it last reported (the view back near), else `onResized` follows (a new window).
     */
    private fun makeSwapChain(surface: Surface, sized: Boolean = false) {
        bridge.attachSurface(surface, uiHelper.swapChainFlags)
        swapChainSize.made()
        if (sized && bufferWidth > 0 && bufferHeight > 0) swapChainSize.resized(bufferWidth, bufferHeight)
        drewOnSwapChain = false
    }

    /** Swap chain, Renderer and pixelation targets go; the surface stays and shows the last frame. */
    private fun giveBackSurface() {
        if (!bridge.holdsGpu) return
        bridge.giveBackSurface()
        swapChainSize.gone()
        drewOnSwapChain = false
    }

    /**
     * A memory trim ([MemoryTrim]): the view gives back its swap chain, Renderer and pixelation targets; in the
     * [background], one out of its window also unloads its scene — the scene's runtime stays, and the view builds
     * the scene again from it when it is back in a window.
     */
    internal fun trimMemory(background: Boolean) {
        if (disposed) return
        giveBackSurface()
        if (background && !attachedToWindow) unloadScene()
    }

    private fun unloadScene() {
        val shown = scene ?: return
        if (sceneUnloaded || !bridgeUsed) return
        shown.detach(bridge)
        // A build let go here may have replaced the bridge already.
        if (bridgeUsed) replaceBridge()
        sceneUnloaded = true
        TrideLog.debug(TAG) { "FilamentSurfaceView: the scene unloaded (background, out of the window)" }
    }

    /** The scene unloaded in the background, built again from its runtime: it goes on from where it stood. */
    private fun reloadScene() {
        if (!sceneUnloaded) return
        sceneUnloaded = false
        val shown = scene?.takeUnless { it.isClosed } ?: return
        renderOverrides?.let { shown.setRenderOverrides(it) }
        bridgeUsed = true
        buildScene(shown, again = true)
        reportSize()
    }

    /**
     * Tick and draw from the next vsync — while attached to a shown window only. Choreographer keeps
     * delivering vsyncs to a stopped activity: without this a playing scene stepped at 60 Hz in the background.
     */
    private fun startLoop() {
        if (looping || disposed || !attachedToWindow || windowVisibility != VISIBLE) return
        looping = true
        pacer.reset()
        if (loopStood) {
            loopStood = false
            bridge.loopStanding = false
            scene?.takeUnless { it.isClosed }?.loopResumed()
            // Back on screen, one frame at least: a SurfaceView's new surface asked for it by itself, a TextureView
            // keeps its surface across a stop and would show the old frame until the scene next moves.
            bridge.needsRender = true
        }
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        if (!looping) return
        looping = false
        loopStood = true
        bridge.loopStanding = true
        choreographer.removeFrameCallback(frameCallback)
    }

    /** The render rate and this display's refresh rate to Filament (`RenderRate.filamentPace`). */
    private fun handPace() {
        val displayHz = displayRate()
        pacedDisplayHz = displayHz
        // A view in no window yet knows no display: the 60 Hz it assumes for itself is no word on a screen others are on.
        if (displayRateForChecks == null) displayFrames()?.displayChanged(displayHz)
        pacer.setDisplayRate(displayHz)
        val (hz, interval) = RenderRate.filamentPace(pacer.fps, displayHz)
        bridge.setFrameRate(hz, interval)
    }

    /** The frames of this view's display as they come; `null` outside a window. */
    private fun displayFrames(): FramePeriod? = FramePeriod.of(display?.displayId, vsyncQueue)

    /** The display's refresh rate now (checks may stand in for it). */
    private fun displayRate(): Float = displayRateForChecks ?: display?.refreshRate ?: 60f
    internal var displayRateForChecks: Float? = null
    /** The rate [handPace] last handed on (checks). */
    internal var pacedDisplayHz = 0f
        private set

    /** The display's refresh rate changed (an adaptive-rate screen dropping to 60 Hz): the pace follows it. */
    internal val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (disposed || !attachedToWindow || displayId != display?.displayId) return
            if (displayRate() != pacedDisplayHz) handPace()
        }
    }
    /** [displayListener] is registered (while attached; checks). */
    internal var followsDisplay = false
        private set

    private fun followDisplay(on: Boolean) {
        if (on == followsDisplay) return
        val displays = context.getSystemService(DisplayManager::class.java) ?: return
        followsDisplay = on
        when {
            !on -> displays.unregisterDisplayListener(displayListener)
            // From Android 16 a refresh rate change is its own event, delivered only when asked for.
            Build.VERSION.SDK_INT >= 36 -> displays.registerDisplayListener(
                context.mainExecutor,
                DisplayManager.EVENT_TYPE_DISPLAY_CHANGED or DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE,
                displayListener,
            )
            // On this thread's looper: the main one.
            else -> displays.registerDisplayListener(displayListener, null)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The display is known from here: its refresh rate reaches Filament, and its changes too.
        handPace()
        followDisplay(true)
        attachedToWindow = true
        reloadScene()
        startLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startLoop() else stopLoop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // A TextureView's buffer follows in this layout pass (`onMeasure`); a SurfaceView's is set here.
        if (target is SurfaceView) applyPixelScale()
    }

    /**
     * The surface's buffer at [pixelScale] px per dp; pointer and viewport stay in dp (`reportSize`).
     * No scale (or one at the screen's density or above) hands the buffer back to the layout's size. Sizes are of
     * the inner size (the view's less its padding). A SurfaceView's through `UiHelper` (`setFixedSize`); a
     * TextureView's is its own size, set in the layout pass (`onMeasure` / `onLayout`).
     */
    private fun applyPixelScale() {
        val v = target
        if (v is TextureView) { requestLayout(); return }
        val innerW = innerWidth(width)
        val innerH = innerHeight(height)
        if (innerW <= 0 || innerH <= 0) return
        val (w, h) = bufferFor(innerW, innerH)
        when {
            w != innerW || h != innerH -> uiHelper.setDesiredSize(w, h)
            // `newTarget` makes a TextureView or a SurfaceView: not a TextureView, so a SurfaceView.
            uiHelper.desiredWidth > 0 -> { uiHelper.setDesiredSize(0, 0); (v as SurfaceView).holder.setSizeFromLayout() }
        }
    }

    /** The buffer for an inner size of [w] × [h] px at [pixelScale]. */
    private fun bufferFor(w: Int, h: Int): Pair<Int, Int> {
        val density = resources.displayMetrics.density
        val scale = drawnPixelScale?.takeIf { it < density } ?: return w to h
        return max(1, (w * scale / density).toInt()) to max(1, (h * scale / density).toInt())
    }

    /**
     * A TextureView's buffer is its own size: the view sets it whenever it makes its layer (`getTextureLayer`, again
     * after the app's layers went in the background) and on every resize, over whatever was set before. So the
     * surface ([target]) is measured and laid out at the buffer's size in this same pass and scaled up to the inner
     * size; a new size reaches the swap chain as its resize (`onSurfaceTextureSizeChanged` → `onResized`). Every
     * other child is a FrameLayout child as usual.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val v = target
        if (v is TextureView) {
            val (w, h) = bufferFor(innerWidth(measuredWidth), innerHeight(measuredHeight))
            v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val v = target
        if (v is TextureView && v.measuredWidth > 0 && v.measuredHeight > 0) {
            v.pivotX = 0f
            v.pivotY = 0f
            v.scaleX = innerWidth(right - left).toFloat() / v.measuredWidth
            v.scaleY = innerHeight(bottom - top).toFloat() / v.measuredHeight
        }
    }

    private fun innerWidth(outer: Int) = max(0, outer - paddingLeft - paddingRight)
    private fun innerHeight(outer: Int) = max(0, outer - paddingTop - paddingBottom)

    override fun onDetachedFromWindow() {
        attachedToWindow = false
        followDisplay(false)
        stopLoop()
        super.onDetachedFromWindow()
    }

    /**
     * The view's own camera's last orbit (yaw, pitch, distance scale) — set while the view looks through it (its
     * free camera); a scene built again takes it.
     */
    private var freeOrbit: Triple<Float, Float, Float>? = null

    /**
     * Look through the view's own camera, orbited around what it framed: [yaw] / [pitch] radians from the
     * framed pose (0, 0, 1 = as framed, eye above the centre included), [distanceScale] × its eye → centre
     * distance. Turning it on, the view's camera takes the pose and lens of the camera the view shows first —
     * (0, 0, 1) is then where that camera stood, as iOS `useFreeCamera`. The scene's next tick sees this camera
     * (Look at Camera tags turn toward it) and moves the view onto it; a switch of the
     * scene's camera meanwhile waits until [useSceneCamera].
     */
    public fun orbitFreeCamera(yaw: Float, pitch: Float, distanceScale: Float = 1f) {
        if (disposed) return
        freeOrbit = Triple(yaw, pitch, distanceScale)
        if (!bridge.hostCameraLooks) bridge.useFreeCamera()
        bridge.setViewCameraOrbit(yaw.toDouble(), pitch.toDouble(), distanceScale.toDouble())
    }

    /**
     * Stop looking through the view's own camera: from the scene's next tick the view shows the scene's camera
     * active then — one a state machine or a binding switched to meanwhile included; a scene
     * without a camera keeps the view's.
     */
    public fun useSceneCamera() {
        if (disposed) return
        freeOrbit = null
        bridge.hostCameraLooks = false
    }

    /** Release Filament; the view is dead afterwards. A scene it showed stays usable and draws nothing. */
    public fun dispose() {
        if (disposed) return
        disposed = true
        stopLoop()
        followDisplay(false)
        // The scene may outlive the view (its owner keeps it): it must not reach this engine again.
        scene?.detach(bridge)
        uiHelper.detach()
        keepTextureUntilDriverDone()
        frameFence?.let { bridge.engine.destroyFence(it) }
        frameFence = null
        bridge.shared.unwatch(frameQueue)
        MemoryTrim.unregister(this)
        bridge.dispose()
    }

    /** View px → dp, the scene's unit. */
    private val density: Float get() = resources.displayMetrics.density

    /**
     * Buffer pixels a dp spans on screen for a buffer [bufferWidth] wide: the density at the layout's
     * size, the pixel scale when the buffer is smaller — what a point of pixelation is in this frame. The buffer
     * fills the inner size (the view's less its padding).
     */
    private fun pixelsPerDp(bufferWidth: Int): Float {
        val inner = innerWidth(width)
        return if (inner > 0) bufferWidth * density / inner else density
    }

    /**
     * The scene's view is the picture drawn: the inner size (less the padding), in dp — its shape is the frame's,
     * whose camera the scene's off-frame rule and its picking follow (the core takes the projection's aspect from it).
     */
    private fun reportSize() {
        val s = scene?.takeUnless { it.isClosed } ?: return
        val w = innerWidth(width)
        val h = innerHeight(height)
        if (w > 0 && h > 0) s.setViewport(w / density, h / density)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = scene?.takeUnless { it.isClosed } ?: return super.onTouchEvent(event)
        val steps = finger.feed(event)
        if (steps.isEmpty()) return super.onTouchEvent(event)
        val d = density
        for (step in steps) {
            // From the picture's corner: the scene's view is the inner size (`reportSize`).
            lastX = (step.x - paddingLeft) / d; lastY = (step.y - paddingTop) / d
            s.pointer(step.phase, lastX, lastY)
        }
        return true
    }

    // The first surface, last: the callbacks above must exist before `UiHelper` can call them.
    init {
        target = newTarget()
        attachSurface(target)
    }

    public companion object {
        /**
         * [synchronousBuild] of every view made from now on: `true` (the default) = scenes built on the main thread
         * inside the setter; `false` = built off the main thread (the option). Set it before the first view.
         */
        @JvmStatic
        @Volatile
        public var defaultSynchronousBuild: Boolean = true

        /** Filament's Vulkan backend needs 1.1; older drivers on Android 7–9 are where it aborts. */
        private const val VULKAN_1_1 = (1 shl 22) or (1 shl 12)

        internal fun supportsVulkan(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_1)
    }
}

/** The process runs on an Android emulator (the backend choice, and the bridge's shadows on the emulator's GL). */
internal fun isEmulator(): Boolean {
    val hw = Build.HARDWARE.lowercase()
    return hw.contains("ranchu") || hw.contains("goldfish") || hw.contains("cutf") ||
        Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("Emulator") ||
        Build.MODEL.contains("Android SDK built for")
}
