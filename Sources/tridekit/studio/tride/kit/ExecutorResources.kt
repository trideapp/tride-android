/**
 * `ExecutorResources` — the answers to a scene's frame executor (`FrameExecutor.Resources`): built-in
 * packages and preset maps from the library's assets, the scene's pictures, maps and graph packages by the core's
 * `resourceBytes` (R2), the app's photos from its store (R5).
 *
 * Internal API:
 *   - `ExecutorResources.load(core, assets, landed, photo)` — the built-ins the library carries (`ExecutorBuiltIns`);
 *     `builtInIds` is what the executor offers; `landed` hears each answer, on the thread that made it (R6 pump).
 *   - `ask` — the questions of one `FrameExecutor.apply`, on the main thread: read and decoded (gltfio's `StbImage`,
 *     the same stb, until `libgltfio-jni.so` exports it to `tride_exec_decode`) on the `tride-exec-resources-*` threads
 *     (`AnswerQueue`), as many at once as the executor asks (R4), up to four; the answer left in a desk; a photo answered
 *     at once from the store. `readStartedForChecks` holds a read, `suppliedForChecks` hears its wait in the desk (checks).
 *   - `supplyTo(executor)` — at the start of the next `apply`: the desk's answers supplied. `close()` — with the
 *     executor: the answers left and those still being made are given back.
 *   - `awaitArrival(ns)` — a caller that must wait (the synchronous build): until an answer waits or [ns] passed, also
 *     with none on its way (the executor then waits for its uploads, which wake nothing here); `answerOnItsWay` — a
 *     question being read or decoded.
 *   - `ExecutorBuiltIns.offered(assets)` — the core's built-ins the library carries, listed once per process.
 *
 * Non-obvious constraints:
 *   - Nothing is read or decoded on the main thread, and nothing before the executor asks (R1). An answer is a buffer
 *     of the executor's (native memory): copied in once, read in place. Its file and pixels are in the app's heap first
 *     (64 MB for 4096 x 4096): no room there, it is read once more alone (`heapTurns`), then the answer is `MEMORY`.
 *   - The main thread wakes one thread per `apply`, never makes one (S21: 4 to 9 ms): `load` does, on the build thread.
 */
package studio.tride.kit

import com.google.android.filament.gltfio.StbImage
import studio.tride.core.TrideScene
import studio.tride.core.frameBuiltIns
import java.nio.ByteBuffer
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class ExecutorResources private constructor(
    private val core: TrideScene,
    private val assets: KitAssets?,
    /** Built-in id → its asset path. */
    private val builtIns: Map<Int, String>,
    /** An answer landed: the scene applies its executor at once. Any thread. */
    private val landed: () -> Unit,
    /** The app's picture of an image input at a revision, on the main thread. */
    private val photo: (String, Long) -> HostPixels?,
) : FrameExecutor.Resources {
    override val builtInIds: IntArray = builtIns.keys.sorted().toIntArray()

    /** One answer the background thread made, waiting for the main thread. */
    private class Answer(
        val kind: Int, val id: Int, val revision: Long, val name: String,
        val form: Int, val width: Int, val height: Int, val failure: Int, val buffer: Long,
    ) {
        /** When it landed in the desk (`System.nanoTime`): S0's measure of the wait for `apply`. */
        var landedNs = 0L
    }

    private val lock = Object()
    private val desk = ArrayList<Answer>()
    private var onTheWay = 0
    private var closed = false

    override fun supplyTo(executor: FrameExecutor) {
        val answers = synchronized(lock) { ArrayList(desk).also { desk.clear() } }
        for (a in answers) {
            val waitedNs = System.nanoTime() - a.landedNs
            TrideLog.info("s0") { "answer ${a.kind}/${a.id} waited ${waitedNs / 1000} us for apply" }
            suppliedForChecks?.invoke(waitedNs)
            executor.supply(a.kind, a.id, a.revision, a.name, a.form, a.width, a.height, a.failure, a.buffer)
            FrameExecutor.releaseBuffer(a.buffer)
        }
    }

    override fun ask(executor: FrameExecutor, questions: List<FrameExecutor.Question>) {
        val (photos, reads) = questions.partition { it.kind == FrameExecutor.PHOTO }
        for (q in photos) answerPhoto(executor, q)
        // Uploaded by the next `apply`, which comes at once.
        if (photos.isNotEmpty()) landed()
        if (reads.isEmpty()) return
        synchronized(lock) { onTheWay += reads.size }
        answerQueue.hand(reads.map { q -> { answer(q) } })
    }

    /** The store is the main thread's: answered here. */
    private fun answerPhoto(executor: FrameExecutor, q: FrameExecutor.Question) {
        val pixels = photo(q.name, q.revision)
        val buffer = pixels?.let { FrameExecutor.bufferOf(it.rgba) } ?: 0L
        if (buffer == 0L) {
            executor.supply(q.kind, q.id, q.revision, q.name, FrameExecutor.NONE, 0, 0, FrameExecutor.MISSING, 0L)
        } else {
            executor.supply(q.kind, q.id, q.revision, q.name, FrameExecutor.RGBA8, pixels!!.width, pixels.height, 0, buffer)
            FrameExecutor.releaseBuffer(buffer)
        }
    }

    /** One question read and decoded, its answer left in the desk (an answers' thread). */
    private fun answer(q: FrameExecutor.Question) {
        // Its view is gone: nothing is read for it.
        if (synchronized(lock) { if (closed) onTheWay--; closed }) return
        readStartedForChecks?.invoke(q.kind)
        var answer = heapTurns.read { attempt(q) }
        // Once more, alone: no other picture's bytes, of any scene, are in the heap then. Not for a view that is gone.
        if (answer.failure == FrameExecutor.MEMORY) {
            heapTurns.write { if (!synchronized(lock) { closed }) answer = attempt(q) }
        }
        val late = synchronized(lock) {
            onTheWay--
            answer.landedNs = System.nanoTime()
            if (!closed) desk += answer
            lock.notifyAll()
            closed
        }
        // Nobody asks for it any more: no `apply` would ever take it from the desk.
        if (late) FrameExecutor.releaseBuffer(answer.buffer) else landed()
    }

    /** [q] read and decoded, or why not. */
    private fun attempt(q: FrameExecutor.Question): Answer = try {
        // The scene may close meanwhile: a read of a closed runtime throws, and the answer is "none".
        if (failsForChecks?.invoke(q.kind) == true) none(q.kind, q.id, q.revision, q.name, FrameExecutor.MISSING)
        else read(q.kind, q.id, q.revision, q.name)
    } catch (e: OutOfMemoryError) {
        // Not an `Exception`: uncaught, it ends the app. What `read` allocates is this resource's own bytes.
        none(q.kind, q.id, q.revision, q.name, FrameExecutor.MEMORY)
    } catch (e: Exception) {
        none(q.kind, q.id, q.revision, q.name, FrameExecutor.MISSING)
    }

    override fun close() {
        val left = synchronized(lock) {
            closed = true
            ArrayList(desk).also { desk.clear() }
        }
        for (a in left) FrameExecutor.releaseBuffer(a.buffer)
    }

    /** Whether a question is being read or decoded on the answers' threads. */
    val answerOnItsWay: Boolean get() = synchronized(lock) { onTheWay > 0 }

    /** Until an answer waits in the desk, or [ns] passed, also with none on its way. */
    fun awaitArrival(ns: Long) {
        val end = System.nanoTime() + ns
        synchronized(lock) {
            while (desk.isEmpty()) {
                // In ns: a wait of 1 ms read in whole ms would be none at all.
                val left = end - System.nanoTime()
                if (left <= 0L) return
                lock.wait(left / 1_000_000L, (left % 1_000_000L).toInt())
            }
        }
    }

    /** The answer to a question, on the background thread: read where it is, a picture decoded there (R4). */
    private fun read(kind: Int, id: Int, revision: Long, name: String): Answer {
        val bytes = when (kind) {
            FrameExecutor.BUILT_IN -> builtIns[id]?.let { assets?.read(it) }
            FrameExecutor.PICTURE, FrameExecutor.PACKAGE -> core.resourceBytes(kind.toUInt(), id.toUInt(), name)
            FrameExecutor.KTX -> presetMapPath(name).let { preset ->
                if (preset != null) assets?.read(preset) else core.resourceBytes(kind.toUInt(), id.toUInt(), name)
            }
            else -> null
        } ?: return none(kind, id, revision, name, FrameExecutor.MISSING)
        if (kind == FrameExecutor.PICTURE) {
            val size = IntArray(2)
            val file = ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { rewind() }
            val pixels = (decoderForChecks ?: StbImage::decodeRgba)(file, size)
                ?: return none(kind, id, revision, name, FrameExecutor.UNDECODABLE)
            val buffer = FrameExecutor.bufferOf(pixels)
            if (buffer == 0L) return none(kind, id, revision, name, FrameExecutor.MEMORY)
            return Answer(kind, id, revision, name, FrameExecutor.RGBA8, size[0], size[1], 0, buffer)
        }
        val buffer = FrameExecutor.bufferOf(ByteBuffer.wrap(bytes))
        if (buffer == 0L) return none(kind, id, revision, name, FrameExecutor.MEMORY)
        return Answer(kind, id, revision, name, FrameExecutor.BYTES, 0, 0, 0, buffer)
    }

    private fun none(kind: Int, id: Int, revision: Long, name: String, failure: Int) =
        Answer(kind, id, revision, name, FrameExecutor.NONE, 0, 0, failure, 0L)

    companion object {
        private val width = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, MAX_THREADS)

        /**
         * The executors' answers' threads, below the main thread's priority: a read and decode per question the executor
         * gave out, side by side (R4) — not `JobSystem`, whose waiting Renderer would take a decode mid-frame. Idle ones go.
         */
        private val resourceThreads: java.util.concurrent.ThreadPoolExecutor by lazy {
            val made = java.util.concurrent.atomic.AtomicInteger()
            java.util.concurrent.ThreadPoolExecutor(width, width, IDLE_S, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()) { job ->
                answersThread("tride-exec-resources-${made.incrementAndGet()}", job)
            }.apply { allowCoreThreadTimeOut(true) }
        }
        private val answerQueue = AnswerQueue(width) { resourceThreads.execute(it) }

        /**
         * The attempts of every scene share the app's heap: they go side by side, or one goes alone once those under way
         * end. An attempt waits for no other thread, the main one or an executor's, so every turn comes; fair: new
         * attempts do not put off the one that is to go alone.
         */
        private val heapTurns = java.util.concurrent.locks.ReentrantReadWriteLock(true)

        private const val MAX_THREADS = 4
        private const val IDLE_S = 5L

        /** A check's hook on the resources' thread before each read (`resource_kind`): a check may hold answers there. */
        @Volatile internal var readStartedForChecks: ((Int) -> Unit)? = null

        /** A check's word that a read of a `resource_kind` finds nothing. */
        @Volatile internal var failsForChecks: ((Int) -> Boolean)? = null

        /** A check's decoder in the place of `StbImage`'s: a picture's file, and where its width and height go. */
        @Volatile internal var decoderForChecks: ((ByteBuffer, IntArray) -> ByteBuffer?)? = null

        /** A check's hook on the main thread as each answer is supplied: ns it waited in the desk since it landed. */
        @Volatile internal var suppliedForChecks: ((Long) -> Unit)? = null

        /** The answers for [core]'s scene: the built-ins of [assets], the app's pictures by [photo]; [landed] hears each. */
        fun load(core: TrideScene, assets: KitAssets?, landed: () -> Unit, photo: (String, Long) -> HostPixels?): ExecutorResources {
            // The first questions come within milliseconds: their threads are made here, not by the main thread.
            resourceThreads.prestartAllCoreThreads()
            return ExecutorResources(core, assets, ExecutorBuiltIns.offered(assets), landed, photo)
        }
    }
}

/** The library's file of a preset's map (`preset/<name>_{ibl,skybox}.ktx`, the packet's name), null for a map of the scene. */
internal fun presetMapPath(name: String): String? =
    if (name.startsWith("preset/")) "tride/ibl/${name.removePrefix("preset/")}" else null

/**
 * Jobs of several handed over with one [wake] of a thread: the thread that takes the first wakes the next one while jobs
 * are left, up to [width] at once. [wake] runs the job it is given on a thread of its own.
 */
internal class AnswerQueue(private val width: Int, private val wake: (Runnable) -> Unit) {
    private val jobs = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    private val working = java.util.concurrent.atomic.AtomicInteger()

    fun hand(batch: List<() -> Unit>) {
        jobs.addAll(batch)
        another()
    }

    /** One more thread on the jobs; with [width] at work already each of them looks again before it ends. */
    private fun another() {
        while (jobs.isNotEmpty()) {
            val n = working.get()
            if (n >= width) return
            if (working.compareAndSet(n, n + 1)) {
                wake(work)
                return
            }
        }
    }

    private val work = Runnable {
        try {
            while (true) {
                val job = jobs.poll() ?: break
                another()
                job()
            }
        } finally {
            working.decrementAndGet()
            // A batch handed over between the last look and here, when every thread counted as working.
            another()
        }
    }
}

/** The core's built-in packages the library carries, by id, with their asset paths: listed once per process. */
internal object ExecutorBuiltIns {
    private const val FOLDER = "tride/materials"

    @Volatile private var listed: Map<Int, String>? = null

    fun offered(assets: KitAssets?): Map<Int, String> {
        if (assets == null) return emptyMap()
        listed?.let { return it }
        return synchronized(this) { listed ?: list(assets).also { listed = it } }
    }

    /** Without a listing, each file is opened once here, on the build thread: never in a build's main-thread step. */
    private fun list(assets: KitAssets): Map<Int, String> {
        val carried = assets.names(FOLDER)
        return frameBuiltIns()
            .filter { b -> carried?.contains("${b.name}.filamat") ?: (assets.read("$FOLDER/${b.name}.filamat") != null) }
            .associate { it.id.toInt() to "$FOLDER/${it.name}.filamat" }
    }
}
