/** `TrideSceneView` — the scene in Compose Multiplatform; frames on demand, on every target. */
package studio.tride.kit.multiplatform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Draws [scene]. The view is released with the composable; the scene stays the caller's to close (after the
 * view). [pixelScale]: drawable pixels per dp (`null` = the screen's own) — a soft scene at 2 on a 3× screen draws less than half the pixels.
 */
@Composable
public expect fun TrideSceneView(scene: TrideKitScene, modifier: Modifier = Modifier, pixelScale: Float? = null)
