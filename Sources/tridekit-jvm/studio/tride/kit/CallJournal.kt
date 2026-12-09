/**
 * The bridge's Filament calls as the call corpus reads them (tests only): each call below makes its Filament call and,
 * while [CallJournal.sink] is set, hands one event in the hosts' common words (`tools/scripts/lib/call-corpus.mjs`, the
 * iOS bridge's `CallJournal.h`, the web player's `filament-call-journal.ts`).
 *
 * Public API (internal):
 *   - `CallJournal.sink` — the journal (`null` = off, the default); `CallJournal.on`; `CallJournal.emit(event)`.
 *   - `MaterialInstance.journalled(name, …)` — `setParameter` with every overload the bridge uses, journalled.
 *   - Call, then journal what Filament holds (its getters where it has them): `setTransform`, `setParent`,
 *     `setLayerMask`, `setMorphWeights`, `setMaterialInstanceAt`, `addEntity` / `removeEntity`, `destroy`, the
 *     instance's `setMaskThreshold` / `setDepthWrite` / `setDoubleSided` / `setCullingMode` / `setTransparencyMode`,
 *     `setBonesAsMatrices` (its numbers), `setIblIntensity` / `setIblRotation` / `setIndirectLight`.
 *   - Read back after the bridge's own calls: `renderable(rm, e)`, `light(lm, e)`, `ibl(light)`, `viewCamera(view)`.
 *     Journal only: `place`, `key`, `geometry(e, prim, vb)`, `positions(vb, bytes)`, `staged(texture, …)`.
 *
 * Non-obvious constraints:
 *   - Off, a wrapper is the Filament call and one volatile read; callers build an event's arguments only after
 *     `CallJournal.on`. The sink is volatile: set from the test's thread, read on the bridge's.
 *   - Entities by number, instances and textures by their native address: the normaliser names them, never compares them.
 *   - What Filament cannot answer is journalled as asked: a key (reflection over the binding's fields: no second list),
 *     a data texture's contents as staged, the vertex positions as uploaded, a renderable's geometry (its builder).
 */
package studio.tride.kit

import com.google.android.filament.Camera
import com.google.android.filament.Colors
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import com.google.android.filament.TransformManager
import com.google.android.filament.VertexBuffer
import com.google.android.filament.View
import com.google.android.filament.gltfio.MaterialProvider
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal object CallJournal {
    @Volatile
    var sink: ((Map<String, Any?>) -> Unit)? = null

    val on: Boolean get() = sink != null

    fun emit(event: Map<String, Any?>) {
        sink?.invoke(event)
    }

    private fun sampler(s: TextureSampler): Map<String, String> = mapOf(
        "min" to s.minFilter.name,
        "mag" to s.magFilter.name,
        "wrapS" to s.wrapModeS.name,
        "wrapT" to s.wrapModeT.name,
    )

    fun texture(mi: MaterialInstance, name: String, texture: Texture, s: TextureSampler) {
        val tex = "${texture.getWidth(0)}x${texture.getHeight(0)}"
        emit(mapOf("t" to "texture", "mi" to mi.nativeObject, "name" to name, "tex" to tex, "id" to texture.nativeObject, "sampler" to sampler(s)))
    }

    fun param(mi: MaterialInstance, name: String, v: Any) {
        emit(mapOf("t" to "param", "mi" to mi.nativeObject, "name" to name, "v" to v))
    }

    fun setTransform(tm: TransformManager, entity: Int, m: FloatArray) {
        tm.setTransform(tm.getInstance(entity), m)
        if (sink != null) emit(mapOf("t" to "transform", "e" to entity, "m" to m.toList()))
    }

    fun setParent(tm: TransformManager, entity: Int, parent: Int) {
        tm.setParent(tm.getInstance(entity), tm.getInstance(parent))
        if (sink != null) emit(mapOf("t" to "parent", "e" to entity, "p" to parent))
    }

    fun setLayerMask(rm: RenderableManager, entity: Int, select: Int, value: Int) {
        rm.setLayerMask(rm.getInstance(entity), select, value)
        if (sink != null) emit(mapOf("t" to "layer", "e" to entity, "select" to select, "value" to value))
    }

    fun setMorphWeights(rm: RenderableManager, entity: Int, weights: FloatArray, offset: Int) {
        rm.setMorphWeights(rm.getInstance(entity), weights, offset)
        if (sink != null) emit(mapOf("t" to "morph", "e" to entity, "w" to weights.toList()))
    }

    fun setMaterialInstanceAt(rm: RenderableManager, entity: Int, primitive: Int, mi: MaterialInstance) {
        rm.setMaterialInstanceAt(rm.getInstance(entity), primitive, mi)
        if (sink != null) wear(entity, primitive, mi)
    }

    fun addEntity(scene: Scene, entity: Int) {
        scene.addEntity(entity)
        if (sink != null) emit(mapOf("t" to "scene", "e" to entity, "in" to true))
    }

    fun removeEntity(scene: Scene, entity: Int) {
        scene.remove(entity)
        if (sink != null) emit(mapOf("t" to "scene", "e" to entity, "in" to false))
    }

    fun destroy(entity: Int) {
        if (sink != null) emit(mapOf("t" to "destroy", "e" to entity))
        EntityManager.get().destroy(entity)
    }

    /** The node place [index] of the scene is [entity] (the test names it by the record's uid). */
    fun place(index: Int, entity: Int) {
        if (sink != null) emit(mapOf("t" to "place", "place" to index, "e" to entity))
    }

    /** [entity] got a renderable (`mesh`) or a light (`light`) component. */
    fun built(entity: Int, kind: String) {
        if (sink != null) emit(mapOf("t" to "build", "e" to entity, "kind" to kind))
    }

    /** A builder gave primitive [primitive] of [entity] the instance [mi]. */
    fun wear(entity: Int, primitive: Int, mi: MaterialInstance) {
        if (sink != null) emit(mapOf("t" to "wear", "e" to entity, "prim" to primitive, "mi" to mi.nativeObject))
    }

    /** The ubershader instance [mi] was made for [key] (as asked, before gltfio constrains it). */
    fun key(mi: MaterialInstance, key: MaterialProvider.MaterialKey) {
        if (sink == null) return
        val fields = MaterialProvider.MaterialKey::class.java.fields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .associate { it.name to it.get(key) }
        emit(mapOf("t" to "key", "mi" to mi.nativeObject, "key" to fields))
    }

    // ---- the instance's state, read back ------------------------------------------------------

    private fun state(mi: MaterialInstance, field: String, v: Any) =
        emit(mapOf("t" to "mistate", "mi" to mi.nativeObject, "field" to field, "v" to v))

    fun setMaskThreshold(mi: MaterialInstance, v: Float) {
        mi.setMaskThreshold(v)
        if (on) state(mi, "maskThreshold", mi.maskThreshold)
    }

    fun setDepthWrite(mi: MaterialInstance, v: Boolean) {
        mi.setDepthWrite(v)
        if (on) state(mi, "depthWrite", mi.isDepthWriteEnabled)
    }

    fun setDoubleSided(mi: MaterialInstance, v: Boolean) {
        mi.setDoubleSided(v)
        if (on) state(mi, "doubleSided", mi.isDoubleSided)
    }

    fun setCullingMode(mi: MaterialInstance, m: Material.CullingMode) {
        mi.setCullingMode(m)
        if (on) state(mi, "culling", mi.cullingMode.name)
    }

    fun setTransparencyMode(mi: MaterialInstance, m: Material.TransparencyMode) {
        mi.setTransparencyMode(m)
        if (on) state(mi, "transparency", mi.transparencyMode.name)
    }

    // ---- renderables, read back ---------------------------------------------------------------

    /** The material [mi] is an instance of: its name and declared parameters (the web's stand-in answers from these). */
    fun material(mi: MaterialInstance) {
        val m = mi.material
        emit(mapOf("t" to "material", "mi" to mi.nativeObject, "name" to m.name, "params" to m.parameters.map { it.name }))
    }

    /** [entity]'s renderable as Filament holds it: built, its instance per primitive, its shadow flags. */
    fun renderable(rm: RenderableManager, entity: Int) {
        if (!on || !rm.hasComponent(entity)) return
        val ri = rm.getInstance(entity)
        built(entity, "mesh")
        for (i in 0 until rm.getPrimitiveCount(ri)) {
            val mi = rm.getMaterialInstanceAt(ri, i)
            wear(entity, i, mi)
            material(mi)
        }
        emit(mapOf("t" to "rflag", "e" to entity, "field" to "castShadows", "v" to rm.isShadowCaster(ri)))
        emit(mapOf("t" to "rflag", "e" to entity, "field" to "receiveShadows", "v" to rm.isShadowReceiver(ri)))
    }

    /** Primitive [primitive] of [entity] draws [vb] (its builder's `geometry`). */
    fun geometry(entity: Int, primitive: Int, vb: VertexBuffer) {
        if (on) emit(mapOf("t" to "geometry", "e" to entity, "prim" to primitive, "vb" to vb.nativeObject))
    }

    private fun floats(bytes: Buffer): FloatBuffer {
        val b = (bytes as ByteBuffer).duplicate().order(ByteOrder.nativeOrder())
        b.rewind()
        return b.asFloatBuffer()
    }

    /** The float xyz positions uploaded into [vb]'s buffer 0 (the normaliser folds them into a digest). */
    fun positions(vb: VertexBuffer, bytes: Buffer) {
        if (!on) return
        val f = floats(bytes)
        emit(mapOf("t" to "positions", "vb" to vb.nativeObject, "values" to List(f.remaining()) { f.get(it) }))
    }

    /** `rm.setBonesAsMatrices(ri, bones, n, 0)`, journalled with the matrices' numbers (column-major). */
    fun setBonesAsMatrices(rm: RenderableManager, entity: Int, bones: Buffer, n: Int) {
        rm.setBonesAsMatrices(rm.getInstance(entity), bones, n, 0)
        if (!on) return
        val f = floats(bones)
        emit(mapOf("t" to "bones", "e" to entity, "values" to List(n * 16) { f.get(it) }))
    }

    /** The float rows staged for data texture [texture] (uploaded at the next frame). */
    fun stagedFloats(texture: Texture, bytes: ByteArray, offset: Int, length: Int) {
        if (!on) return
        val f = ByteBuffer.wrap(bytes, offset, length).slice().order(ByteOrder.nativeOrder()).asFloatBuffer()
        emit(mapOf("t" to "image", "id" to texture.nativeObject, "half" to false, "values" to List(f.remaining()) { f.get(it) }))
    }

    /** The half rows staged for data texture [texture]: the first [count] halves, decoded. */
    fun stagedHalves(texture: Texture, halves: ShortArray, count: Int) {
        if (!on) return
        emit(mapOf("t" to "image", "id" to texture.nativeObject, "half" to true, "values" to List(count) { halfToFloat(halves[it]) }))
    }

    private fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xffff
        val sign = if (bits and 0x8000 != 0) -1f else 1f
        val exp = (bits shr 10) and 0x1f
        val mant = bits and 0x3ff
        return sign * when (exp) {
            0 -> mant / 1024f * Math.pow(2.0, -14.0).toFloat()
            31 -> if (mant == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> (1f + mant / 1024f) * Math.pow(2.0, (exp - 15).toDouble()).toFloat()
        }
    }

    // ---- lights, read back --------------------------------------------------------------------

    /** [entity]'s light as Filament holds it after the bridge's calls (a focused spot's candela after its cone). */
    fun light(lm: LightManager, entity: Int) {
        if (!on || !lm.hasComponent(entity)) return
        val li = lm.getInstance(entity)
        val type = lm.getType(li)
        val punctual = type == LightManager.Type.POINT || type == LightManager.Type.SPOT || type == LightManager.Type.FOCUSED_SPOT
        fun field(name: String, v: Any) = emit(mapOf("t" to "light", "e" to entity, "field" to name, "v" to v))
        field("type", type.name)
        field("color", lm.getColor(li, FloatArray(3)).toList())
        field(if (punctual) "intensityCandela" else "intensity", lm.getIntensity(li))
        field("castShadows", lm.isShadowCaster(li))
        field("direction", lm.getDirection(li, FloatArray(3)).toList())
        field("position", lm.getPosition(li, FloatArray(3)).toList())
        if (punctual) field("falloff", lm.getFalloff(li))
        if (type == LightManager.Type.SPOT || type == LightManager.Type.FOCUSED_SPOT) {
            field("spotLightCone", listOf(lm.getSpotLightInnerCone(li), lm.getSpotLightOuterCone(li)))
        }
    }

    // ---- the environment's light, read back ---------------------------------------------------

    fun ibl(light: IndirectLight?) {
        if (!on || light == null) return
        emit(mapOf("t" to "ibl", "id" to light.nativeObject, "field" to "intensity", "v" to light.intensity))
        emit(mapOf("t" to "ibl", "id" to light.nativeObject, "field" to "rotation", "v" to light.getRotation(null).toList()))
    }

    fun setIblIntensity(light: IndirectLight, v: Float) {
        light.intensity = v
        ibl(light)
    }

    fun setIblRotation(light: IndirectLight, m: FloatArray) {
        light.setRotation(m)
        ibl(light)
    }

    fun setIndirectLight(scene: Scene, light: IndirectLight?) {
        scene.indirectLight = light
        if (!on) return
        emit(mapOf("t" to "sceneIbl", "id" to light?.nativeObject))
        ibl(light)
    }

    // ---- the view's camera, read back ---------------------------------------------------------

    /** The camera [view] draws with: model matrix, vertical field of view (0 orthographic), aspect, near, culling far. */
    fun viewCamera(view: View) {
        if (!on) return
        val cam = view.camera ?: return
        val p = cam.getProjectionMatrix(DoubleArray(16))
        val ortho = p[15] == 1.0
        emit(mapOf(
            "t" to "camera",
            "model" to cam.getModelMatrix(DoubleArray(16)).toList(),
            "fov" to if (ortho) 0.0 else cam.getFieldOfViewInDegrees(Camera.Fov.VERTICAL),
            "aspect" to p[5] / p[0],
            "near" to cam.near,
            "far" to cam.cullingFar,
        ))
    }

}

internal fun MaterialInstance.journalled(name: String, x: Float) {
    setParameter(name, x)
    if (CallJournal.sink != null) CallJournal.param(this, name, x)
}

internal fun MaterialInstance.journalled(name: String, x: Int) {
    setParameter(name, x)
    if (CallJournal.sink != null) CallJournal.param(this, name, x)
}

internal fun MaterialInstance.journalled(name: String, x: Boolean) {
    setParameter(name, x)
    if (CallJournal.sink != null) CallJournal.param(this, name, x)
}

internal fun MaterialInstance.journalled(name: String, x: Float, y: Float) {
    setParameter(name, x, y)
    if (CallJournal.sink != null) CallJournal.param(this, name, listOf(x, y))
}

internal fun MaterialInstance.journalled(name: String, x: Float, y: Float, z: Float) {
    setParameter(name, x, y, z)
    if (CallJournal.sink != null) CallJournal.param(this, name, listOf(x, y, z))
}

internal fun MaterialInstance.journalled(name: String, x: Float, y: Float, z: Float, w: Float) {
    setParameter(name, x, y, z, w)
    if (CallJournal.sink != null) CallJournal.param(this, name, listOf(x, y, z, w))
}

internal fun MaterialInstance.journalled(name: String, type: Colors.RgbType, r: Float, g: Float, b: Float) {
    setParameter(name, type, r, g, b)
    if (CallJournal.sink != null) {
        CallJournal.param(this, name, if (type == Colors.RgbType.LINEAR) listOf(r, g, b) else mapOf("rgb" to type.name, "v" to listOf(r, g, b)))
    }
}

internal fun MaterialInstance.journalled(name: String, type: Colors.RgbaType, r: Float, g: Float, b: Float, a: Float) {
    setParameter(name, type, r, g, b, a)
    if (CallJournal.sink != null) {
        CallJournal.param(this, name, if (type == Colors.RgbaType.LINEAR) listOf(r, g, b, a) else mapOf("rgb" to type.name, "v" to listOf(r, g, b, a)))
    }
}

internal fun MaterialInstance.journalled(
    name: String, element: MaterialInstance.FloatElement, values: FloatArray, offset: Int, count: Int,
) {
    setParameter(name, element, values, offset, count)
    if (CallJournal.sink != null) {
        val size = when (element) {
            MaterialInstance.FloatElement.FLOAT -> 1
            MaterialInstance.FloatElement.FLOAT2 -> 2
            MaterialInstance.FloatElement.FLOAT3 -> 3
            MaterialInstance.FloatElement.FLOAT4 -> 4
            MaterialInstance.FloatElement.MAT3 -> 9
            MaterialInstance.FloatElement.MAT4 -> 16
        }
        val flat = values.toList().subList(offset * size, (offset + count) * size)
        CallJournal.param(this, name, if (count == 1 && size == 1) flat[0] else flat)
    }
}

internal fun MaterialInstance.journalled(name: String, texture: Texture, sampler: TextureSampler) {
    setParameter(name, texture, sampler)
    if (CallJournal.sink != null) CallJournal.texture(this, name, texture, sampler)
}
