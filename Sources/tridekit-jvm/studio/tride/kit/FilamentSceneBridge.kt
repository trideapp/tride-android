/**
 * `FilamentSceneBridge(backend, target)` — Filament for one scene on the process's shared engine (`SharedEngine`): its
 * View, Scene and the view's own camera, the frame ([render]) into the view's `SurfaceTarget`, which `takeTarget` hands to
 * the next scene's bridge. The frame executor ([loadFrameExecutor]) builds and writes the scene and its look from the
 * core's packets; the bridge keeps the View and Scene themselves, the size, the pace, the swap chain and its clear.
 *
 * Non-obvious constraints:
 *   - The View's camera, options, grading and light are the executor's: Filament's Java objects keep what Java gave them
 *     last and say nothing of it, so the camera drawn is asked of the View itself (`viewCameraEntity`).
 *   - The default camera is the core's framing, asked at load and when the aspect changes, until `useFreeCamera`.
 *   - Behind the scene the frame is cleared to (0, 0, 0, 0): the background is the scene's environment.
 *   - An `Engine.Builder` that throws falls back to OpenGL; a Vulkan driver failure inside Filament aborts. Shaders
 *     compile synchronously: the first frame an on-demand host asks for is complete.
 */
package studio.tride.kit

import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.View
import com.google.android.filament.Viewport
import studio.tride.core.TrideDefaultFraming
import studio.tride.core.TrideRenderSettings
import kotlin.math.max

private const val TAG = TrideLog.BRIDGE

/** The default camera's lens before the core framed the scene: 45°, as the core's framing and iOS. */
private const val DEFAULT_VIEW_YFOV = Math.PI / 4

/** The bridge's default camera, as the runtime's host camera for picking. */
internal class HostCameraPose(val position: DoubleArray, val rotation: DoubleArray, val yfov: Double)

internal class FilamentSceneBridge(
    preferredBackend: Engine.Backend,
    target: SurfaceTarget? = null,
) {
    companion object {
        /** Frames drawn after dynamic resolution is turned on before the bridge looks for frame times. */
        private const val FRAME_TIME_CHECK_FRAMES = 30L
    }

    /** The process's engine and what its views share; this bridge is one view on it. */
    internal val shared: SharedEngine = SharedEngine.acquire(preferredBackend)
    val engine: Engine get() = shared.engine
    val backend: Engine.Backend get() = shared.backend
    /** The view's swap chain and Renderer; `null` once handed to the next scene's bridge (`takeTarget`). */
    private var target: SurfaceTarget? = target ?: SurfaceTarget(shared)
    private val surface: SurfaceTarget get() = target ?: error("the bridge handed its surface on")
    val filamentScene: Scene
    private val view: View
    private val defaultCameraEntity: Int
    private val defaultCamera: Camera
    private var width = 1
    private var height = 1
    /** Buffer pixels per dp (the scene's point): the screen's density, or the host's pixel scale. */
    private var pixelsPerPoint = 1f
    private var disposed = false
    internal val isDisposed: Boolean get() = disposed

    /** The scene's diagnostics sink for loading problems (subject, message); logcat when none. */
    var onLoadProblem: ((String, String) -> Unit)? = null
    private fun loadProblem(subject: String, message: String) {
        onLoadProblem?.invoke(subject, message) ?: TrideLog.warning(TAG) { message }
    }

    /** What this scene drew in this view ([frameStats]). */
    internal val frameCounters = FrameCounters()

    /** The frame count at which [watchFrameTime] looks for timed frames; -1 = not watching. */
    private var frameTimeCheckAt = -1L

    /** A render notice for the scene's diagnostics (subject, message); `null` = the log. */
    var onRenderNotice: ((String, String) -> Unit)? = null

    /** Something changed since the last frame that went out: a tick moved the scene, a resize, an attached surface. */
    private var changed = true

    /** The executor's word on the last frame: nothing need change, the still picture takes one more. */
    private var settles = false

    /** A frame is due: something changed, or the picture still settles. Set it when something changed. */
    var needsRender: Boolean
        get() = changed || settles
        set(value) {
            val woke = value && !needsRender
            changed = value
            if (!value) settles = false
            if (woke) onWake?.invoke()
        }

    /** Nobody draws the frames the picture still took: its executor went, or its engine is lost. */
    internal fun nothingSettles() { settles = false }

    /**
     * A frame became due ([needsRender] turned on) or the scene started playing: a host whose frame loop stands
     * while nothing is due (the desktop's offscreen view) starts it again. Main thread; Android's view never stands.
     */
    var onWake: (() -> Unit)? = null

    /** The executor asked for an `apply` while a frame was prepared, to carry a warning of the look: the scene's pump. Main thread. */
    internal var onApplyAsked: (() -> Unit)? = null

    /**
     * The view's frame loop stands because its window is hidden — the app in the background (Android's view sets it;
     * the desktop's never does). The frame executor's R6 pump waits meanwhile and runs once the loop is back
     * (no `apply` in the background, so the 10 s of a question do not run there). Main thread.
     */
    var loopStanding = false

    /** The scene's executor ended before it had a whole frame: the surface keeps the picture of the one before, or none. */
    internal var keepsPicture = false

    /** The frame executor drawing the scene, `null` before a build made it; closed first at [dispose]. */
    internal var frameExecutor: FrameExecutor? = null
        private set

    /**
     * The scene drawn from the core's packets: the executor made on this view's Scene and View, its channel requested on
     * [port] through [functions]; `null` when there is no executor here or the core refuses it. The executor holds the scene's active camera on the View and gives the default
     * camera back when the scene looks through none; it draws the environment, writes the View's options and runs the
     * pixelation passes.
     */
    internal fun loadFrameExecutor(
        functions: Long, port: Long, resources: FrameExecutor.Resources, keepCamera: Boolean = false,
    ): FrameExecutor? {
        check(!disposed) { "FilamentSceneBridge is disposed" }
        check(frameExecutor == null) { "re-load is not supported — create a new bridge" }
        val executor = FrameExecutor.open(shared.frameExecutors, filamentScene, view, functions, port, resources) ?: return null
        frameExecutor = executor
        if (!keepCamera) {
            framedAspect = 0.0
            poseTaken = false
            frameDefaultCamera()
        }
        needsRender = true
        TrideLog.info(TAG) { "the scene draws through the frame executor" }
        return executor
    }

    /** The core's default camera for a view aspect (`TrideScene.defaultFraming`); set by the scene before its build. */
    var framingFor: ((Double) -> TrideDefaultFraming)? = null
    /** The aspect the default camera was last framed for; 0 = not framed for this scene yet. */
    private var framedAspect = 0.0
    /** The last framing: an orbit turns about its centre, starting from its pose; null = not framed yet. */
    private var framed: Framing? = null
    /** `useFreeCamera` took a scene camera's pose over: `framed` is that pose, no reframing on resize. */
    private var poseTaken = false
    /**
     * The view looks through its own camera, the default one (its free camera): the scene sends
     * it to the core as looking, otherwise as framing. The View is not switched here — the core's next packet does that.
     */
    var hostCameraLooks = false

    init {
        filamentScene = engine.createScene()
        defaultCameraEntity = EntityManager.get().create()
        defaultCamera = engine.createCamera(defaultCameraEntity)
        defaultCamera.setExposure(16f, 1f / 125f, 100f)
        view = engine.createView()
        view.scene = filamentScene
        view.camera = defaultCamera
        // The emulator's OpenGL draws a frame with any shadow map black: off before the executor leads the View, which
        // keeps them off (`engineShare`), so a scene without settings has none either.
        if (shared.emulatorGl) view.setShadowingEnabled(false)
        view.setScreenSpaceRefractionEnabled(true)
        resize(width, height)
    }

    /** The view's swap chain and Renderer for the next scene's bridge; this one draws no more. */
    fun takeTarget(): SurfaceTarget? = target.also { target = null }

    // ---------------------------------------------------------------------------------------------
    // Surface / size / render loop
    // ---------------------------------------------------------------------------------------------

    /**
     * The swap chain on [surface], made anew: a new surface, or the same one resized (Vulkan reads its size
     * when the swap chain is made). The one before leaves the window first, in the engine's command order.
     */
    fun attachSurface(surface: Any, flags: Long) {
        if (disposed) return
        this.surface.attach(surface, flags)
        needsRender = true
    }

    /** A swap chain without a window, [width] × [height] (desktop: [readBack] copies each frame into the app's window). */
    fun attachHeadless(width: Int, height: Int, flags: Long) {
        if (disposed) return
        this.surface.attachHeadless(width, height, flags)
        needsRender = true
    }

    /** Called on every drawn frame before `endFrame` (a host that copies the frame reads the swap chain here); `null` on Android. */
    var readBack: ((Renderer) -> Unit)? = null

    /** The window goes; [waitForDriver] = the driver must be out of it on return (a SurfaceView's, `SurfaceTarget`). */
    fun detachSurface(waitForDriver: Boolean = true) {
        if (disposed) return
        // The app went to the background (or the view off screen): the pixelation targets go with the
        // surface; the first frame on the next one builds them again.
        frameExecutor?.releaseTargets()
        target?.detach(waitForDriver)
    }

    /**
     * The view is far from the screen, or the system asked for memory: the swap chain, the Renderer and the
     * pixelation targets go, the window and the scene stay; `attachSurface` makes them again.
     */
    fun giveBackSurface() {
        if (disposed) return
        frameExecutor?.releaseTargets()
        target?.giveBack()
    }

    /** A swap chain to draw on; a swap chain or a Renderer held (checks and the view's distance rule). */
    val hasSwapChain: Boolean get() = target?.swapChain != null
    val holdsGpu: Boolean get() = target?.holdsGpu == true
    /** Swap chains made on the view so far (checks). */
    internal val swapChainsMade: Int get() = target?.swapChainsMade ?: 0

    /** The buffer is [w] × [h] pixels, [pixelsPerPoint] of them a dp (pixelation's block side). */
    fun resize(w: Int, h: Int, pixelsPerPoint: Float = this.pixelsPerPoint) {
        if (disposed) return
        width = max(1, w)
        height = max(1, h)
        this.pixelsPerPoint = pixelsPerPoint
        view.viewport = Viewport(0, 0, width, height)
        val aspect = width.toDouble() / height.toDouble()
        // Another aspect frames the scene anew (a portrait view stands further back); the same one keeps an orbit,
        // and a pose taken over by `useFreeCamera` stays where it is with its lens on the new aspect.
        if (!poseTaken && aspect != framedAspect) frameDefaultCamera() else framed?.let { applyDefaultLens(it) }
        // The executor's camera and pixelation targets follow the View's size before each frame (`beforeFrame`).
        needsRender = true
    }

    /** The executor and every object it made go; the bridge loads nothing more (a build let go before it applied). */
    internal fun closeFrameExecutor() {
        frameExecutor?.close()
        frameExecutor = null
        nothingSettles()
        needsRender = true
    }

    /**
     * GPU time of the frames Filament timed (`Renderer.getFrameInfoHistory`, at most its last 16): frame id →
     * milliseconds — frame-cost probes (the pixelation pass's cost on a phone).
     */
    internal fun gpuFrameMillis(): Map<Int, Double> = if (disposed) emptyMap() else target?.gpuFrameMillis().orEmpty()

    /**
     * The scene's frame statistics in this view: the counters (the GPU time of each frame timed and the ticks added
     * up among them), the GPU time of the last frame Filament timed and the dynamic resolution scale it drew at (1
     * while dynamic resolution is off); `null` once disposed.
     */
    internal fun frameStats(): TrideFrameStats? {
        if (disposed) return null
        val t = target ?: return null
        val drOn = renderSettingsShown?.dynamicResolution?.enabled == true
        val scale = if (drOn) view.getLastDynamicResolutionScale(scaleScratch) else null
        return TrideFrameStats(
            framesDrawn = frameCounters.framesDrawn,
            framesDroppedByGpu = frameCounters.framesDroppedByGpu,
            vsyncsMissed = frameCounters.vsyncsMissed,
            stepsLate = frameCounters.stepsLate,
            gpuMillis = t.lastGpuMillis(),
            targetFrameMillis = 1000.0 * t.frameInterval / t.displayRefreshRate,
            resolutionScaleX = scale?.get(0) ?: 1f,
            resolutionScaleY = scale?.get(1) ?: 1f,
            gpuFramesTimed = frameCounters.gpuFramesTimed,
            gpuMillisTotal = if (frameCounters.gpuFramesTimed > 0) frameCounters.gpuNanosTotal / 1e6 else null,
            ticks = frameCounters.ticks,
            tickMillis = frameCounters.tickNanos / 1e6,
        )
    }

    private val scaleScratch = FloatArray(2)

    /**
     * Look, 30 frames drawn from now, whether Filament timed any frame: without frame times its dynamic resolution
     * stays off, and the scene hears it once ([onRenderNotice]).
     */
    internal fun watchFrameTime() {
        if (!disposed) frameTimeCheckAt = frameCounters.framesDrawn + FRAME_TIME_CHECK_FRAMES
    }

    private fun checkFrameTime() {
        frameTimeCheckAt = -1L
        if (target?.timesFrames() != false) return
        val message = "dynamic resolution is on, but this GPU backend (${shared.backend}) times no frame: " +
            "Filament keeps the full resolution"
        onRenderNotice?.invoke("dynamicResolution", message) ?: TrideLog.warning(TAG) { message }
    }

    /** Holds Filament's driver thread for [nanos] — a driver stuck in a long frame, as SwiftShader's first (tests). */
    internal fun stallDriver(nanos: Long) { if (!disposed) target?.stallDriver(nanos) }

    /** The display refresh rate and frame interval Filament holds (`setFrameRate`); 60 and 1 = its own defaults. */
    val displayRefreshRate: Float get() = target?.displayRefreshRate ?: 60f
    val frameInterval: Int get() = target?.frameInterval ?: 1

    /**
     * The view's pace (`RenderRate.filamentPace`): dynamic resolution aims at `1000 × interval / refreshRate` ms of
     * GPU time. Held by the view's Renderer: a surface going and coming, and the next scene, keep it.
     */
    fun setFrameRate(refreshRate: Float, interval: Int) {
        if (!disposed) target?.setFrameRate(refreshRate, interval)
    }

    private val renderer: Renderer get() = surface.renderer ?: error("the view holds no Renderer now (given back far from the screen)")

    /** The frame-rate options and refresh rate the renderer holds now (checks). */
    internal val frameRateOptionsShown: Renderer.FrameRateOptions get() = renderer.frameRateOptions
    internal val displayInfoShown: Renderer.DisplayInfo get() = renderer.displayInfo

    /** One frame when a swap chain is attached; `false` when Filament skipped it (too soon after the last). */
    fun render(frameTimeNanos: Long): Boolean {
        if (disposed) return false
        if (keepsPicture) {
            needsRender = false
            return false
        }
        val renderer = target?.renderer ?: return false
        val sc = target?.swapChain ?: return false
        val executor = frameExecutor ?: return false
        if (executor.beforeFrame(pixelsPerPoint)) onApplyAsked?.invoke()
        if (!renderer.beginFrame(sc, frameTimeNanos)) {
            frameCounters.frameBegun(drawn = false)
            return false
        }
        frameCounters.frameBegun(drawn = true)
        if (frameCounters.framesDrawn == frameTimeCheckAt) checkFrameTime()
        executor.render(renderer)
        readBack?.invoke(renderer)
        renderer.endFrame()
        target?.countGpuFrames(frameCounters)
        shared.drewFrame()
        settles = executor.frameDrawn(changed)
        changed = false
        return true
    }

    /** The scene's objects go; the view's surface target too unless handed on (`takeTarget`); the engine stays. */
    fun dispose() {
        if (disposed) return
        disposed = true
        // The executor's objects go first, every one once; the engine's share outlives it.
        frameExecutor?.close()
        frameExecutor = null
        engine.destroyView(view)
        engine.destroyScene(filamentScene)
        engine.destroyCameraComponent(defaultCameraEntity)
        EntityManager.get().destroy(defaultCameraEntity)
        target?.destroy()
        target = null
        shared.release()
    }

    // ---------------------------------------------------------------------------------------------
    // The view's own camera
    // ---------------------------------------------------------------------------------------------

    /** The default camera framed now ([framingFor] at the buffer's aspect): a build's first tick sends its pose. */
    fun frameDefaultCameraNow() { if (!disposed) frameDefaultCamera() }

    /** Pose and lens of the default camera from the core's framing at the buffer's aspect. */
    private fun frameDefaultCamera() {
        val ask = framingFor ?: return
        val aspect = width.toDouble() / height.toDouble()
        val next = try {
            DefaultFraming.of(ask(aspect))
        } catch (e: Exception) {
            loadProblem("defaultFraming", "the default camera could not be framed (${e.message}) — it keeps its last pose")
            return
        }
        framedAspect = aspect
        framed = next
        applyDefaultLens(next)
        poseDefaultCamera(next.pose)
        needsRender = true
    }

    /** The default camera's perspective lens at the buffer's aspect. */
    private fun applyDefaultLens(framing: Framing) {
        val aspect = width.toDouble() / height.toDouble()
        defaultCamera.setProjection(Math.toDegrees(framing.yfov), aspect, framing.near, framing.far, Camera.Fov.VERTICAL)
    }

    /** Place the framing camera and focus it where it looks (eye → the framing centre). */
    private fun poseDefaultCamera(pose: FramingPose) {
        val e = pose.eye
        val c = pose.center
        defaultCamera.lookAt(e[0], e[1], e[2], c[0], c[1], c[2], 0.0, 1.0, 0.0)
        defaultCamera.setFocusDistance(pose.focusDistance.toFloat())
    }

    /**
     * Orbit the default camera about the framed centre: (0, 0, 1) is the framed pose, eye above the centre
     * included (after `useFreeCamera`, the pose it took over); yaw / pitch radians from there, `distanceScale` ×
     * its eye → centre distance. The default camera moves whatever the View shows: it is the host's own camera.
     */
    fun setViewCameraOrbit(yaw: Double, pitch: Double, distanceScale: Double) {
        val framing = framed
        if (disposed || framing == null || framing.orbitStart.distance <= 0) return
        poseDefaultCamera(DefaultFraming.orbit(framing, yaw, pitch, max(distanceScale, 0.05)))
        needsRender = true
    }

    /**
     * The host's free camera, starting where the camera the View shows stands (iOS
     * `useFreeCamera`): from a scene camera the default camera takes its pose and perspective lens (an orthographic one
     * keeps the default lens), and orbit (0, 0, 1) is that pose — about the point on its view axis nearest the framed
     * centre (the framing distance, at least 1, when that centre is behind it). No jump on the first drag. The pose
     * and lens are read from the Filament camera on the View, not from a record of the scene's: that is the camera drawn.
     * Sets [hostCameraLooks]; the View itself moves with the core's next packet.
     */
    fun useFreeCamera() {
        if (disposed) return
        hostCameraLooks = true
        val shown = drawnCamera()
        if (shown.entity == defaultCamera.entity) return
        // World model matrix, column-major: translation = column 3, up = +Y (column 1), view axis = -Z (column 2).
        val m = modelMatrix(shown)
        val eye = DoubleArray(3) { m[12 + it].toDouble() }
        val forward = TrideMath.normalize3(DoubleArray(3) { -m[8 + it].toDouble() })
        val up = DoubleArray(3) { m[4 + it].toDouble() }
        val last = framed
        val centre = last?.pose?.center ?: DoubleArray(3)
        val along = (0 until 3).sumOf { (centre[it] - eye[it]) * forward[it] }
        val distance = if (along > 1e-3) along else max(last?.orbitStart?.distance ?: 0.0, 1.0)
        // A perspective projection's w row is (0, 0, -1, 0): column-major element 11 is -1.
        val perspective = shown.getProjectionMatrix(DoubleArray(16))[11] < -0.5
        val taken = Framing(
            pose = FramingPose(eye, DoubleArray(3) { eye[it] + forward[it] * distance }),
            yfov = if (perspective) Math.toRadians(shown.getFieldOfViewInDegrees(Camera.Fov.VERTICAL).toDouble()) else last?.yfov ?: DEFAULT_VIEW_YFOV,
            near = if (perspective) shown.near.toDouble() else last?.near ?: shown.near.toDouble(),
            far = if (perspective) shown.cullingFar.toDouble() else last?.far ?: shown.cullingFar.toDouble(),
        )
        framed = taken
        poseTaken = true
        defaultCamera.lookAt(
            eye[0], eye[1], eye[2],
            eye[0] + forward[0], eye[1] + forward[1], eye[2] + forward[2],
            up[0], up[1], up[2],
        )
        // Eye → the orbit centre it now turns about.
        defaultCamera.setFocusDistance(distance.toFloat())
        applyDefaultLens(taken)
        needsRender = true
    }

    fun defaultCameraPose(): HostCameraPose = cameraPose(defaultCamera)

    /** The camera the view draws through now — the active scene camera, or the default one. */
    fun drawnCameraPose(): HostCameraPose = cameraPose(drawnCamera())

    /**
     * The entity of the camera the view draws through now: the executor puts the scene's active camera on the View
     * itself, and Filament's Java View keeps the camera Kotlin last handed it, so the View is asked.
     */
    internal val viewCameraEntity: Int
        get() = FrameExecutor.viewCameraEntity(view)

    /** The camera the view draws through now ([viewCameraEntity]), the default one when Filament names none. */
    private fun drawnCamera(): Camera = engine.getCameraComponent(viewCameraEntity) ?: defaultCamera

    private fun cameraPose(camera: Camera): HostCameraPose {
        check(!disposed) { "FilamentSceneBridge is disposed" }
        val m = modelMatrix(camera)
        val (t, r, _) = TrideMath.decomposeTRS(m)
        val yfov = Math.toRadians(camera.getFieldOfViewInDegrees(Camera.Fov.VERTICAL).toDouble())
        return HostCameraPose(t, r, yfov)
    }

    /** [camera]'s model matrix (column-major), each element rounded to single precision as the engine's float copy is. */
    private fun modelMatrix(camera: Camera): FloatArray {
        val m = camera.getModelMatrix(DoubleArray(16))
        return FloatArray(16) { m[it].toFloat() }
    }

    // ---------------------------------------------------------------------------------------------
    // What Filament holds, for checks
    // ---------------------------------------------------------------------------------------------

    /** The world matrix (column-major) of [entity] as the TransformManager composes it; `null` without one (checks). */
    fun worldTransformOf(entity: Int): FloatArray? {
        if (disposed || entity == 0) return null
        val tm = engine.transformManager
        if (!tm.hasComponent(entity)) return null
        return tm.getWorldTransform(tm.getInstance(entity), FloatArray(16))
    }

    /**
     * Where the light on [e] shines from and towards in the world, `[px, py, pz, dx, dy, dz]`: its own position and
     * direction through the entity's world transform (none: as set). For checks; `null` for an entity without a light.
     */
    internal fun lightWorldPose(e: Int): DoubleArray? {
        val lm = engine.lightManager
        if (disposed || e == 0 || !lm.hasComponent(e)) return null
        val li = lm.getInstance(e)
        val p = lm.getPosition(li, FloatArray(3))
        val d = lm.getDirection(li, FloatArray(3))
        val tm = engine.transformManager
        val w = if (tm.hasComponent(e)) tm.getWorldTransform(tm.getInstance(e), FloatArray(16)) else floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        val pos = DoubleArray(3) { r -> (w[r] * p[0] + w[4 + r] * p[1] + w[8 + r] * p[2] + w[12 + r]).toDouble() }
        val dir = TrideMath.normalize3(DoubleArray(3) { r -> (w[r] * d[0] + w[4 + r] * d[1] + w[8 + r] * d[2]).toDouble() })
        return pos + dir
    }

    /** The light on [e] shines: the entity is in the Filament scene (checks). */
    internal fun lightShines(e: Int): Boolean = filamentScene.hasEntity(e)

    /** The model matrix (column-major) of the Camera component on [e] as it draws (checks). */
    internal fun cameraWorld(e: Int): FloatArray? = engine.getCameraComponent(e)?.let(::modelMatrix)

    /** The projection and view matrices (column-major) of the camera the view draws with now (checks). */
    internal fun viewCameraMatrices(): Pair<DoubleArray, DoubleArray> {
        val camera = drawnCamera()
        return camera.getProjectionMatrix(DoubleArray(16)) to camera.getViewMatrix(DoubleArray(16))
    }

    /** The viewport Filament's view draws now (checks). */
    internal val viewportShown: Viewport get() = view.viewport

    /** The scaling of the Camera component on [e] (`[x, y, …]`, checks); `null` without one. */
    internal fun cameraScaling(e: Int): DoubleArray? = engine.getCameraComponent(e)?.getScaling(null)

    /** The last frame was drawn in blocks (checks). */
    internal val pixelates: Boolean get() = frameExecutor?.pixelates == true

    /**
     * The settings the packet writes on the View (the core's, with the host's knobs; `null` = the scene sets none), the
     * live leaves aside: kept for what this host does by them (dynamic resolution's statistics), written nowhere.
     */
    internal var renderSettingsShown: TrideRenderSettings? = null
        private set

    fun settingsFromPacket(settings: TrideRenderSettings?) {
        if (disposed) return
        renderSettingsShown = settings
    }
}
