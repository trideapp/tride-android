/**
 * A file mesh's primitives as gltfio holds them (`FileStreams`) and their tangent frames — pure, no engine: the scene's
 * build makes the frames on its own thread, the bridge only uploads them. `SurfaceOrientation` is Filament's CPU
 * utility, not an engine object.
 *
 * Internal API:
 *   - `FileMeshFrames.streamsOf(mesh)` / `streamsOf(uid, part)`, `frames(streams, target, refused)` — gltfio's SHORT4
 *     frames of a primitive (or of one of its morph targets); `storedType`, `storedFor` — the quantized streams.
 *   - `PreparedFrames` — frames made ahead, by the primitive's positions and the target: `prepare(mesh)` (every
 *     primitive and morph target of a file mesh), `take(positions, target)`.
 *
 * Non-obvious constraints:
 *   - Any thread. A refusal (`SurfaceOrientation` threw) is kept with the frames and said where they are used.
 */
package studio.tride.kit

import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.VertexBuffer
import studio.tride.core.TrideBounds
import studio.tride.core.TrideDatablockMesh
import studio.tride.core.TrideDatablockPart
import studio.tride.core.TrideMorphTarget
import studio.tride.core.TrideSkinPart
import studio.tride.core.TrideStoredStream
import studio.tride.core.TrideStoredStreams
import studio.tride.core.TrideVertexAttributes
import studio.tride.kit.MeshPacking.floatsOf
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

/** A vertex range one `SurfaceOrientation` frames (a primitive of the file), with what it carries in the file. */
internal class FrameRange(val start: Int, val count: Int, val attributes: TrideVertexAttributes?)

/**
 * One primitive of a file mesh as gltfio holds it — the mesh (its groups are its triangle primitives) or one of
 * its parts: its streams, the ranges framed, its topology, its box and its morph targets' deltas.
 */
internal class FileStreams(
    val uid: String,
    val positions: ByteArray,
    val normals: ByteArray,
    val tangents: ByteArray,
    val uvs: ByteArray,
    val uvs1: ByteArray?,
    val colors: ByteArray,
    val indices: ByteArray,
    val ranges: List<FrameRange>,
    val topology: String,
    val bounds: TrideBounds?,
    val targets: List<TrideMorphTarget>,
    /** The core's influences, set 0 (`u16 × 4` joints, `f32 × 4` weights normalized as gltfio does); empty without. */
    val joints: ByteArray,
    val weights: ByteArray,
    /** A skin cut past 256 joints: its parts' index ranges in this primitive. */
    val skinParts: List<TrideSkinPart>,
    /** Its quantized streams as stored, one row per vertex; `null` = all float. */
    val stored: TrideStoredStreams?,
) {
    val vertexCount get() = positions.size / 12
    val indexCount get() = indices.size / 4
}

internal object FileMeshFrames {
    /** Filament's attribute type of a stored stream: its component × its count; `null` = none. */
    fun storedType(s: TrideStoredStream): VertexBuffer.AttributeType? {
        val t = VertexBuffer.AttributeType.entries
        val first = when (s.component) {
            "i8" -> VertexBuffer.AttributeType.BYTE
            "u8" -> VertexBuffer.AttributeType.UBYTE
            "i16" -> VertexBuffer.AttributeType.SHORT
            "u16" -> VertexBuffer.AttributeType.USHORT
            else -> return null
        }
        val n = s.components.toInt()
        // Filament orders each family X, X2, X3, X4.
        return if (n in 1..4) t[first.ordinal + n - 1] else null
    }

    /**
     * The stored streams holding one row per vertex of `vertexCount` and a type Filament takes — what
     * the layout and the upload both read; any other stream goes as float. `null` = none.
     */
    fun storedFor(stored: TrideStoredStreams?, vertexCount: Int): TrideStoredStreams? {
        if (stored == null) return null
        fun rows(s: TrideStoredStream?) = s?.takeIf { storedType(it) != null && it.bytes.size == vertexCount * it.stride.toInt() }
        val out = TrideStoredStreams(rows(stored.positions), rows(stored.uvs), rows(stored.uvs1), rows(stored.colors), rows(stored.weights))
        return out.takeIf { listOf(it.positions, it.uvs, it.uvs1, it.colors, it.weights).any { s -> s != null } }
    }

    private fun directFloats(src: FloatArray, from: Int, count: Int): ByteBuffer {
        val out = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
        out.asFloatBuffer().put(src, from, count)
        return out
    }

    fun streamsOf(mesh: TrideDatablockMesh): FileStreams {
        val indexCount = mesh.indices.size / 4
        val ranges = if (mesh.groups.isEmpty()) listOf(FrameRange(0, indexCount, mesh.attributes))
            else mesh.groups.map { FrameRange(it.indexStart.toInt(), it.indexCount.toInt(), it.attributes ?: mesh.attributes) }
        return FileStreams(mesh.uid, mesh.positions, mesh.normals, mesh.tangents, mesh.uvs, mesh.uvs1, mesh.colors, mesh.indices,
            ranges, "triangles", mesh.bounds, mesh.morphTargets, mesh.joints ?: ByteArray(0), mesh.weights ?: ByteArray(0), mesh.skinParts,
            storedFor(mesh.stored, mesh.positions.size / 12))
    }

    fun streamsOf(uid: String, part: TrideDatablockPart): FileStreams =
        FileStreams(uid, part.positions, part.normals, part.tangents, part.uvs, part.uvs1, part.colors, part.indices,
            listOf(FrameRange(0, part.indices.size / 4, part.attributes)), part.topology, part.bounds, part.morphTargets,
            part.joints, part.weights, part.skinParts, storedFor(part.stored, part.positions.size / 12))

    /** `width` floats per vertex of `base` moved by a target's `xyz` deltas (a tangent keeps its `w`); `null` = `base` is not that size. */
    private fun morphed(base: ByteArray, delta: ByteArray?, width: Int, vertexCount: Int): FloatArray? {
        if (base.size != vertexCount * width * 4) return null
        val out = floatsOf(base, vertexCount * width)
        if (delta == null || delta.size != vertexCount * 12) return out
        val d = floatsOf(delta, vertexCount * 3)
        for (i in 0 until vertexCount) for (c in 0..2) out[i * width + c] += d[i * 3 + c]
        return out
    }

    /**
     * gltfio's tangent frames of a file primitive (`TangentsJob`): per range — a group's vertex range, the core giving
     * each primitive its own vertices; the whole primitive without groups — Filament's `SurfaceOrientation` from what
     * that range carries in its file (`attributes`): normals, its own tangents, `TEXCOORD_0`, positions and triangles
     * always; a stream the file lacks is padding and never framed from (no normals → flat normals from the
     * triangles). `target`: that morph target's frames — positions, normals and tangents moved by its deltas, the
     * same rule. Only a triangle list is framed; a point / line / strip keeps identity frames (gltfio frames none).
     * SHORT4, as gltfio packs them.
     */
    fun frames(p: FileStreams, target: TrideMorphTarget? = null, refused: (key: String, message: String) -> Unit): ShortArray {
        val vertexCount = p.vertexCount
        val indexCount = p.indexCount
        val frames = ShortArray(vertexCount * 4)
        for (i in 0 until vertexCount) frames[i * 4 + 3] = Short.MAX_VALUE
        if (p.topology != "triangles") return frames
        val pos = morphed(p.positions, target?.positions, 3, vertexCount) ?: return frames
        val normals = morphed(p.normals, target?.normals, 3, vertexCount)
        val tangents = morphed(p.tangents, target?.tangents, 4, vertexCount)
        val uvs = if (p.uvs.size == vertexCount * 8) floatsOf(p.uvs, vertexCount * 2) else null
        val idx = IntArray(indexCount)
        ByteBuffer.wrap(p.indices).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(idx)
        for (r in p.ranges) {
            if (r.count < 3 || r.start + r.count > indexCount) continue
            var first = Int.MAX_VALUE; var last = -1
            for (k in r.start until r.start + r.count) { first = min(first, idx[k]); last = max(last, idx[k]) }
            if (last < first || last >= vertexCount) continue
            val n = last - first + 1
            val triangles = r.count / 3
            val local = ByteBuffer.allocateDirect(triangles * 12).order(ByteOrder.nativeOrder())
            val localInts = local.asIntBuffer()
            for (k in 0 until triangles * 3) localInts.put(idx[r.start + k] - first)
            val a = r.attributes
            // Without the core's word, a stream of the right size is the file's.
            fun inFile(flag: (TrideVertexAttributes) -> Boolean) = a == null || flag(a)
            val b = SurfaceOrientation.Builder().vertexCount(n)
            if (normals != null && inFile { it.normals }) b.normals(directFloats(normals, first * 3, n * 3))
            if (tangents != null && inFile { it.tangents }) b.tangents(directFloats(tangents, first * 4, n * 4))
            b.positions(directFloats(pos, first * 3, n * 3))
            b.triangleCount(triangles)
            b.triangles_uint32(local)
            if (uvs != null && inFile { it.uv0 }) b.uvs(directFloats(uvs, first * 2, n * 2))
            val built = runCatching { b.build() }
            val orientation = built.getOrNull()
            if (orientation == null) {
                refused("frames:${p.uid}", "mesh '${p.uid}': SurfaceOrientation refused a primitive (${built.exceptionOrNull()?.message}) — its frames stay identity")
                continue
            }
            val out = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
            try { orientation.getQuatsAsShort(out) } finally { orientation.destroy() }
            out.rewind()
            out.asShortBuffer().get(frames, first * 4, n * 4)
        }
        return frames
    }
}

/** Frames made ahead for a file mesh: by the primitive's positions (identity) and the morph target (`null` = none). */
internal class PreparedFrames {
    class Made(val frames: ShortArray, val refusals: List<Pair<String, String>>)

    private val made = IdentityHashMap<ByteArray, IdentityHashMap<Any, Made>>()
    private object NoTarget

    fun take(positions: ByteArray, target: TrideMorphTarget?): Made? = made[positions]?.get(target ?: NoTarget)

    /** Every frame [mesh]'s upload will ask for: its main primitive and its parts, each morph target of each. */
    fun prepare(mesh: TrideDatablockMesh) {
        val primitives = ArrayList<FileStreams>()
        if (mesh.positions.isNotEmpty() && mesh.indices.isNotEmpty()) primitives += FileMeshFrames.streamsOf(mesh)
        for (part in mesh.parts) primitives += FileMeshFrames.streamsOf(mesh.uid, part)
        for (p in primitives) {
            put(p, null)
            for (t in p.targets.take(256)) put(p, t)
        }
    }

    private fun put(p: FileStreams, target: TrideMorphTarget?) {
        val byTarget = made.getOrPut(p.positions) { IdentityHashMap() }
        if (byTarget.containsKey(target ?: NoTarget)) return
        val refusals = ArrayList<Pair<String, String>>()
        byTarget[target ?: NoTarget] = Made(FileMeshFrames.frames(p, target) { key, message -> refusals += key to message }, refusals)
    }
}
