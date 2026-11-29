/**
 * Whether this JVM draws Tride scenes: windows-x64 with a Vulkan loader, or macos-arm64, with
 * the runtime jar of that platform on the classpath (or the library named by `ws.tride.filament.library`).
 *
 * Public API: `TrideKitDesktop.unsupportedReason` — `null` when scenes draw here, else why not (said in words a
 * developer can act on); `TrideKitDesktop.platform`.
 *
 * Non-obvious constraints:
 *   - Cheap and side-effect free: nothing is loaded. A machine with a Vulkan loader but no usable device (a
 *     remote desktop session) passes; its first view then fails with the engine's reason.
 */
package studio.tride.kit

import java.io.File

public object TrideKitDesktop {
    /** `windows-x64` / `macos-arm64` when TrideKit ships a library for this JVM, else `null`. */
    public val platform: String? get() = DesktopNatives.platform

    /** `null` when scenes draw on this JVM, else the reason they do not. */
    public val unsupportedReason: String? by lazy {
        val p = DesktopNatives.platform
        when {
            p == null ->
                "this is ${System.getProperty("os.name")} ${System.getProperty("os.arch")}; TrideKit for desktop ships ${DesktopNatives.SHIPPED.joinToString()}"
            p.startsWith("windows") && !File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\vulkan-1.dll").isFile ->
                "Windows without a Vulkan loader (vulkan-1.dll): TrideKit draws with Vulkan, not OpenGL"
            !DesktopNatives.available() -> "the runtime jar of $p is not on the classpath (ws.tride:tridekit-jvm-runtime-$p)"
            else -> null
        }
    }
}
