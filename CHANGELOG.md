# Changelog

## v0.22.2 — 2026-12-03

- A `pixelScale` below the screen's density no longer draws the scene larger and pushed toward the upper right, or shrunk into a corner after the app comes back from the background: whether it is given before the view first draws (as `TrideSceneView(pixelScale = …)` passes it), changed on a shown scene (steps down on heat, back to `null`), or the view is resized, the scene is framed as without a scale, at fewer pixels. A `FilamentSurfaceView` with a `TextureView` now lays the TextureView out at the buffer's size and scales it up to the view.
- The README says how a scene outlives its view: a `TrideKitScene` set aside keeps its state while the view's GPU resources go, and shown again in a view it goes on from where it stood; with the cost, what to pause, and advice for carousels and pagers (keep neighbouring items' views alive, keep their pages started, do not resize the view on every frame of a gesture).
