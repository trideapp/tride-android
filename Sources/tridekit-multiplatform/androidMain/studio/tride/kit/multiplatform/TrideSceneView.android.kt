/** The view on Android: TrideKit's Compose `TrideSceneView`, frames on demand. */
package studio.tride.kit.multiplatform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import studio.tride.kit.compose.TrideSceneView as KitSceneView

@Composable
public actual fun TrideSceneView(scene: TrideKitScene, modifier: Modifier, pixelScale: Float?, preferredFps: Int?) {
    KitSceneView(
        scene = (scene.platform as KitPlatformScene).kit,
        modifier = modifier,
        pixelScale = pixelScale,
        preferredFps = preferredFps,
    )
}
