/**
 * The desktop half of an app picture: encoded bytes → `HostPixels` through javax.imageio — at most
 * 2048 px on the long side, straight-alpha RGBA8 in sRGB, rows from the top, as Android's decoder hands them.
 *
 * Public API (internal): `HostImageDecoder.decode(bytes)`.
 *
 * Non-obvious constraints:
 *   - Formats: what the JDK reads (PNG, JPEG, GIF, BMP); WebP and HEIF fail with a reason the scene hears.
 *   - No EXIF turn on desktop yet: a JPEG is laid as stored; the first JPEG says so once (warn once).
 *   - Scaling goes through Java2D (bilinear, premultiplied), then pixels are read un-premultiplied.
 */
package studio.tride.kit

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

internal object HostImageDecoder {
    /** Encoded bytes (PNG, JPEG, GIF, BMP) → pixels that fit [maxSide]. */
    fun decode(bytes: ByteArray, maxSide: Int = HostImageSize.MAX_SIDE): HostPixels {
        if (bytes.isEmpty()) throw HostImageDecodeException("the picture is empty (0 bytes)")
        val image = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (e: Exception) {
            throw HostImageDecodeException("the picture could not be decoded: ${e.message ?: e}", e)
        } ?: throw HostImageDecodeException("the picture is not in a format the desktop reads (PNG, JPEG, GIF, BMP)")
        if (bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            TrideLog.warningOnce(TrideLog.KIT) { "desktop TrideKit lays JPEG pictures as stored: their EXIF orientation is not applied yet" }
        }
        val (w, h) = HostImageSize.fitWithin(image.width, image.height, maxSide)
        val fitted = if (w == image.width && h == image.height && image.type == BufferedImage.TYPE_INT_ARGB) image else {
            val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val g = out.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(image, 0, 0, w, h, null)
            g.dispose()
            out
        }
        val argb = fitted.getRGB(0, 0, w, h, null, 0, w)
        val rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        for (p in argb) {
            rgba.put((p shr 16).toByte()).put((p shr 8).toByte()).put(p.toByte()).put((p ushr 24).toByte())
        }
        rgba.flip()
        return HostPixels(w, h, rgba)
    }
}
