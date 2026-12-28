/**
 * `FrameExecutor` — one scene of one view drawn from the core's frame packets by the C++ executor
 * (`packages/bridges/tride-exec`: `libtride-exec.so` on Android, inside `tride-desktop` on the desktop JVM)
 * through its JNI face.
 *
 * Public API (internal):
 *   - `FrameExecutor.available` — the natives are here (`libtride-exec.so` of the AAR; the desktop JVM's library).
 *   - `FrameExecutor.engineShare(engine, provider)` / `releaseEngineShare(share)` — what one Engine's executors share
 *     (`SharedEngine.frameExecutors`).
 *   - `FrameExecutor.open(share, scene, view, functions, port, builtIns, resources)` — on the Engine's thread; `null` when
 *     the core refuses the channel; it leads the View (sky, light, options, grading, pixelation are the packet's).
 *     `prepare()` (the tick queue), `apply(untilNs)`, `beforeFrame(pixelsPerPoint)`, `render(renderer)`,
 *     `releaseTargets()`, `supply`, `supplyPhoto`, `setPaused`, `counts()`, `entityOf(frameHandle)`, `journalStart()` /
 *     `journalCut()`, `close()` (the Engine's thread); `FrameExecutor.viewCameraEntity(view)` — the View's camera.
 *   - `FrameExecutor.Resources` — who answers the executor's questions (`ExecutorResources`); `Buffer`:
 *     the executor's memory (`newBuffer`, `bufferView`, `releaseBuffer`, `decode`), any thread.
 *
 * Non-obvious constraints:
 *   - `close` waits for a `prepare` that runs and makes later ones do nothing: the tick queue may still hold the
 *     executor when the view goes.
 *   - No call goes into Kotlin from the executor: `apply` supplies the answers that came, applies, and hands the
 *     questions it asks to the resources, all at once, which read and decode off the main thread.
 *   - `apply` is told when its caller's share of a frame ends, never how long it may take: the executor gets what is
 *     left as it begins (`tride_exec_apply`).
 */
package studio.tride.kit

import com.google.android.filament.Engine
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.View
import com.google.android.filament.gltfio.UbershaderProvider

internal class FrameExecutor private constructor(private var handle: Long, private val resources: Resources?) {
    /** Who answers the executor's questions. */
    interface Resources {
        /** The built-in package ids the host answers for. */
        val builtInIds: IntArray

        /** The answers that came since the last call, supplied to [executor] on the Engine's thread. */
        fun supplyTo(executor: FrameExecutor)

        /** The questions one [apply] gave out, in their order; read and decoded off the Engine's thread, photos not. */
        fun ask(executor: FrameExecutor, questions: List<Question>)

        /** The executor is closed: the answers left, and those still being made, are given back. */
        fun close()
    }

    /** A question of `resource_kind` [kind]. */
    class Question(val kind: Int, val id: Int, val revision: Long, val name: String)

    /**
     * What one [apply] did. [needsPack]: paused, and the core has something to hear (a failure, R8): the host packs
     * without time. [more]: answers are here that the share had no room for. [stalled]: the rest of a full frame did
     * not come in 10 s (R7), until a portion of it does.
     */
    class Applied(
        val status: Int,
        val packet: Int,
        val refused: Int,
        val pending: Int,
        val ready: Boolean,
        val needsPack: Boolean = false,
        val more: Boolean = false,
        val stalled: Boolean = false,
    )

    private val lock = Any()
    private val out = IntArray(8)
    private val kindsAndIds = IntArray(2 * WANTS_AT_ONCE)
    private val revisions = LongArray(WANTS_AT_ONCE)
    private val names = arrayOfNulls<String>(WANTS_AT_ONCE)

    val isClosed: Boolean get() = handle == 0L

    private var tookOne = false

    fun prepare(): Int = synchronized(lock) {
        if (handle == 0L) return MISUSE
        if (tookOne && restHeldForChecks) return EMPTY
        nativePrepare(handle).also { if (it == OK) tookOne = true }
    }

    private var askedOnce = false

    /** [untilNs]: the end of the caller's share of a frame (`System.nanoTime`), [NO_LIMIT] for none. */
    fun apply(untilNs: Long): Applied {
        if (handle == 0L) return Applied(MISUSE, 0, 0, 0, false)
        resources?.supplyTo(this)
        val status = nativeApply(handle, budgetUs(untilNs, System.nanoTime()), out)
        val applied = Applied(status, out[0], out[1], out[3], out[4] != 0, out[5] != 0, out[6] != 0, out[7] != 0)
        val asked = resources ?: return answerForChecks?.invoke(applied) ?: applied
        val questions = ArrayList<Question>()
        while (true) {
            val n = nativeWants(handle, kindsAndIds, revisions, names)
            if (n == 0) break
            if (!askedOnce) {
                askedOnce = true
                TrideLog.info("s0") { "first question t=${System.nanoTime()}" }
            }
            for (i in 0 until n) questions += Question(kindsAndIds[2 * i], kindsAndIds[2 * i + 1], revisions[i], names[i] ?: "")
        }
        if (questions.isNotEmpty()) asked.ask(this, questions)
        return answerForChecks?.invoke(applied) ?: applied
    }

    /**
     * An answer: [form] `BYTES`, `RGBA8` ([width] x [height]) or `NONE` with [failure]; [buffer] held once more by the
     * executor. False once closed or refused.
     */
    fun supply(kind: Int, id: Int, revision: Long, name: String, form: Int, width: Int, height: Int, failure: Int, buffer: Long): Boolean =
        handle != 0L && nativeSupply(handle, kind, id, revision, name, form, width, height, failure, buffer) == OK

    /** The app's picture of [name] under the [revision] `setImage` returned, in the same turn of the main thread (R5). */
    fun supplyPhoto(name: String, revision: Long, width: Int, height: Int, rgba: java.nio.ByteBuffer) {
        if (handle == 0L) return
        val buffer = bufferOf(rgba)
        if (buffer == 0L) return
        supply(PHOTO, 0, revision, name, RGBA8, width, height, 0, buffer)
        releaseBuffer(buffer)
    }

    fun setPaused(paused: Boolean) { if (handle != 0L) nativeSetPaused(handle, paused) }

    /**
     * Before `Renderer.beginFrame`, every frame: the scene camera's lens and the pixelation targets by the View's size now.
     * True: a warning of the look waits for an [apply], which a standing scene has to ask for.
     */
    fun beforeFrame(pixelsPerPoint: Float): Boolean = handle != 0L && nativeBeforeFrame(handle, pixelsPerPoint)

    /** Between `beginFrame` and `endFrame`: the scene's View, then the pixelation passes. */
    fun render(renderer: Renderer) { if (handle != 0L) nativeRender(handle, renderer.nativeObject) }

    /**
     * After each frame that went out, [changed] since the one before: whether the still picture takes one more, though
     * nothing changes. Effects that read the frames before are right some frames after a change.
     */
    fun frameDrawn(changed: Boolean): Boolean = handle != 0L && nativeFrameDrawn(handle, changed)

    /** The surface goes: the pixelation targets with it, until the next [beforeFrame]. */
    fun releaseTargets() { if (handle != 0L) nativeReleaseTargets(handle) }

    /** Whether the frame [beforeFrame] prepared is drawn in blocks. */
    val pixelates: Boolean get() = handle != 0L && nativePixelates(handle)

    /** The counters: the totals' line, then `kind applied refused skipped muted live` per kind. */
    fun counts(): String = if (handle == 0L) "" else nativeCounts(handle)

    /**
     * The Filament entity of the packets' handle [frameHandle] (`TrideScene.frameHandles` names each), 0 when the
     * executor has none for it: what a check reads the executor's objects by.
     */
    fun entityOf(frameHandle: Int): Int = if (handle == 0L) 0 else nativeEntityOf(handle, frameHandle)

    fun journalStart() { if (handle != 0L) nativeJournalStart(handle) }

    fun journalCut(): String? = if (handle == 0L) null else nativeJournalCut(handle)

    fun close() {
        synchronized(lock) {
            if (handle == 0L) return
            val status = nativeClose(handle)
            // Refused (a foreign thread): the executor is left, never destroyed twice.
            if (status != 0) TrideLog.error(TAG) { "close refused ($status): not on the engine's thread" }
            handle = 0L
        }
        resources?.close()
    }

    companion object {
        private const val TAG = "FrameExecutor"
        const val OK = 0
        const val EMPTY = 4
        const val MISUSE = 3
        const val STREAM_FAILED = 5
        const val ENGINE_LOST = 6
        private const val WANTS_AT_ONCE = 32

        /** No end of a share: a call the app itself waits for. */
        const val NO_LIMIT = Long.MAX_VALUE

        /** What is left at [nowNs] of a share that ends at [untilNs], µs: 0 past its end. */
        fun budgetUs(untilNs: Long, nowNs: Long): Int =
            if (untilNs == NO_LIMIT) Int.MAX_VALUE else ((untilNs - nowNs) / 1_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        /** `resource_kind` (`tride_exec.h`). */
        const val PICTURE = 0
        const val PHOTO = 1
        const val KTX = 2
        const val PACKAGE = 3
        const val BUILT_IN = 4

        /** An answer's form and `resource_failure`. */
        const val BYTES = 0
        const val RGBA8 = 1
        const val NONE = 2
        const val MISSING = 0
        const val UNDECODABLE = 1
        const val MEMORY = 5

        /** A buffer of the executor's (R3) of [size] bytes, held once; 0 without memory. Any thread. */
        fun newBuffer(size: Long): Long = nativeBufferNew(size).also { if (it != 0L) buffersHeld.incrementAndGet() }

        /** A direct buffer over [buffer]'s bytes, to fill before `supply`; it lives while [buffer] is held. */
        fun bufferView(buffer: Long): java.nio.ByteBuffer? = nativeBufferView(buffer)

        fun releaseBuffer(buffer: Long) {
            if (buffer == 0L) return
            nativeBufferRelease(buffer)
            buffersHeld.decrementAndGet()
        }

        /** The buffers this side holds now (checks): native memory no garbage collection gives back. */
        internal val buffersHeld = java.util.concurrent.atomic.AtomicInteger()

        /** [bytes] copied into a new buffer, held once; 0 without memory (the heap's for the view of it too). */
        fun bufferOf(bytes: java.nio.ByteBuffer): Long {
            val from = bytes.duplicate()
            val buffer = newBuffer(bytes.remaining().toLong())
            if (buffer == 0L) return 0L
            val view = try { bufferView(buffer) } catch (e: OutOfMemoryError) { null }
            // Without it the bytes stay unwritten: given back, never supplied.
            if (view == null) {
                releaseBuffer(buffer)
                return 0L
            }
            view.put(from)
            return buffer
        }

        /**
         * [bytes] of a PNG or JPEG decoded to RGBA8 (R4) on the caller's thread: the buffer, held once, or 0; [out] the
         * failure (0 none), the width and the height.
         */
        fun decode(bytes: ByteArray, out: IntArray): Long = nativeDecode(bytes, out)

        /**
         * Whether the executor's natives are in this process: Android loads `libtride-exec.so`; the desktop JVM has them
         * in its one library (`tride-desktop`), loaded with the engine before this is first asked.
         */
        val available: Boolean by lazy {
            try {
                System.loadLibrary("tride-exec")
            } catch (e: UnsatisfiedLinkError) {
                TrideLog.debug(TAG) { "no libtride-exec here: ${e.message}" }
            }
            try {
                nativeEngineRelease(0L)
                true
            } catch (e: UnsatisfiedLinkError) {
                TrideLog.debug(TAG) { "no frame executor here: ${e.message}" }
                false
            }
        }

        /** `TRIDE_EXEC_NO_SHADOWS`: this device draws no shadow map. */
        private const val NO_SHADOWS = 2

        /** What the executors of [engine] share, 0 without them; [noShadows]: the device draws no shadow map. */
        fun engineShare(engine: Engine, provider: UbershaderProvider, noShadows: Boolean): Long {
            if (!available) return 0L
            val share = nativeEngineCreate(engine.nativeObject, provider.nativeObject)
            if (share != 0L && noShadows) nativeEngineSetLimits(share, NO_SHADOWS)
            return share
        }

        /** Memory is short: the colour gradings no View shows go. */
        fun trimEngineShare(share: Long) { if (share != 0L) nativeEngineTrim(share) }

        /** Checks: a core with nothing more to take — every packet after an executor's first waits in it while this is up. */
        @Volatile
        internal var restHeldForChecks = false

        /** Checks: hears each executor before its first packet (a journal begins before the first object). Main thread. */
        @Volatile
        internal var openedForChecks: ((FrameExecutor) -> Unit)? = null

        /** Checks: the word the scene hears in the place of an `apply`'s own — a `stalled` without its 10 s. */
        @Volatile
        internal var answerForChecks: ((Applied) -> Applied)? = null

        /** The scene problem a host tells on `stalled`, the same on every host: the executor's code and words. */
        class StalledProblem(val code: String, val words: String)

        val stalledProblem: StalledProblem by lazy { nativeStalledProblem().let { StalledProblem(it[0], it[1]) } }

        fun releaseEngineShare(share: Long): Int = if (share == 0L) OK else nativeEngineRelease(share)

        fun open(share: Long, scene: Scene, view: View, functions: Long, port: Long, resources: Resources): FrameExecutor? {
            if (share == 0L || functions == 0L || port == 0L) return null
            val handle = nativeCreate(share, scene.nativeObject, view.nativeObject, functions, port, resources.builtInIds)
            if (handle == 0L) return null
            // Before the first `apply`: the look of the scene is the packet's alone, this host writes none of it.
            nativeSetLeadsView(handle, true)
            return FrameExecutor(handle, resources).also { openedForChecks?.invoke(it) }
        }

        /**
         * The entity of the camera [view] looks through now, 0 without one or without the executor's library: Filament's
         * Java View keeps the camera Java last handed it, while the executor puts the scene's active camera on the View
         * itself.
         */
        fun viewCameraEntity(view: View): Int = if (available) nativeViewCamera(view.nativeObject) else 0

        @JvmStatic private external fun nativeEngineCreate(engine: Long, provider: Long): Long
        @JvmStatic private external fun nativeEngineRelease(share: Long): Int
        @JvmStatic private external fun nativeCreate(
            share: Long, scene: Long, view: Long, functions: Long, port: Long, builtIns: IntArray,
        ): Long
        @JvmStatic private external fun nativeWants(handle: Long, kindsAndIds: IntArray, revisions: LongArray, names: Array<String?>): Int
        @JvmStatic private external fun nativeSupply(
            handle: Long, kind: Int, id: Int, revision: Long, name: String, form: Int, width: Int, height: Int, failure: Int,
            buffer: Long,
        ): Int
        @JvmStatic private external fun nativeBufferNew(size: Long): Long
        @JvmStatic private external fun nativeBufferView(buffer: Long): java.nio.ByteBuffer?
        @JvmStatic private external fun nativeBufferRelease(buffer: Long)
        @JvmStatic private external fun nativeDecode(bytes: ByteArray, out: IntArray): Long
        @JvmStatic private external fun nativePrepare(handle: Long): Int
        @JvmStatic private external fun nativeApply(handle: Long, budgetUs: Int, out: IntArray): Int
        @JvmStatic private external fun nativeStalledProblem(): Array<String>
        @JvmStatic private external fun nativeSetPaused(handle: Long, paused: Boolean)
        @JvmStatic private external fun nativeSetLeadsView(handle: Long, leads: Boolean)
        @JvmStatic private external fun nativeBeforeFrame(handle: Long, pixelsPerPoint: Float): Boolean
        @JvmStatic private external fun nativeRender(handle: Long, renderer: Long)
        @JvmStatic private external fun nativeFrameDrawn(handle: Long, changed: Boolean): Boolean
        @JvmStatic private external fun nativeReleaseTargets(handle: Long)
        @JvmStatic private external fun nativePixelates(handle: Long): Boolean
        @JvmStatic private external fun nativeEngineSetLimits(share: Long, limits: Int)
        @JvmStatic private external fun nativeEngineTrim(share: Long)
        @JvmStatic private external fun nativeCounts(handle: Long): String
        @JvmStatic private external fun nativeEntityOf(handle: Long, frameHandle: Int): Int
        @JvmStatic private external fun nativeViewCamera(view: Long): Int
        @JvmStatic private external fun nativeJournalStart(handle: Long)
        @JvmStatic private external fun nativeJournalCut(handle: Long): String
        @JvmStatic private external fun nativeClose(handle: Long): Int
    }
}
