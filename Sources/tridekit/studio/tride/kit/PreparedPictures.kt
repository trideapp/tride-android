/**
 * A scene's pictures made ready off the main thread by its build: the encoded bytes of the standard maps already in
 * direct buffers (gltfio's picture provider copies them and decodes on Filament's job threads), the node materials'
 * array layers already decoded (`scenePictureRgba`, stb).
 *
 * Internal API:
 *   - `keepEncoded(uri, bytes)` / `encoded(uri)` — a view of the one direct buffer of a picture's bytes (the provider
 *     copies what it pushes, so every push of the picture reads the same buffer).
 *   - `keepDecoded(uri, width, height, bytes)` / `takeDecoded(uri, width, height)` — a layer's pixels, `null` inside when
 *     undecodable or not that size; each decode is handed out once (Filament keeps the pixels until uploaded).
 *
 * Non-obvious constraints:
 *   - Filled on the build thread, read on the main thread after the build's frame is prepared (its latch orders them).
 */
package studio.tride.kit

import java.nio.ByteBuffer

internal class PreparedPictures {
    /** A decoded layer: [pixels] `null` = undecodable or not the size asked. */
    class Decoded(val pixels: ByteBuffer?)

    private val encoded = HashMap<String, ByteBuffer>()
    private val decoded = HashMap<String, ArrayDeque<Decoded>>()

    fun keepEncoded(uri: String, bytes: ByteArray?) {
        if (bytes == null || bytes.isEmpty() || encoded.containsKey(uri)) return
        encoded[uri] = MeshPacking.direct(bytes)
    }

    fun encoded(uri: String): ByteBuffer? = encoded[uri]?.duplicate()

    fun keepDecoded(uri: String, width: Int, height: Int, bytes: ByteArray?) {
        decoded.getOrPut(key(uri, width, height)) { ArrayDeque() }.addLast(Decoded(scenePictureRgba(bytes, width, height)))
    }

    fun takeDecoded(uri: String, width: Int, height: Int): Decoded? = decoded[key(uri, width, height)]?.removeFirstOrNull()

    private fun key(uri: String, width: Int, height: Int) = "$uri\u0000${width}x$height"
}
