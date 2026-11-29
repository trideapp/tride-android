/** Android draws scenes: a common `TrideKitScene` is TrideKit's own (`KitPlatformScene`). */
package studio.tride.kit.multiplatform

import studio.tride.kit.TrideKitScene as KitScene

internal actual val platformSupportsScenes: Boolean = true

internal actual fun openPlatformScene(bytes: ByteArray): PlatformScene = KitPlatformScene(KitScene(bytes))
