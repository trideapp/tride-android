/**
 * The desktop side (`jvm`): windows-x64 and macos-arm64 draw scenes through `:tridekit-jvm` — a
 * common `TrideKitScene` is TrideKit's own (`KitPlatformScene`). Elsewhere, and on Windows without a Vulkan
 * loader (some virtual machines, old drivers), a scene is refused openly: `isSupported` is false, the
 * constructor throws `TrideUnsupportedPlatformException`, the reason is logged once per process — never a scene
 * that seems to load and silently does nothing.
 */
package studio.tride.kit.multiplatform

import studio.tride.kit.TrideKitDesktop
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import studio.tride.kit.TrideKitScene as KitScene

private val warned = AtomicBoolean(false)

internal actual val platformSupportsScenes: Boolean get() = TrideKitDesktop.unsupportedReason == null

internal actual fun openPlatformScene(bytes: ByteArray): PlatformScene {
    TrideKitDesktop.unsupportedReason?.let { reason ->
        val message = "TrideKit does not draw scenes here: $reason; check TrideKitPlatform.isSupported."
        if (warned.compareAndSet(false, true)) Logger.getLogger("studio.tride.kit").warning(message)
        throw TrideUnsupportedPlatformException(message)
    }
    return KitPlatformScene(KitScene(bytes))
}
