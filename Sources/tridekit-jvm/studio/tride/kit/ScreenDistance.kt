/**
 * `ScreenDistance` — how far a scene view stands from the screen, which decides what it draws and what GPU memory it
 * keeps. The core decides it (`screenPlace`, with the band between 1.0 and 1.25 screens): the view hands its
 * place and follows the answer (`FilamentSurfaceView.measureDistance`).
 *
 * Public API (internal): `ScreenDistance` — the core's `TrideScreenDistance`: `ON_SCREEN` draws; `NEAR` draws until
 * its first frame on its swap chain, then stands and keeps everything; `FAR` gives back its swap chain, Renderer and
 * pixelation targets (a TextureView or SurfaceView keeps showing the last frame it was handed).
 */
package studio.tride.kit

internal typealias ScreenDistance = studio.tride.core.TrideScreenDistance
