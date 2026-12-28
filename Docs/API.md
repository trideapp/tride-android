# TrideKit for Android — API

A `.trd` scene is a glTF scene plus its logic: a state machine (layers, states, transitions), timelines,
bindings and events. The Tride runtime evaluates that logic on a fixed 60 Hz step. Your app does not
repeat it: it tells the scene facts and listens to what the scene answers. The API matches TrideKit on iOS.

## `TrideKitScene` — the scene (`studio.tride.kit`)

```kotlin
val scene = TrideKitScene(bytes)   // throws on a broken or newer file (see "Errors"); AutoCloseable
```

| | |
|---|---|
| `play()` / `pause()` / `isPlaying` | the scene's clock: while it runs, the view steps the scene on every display frame; paused, no steps |
| `tickOnce(dtMs)` | one step by hand — e.g. `tickOnce(0f)` while paused to apply new values |
| `availableBindings()` | what the scene declares: `TrideKitBinding(name, kind, options, computed)`; `kind` is `NUMBER`, `BOOL`, `ENUM`, `STRING`, `VEC3`, `QUAT`, `COLOR`, `TRIGGER`, `IMAGE` (or `OTHER` for a kind this TrideKit does not know); `options` are an enum's values; `computed` = the scene derives it from others |
| `validateBindings(names)` | check that the scene declares the names your app needs (`MissingBindingsException`) |
| `setBinding(name, value)` | write a value: `TrideValue.Number(…)`, `TrideValue.Bool(…)`, `TrideValue.String(…)` for an enum or a text, `TrideValue.Vec3(listOf(…))` for a vector — `x, y, z` for a `VEC3`, a unit quaternion `x, y, z, w` for a `QUAT`, `r, g, b` or `r, g, b, a` for a `COLOR` |
| `inputsJson()`, `setInputs(json, strict)` | every input with its limits (`min`, `max`, `maxLength`, `multiline`), default and description, as JSON; a batch of values written at once, with a report of what was refused (`TrideKitInputsReport`) |
| `getBinding(name)` | a binding's current value (`TrideValue`), a computed one as the scene derived it; an image input's status as `TrideValue.String` |
| `trigger(name)` | fire a trigger (a one-shot signal) |
| `setImage(name, …)`, `imageLoading(name)`, `clearImage(name)` | the app's picture in an image input — see "Pictures from the app" |
| `bindInput(input, source, mapping)`, `unbindInput(input)`, `boundInputs()` | bind a scroll source to one of the scene's number inputs, let go of it, list the bindings — see "The scene follows a scrolling container" |
| `scroll(offset, extent, sceneTop, sceneHeight)`, `dragAxes()` | report the scrolling container as it moves; ask which swipes the scene's own drags claim — same section |
| `onEvent { … }` | the scene's events (`TrideKitEvent`: `name`, `payload`); returns a `Subscription` (`cancel()`) |
| `onStateChange { … }` | state transitions per layer (`TrideKitStateChange`: `layerIndex`, `layerId`, `from`, `to`, `transition`) |
| `onDiagnostic { … }` | problems the scene meets (see "Errors" and "Problem codes") |
| `currentState()` | the current state of the last layer (the runtime's main one) |
| `layerCount`, `layerId(i)`, `layerName(i)`, `currentState(layerId)` | every layer and its current state |
| `reset()` | back to the scene's start: every layer to its initial state (entered again), every binding to its declared default (what `setBinding` and `setInputs` wrote included), every node to its authored pose — then one step `0` |
| `advance(scriptJson)` | run a host script (like "Fast-forward" in the editor) and stop at its end — see below |
| `readProperty(pointer)` | read a node's pose or the scene's state — see below |
| `close()` | release the runtime — after the scene's view is gone (see "Lifecycle") |
| `TrideKitScene.buildInfo` | which Tride the app carries: `version` (release), `commit`, `formatVersion` (the `.trd` format) — no scene needed; attach it to bug reports |

A written value reaches the scene on its next step. A wrong write throws and changes nothing; the scene
never cuts or clamps a value (the refusals are under "Errors", the limits in `inputsJson()`). Check the
names your app needs once with `validateBindings`.

`reset()` is the runtime's reset. A scene may also declare its own trigger named `reset`: that one is an ordinary trigger — fire it with
`trigger("reset")`.

Events, state changes and diagnostics arrive on the main thread after the frame they happened in has
reached the view.

### Reading: `readProperty`

`readProperty` reads what the runtime holds, by JSON pointer: a node's pose, visibility and morph weights
as the last step left them (`/node/{uid}/…`), and the scene's state under `/scene/…`. The answer is the
value as JSON text, or `null` when nothing is there:

```kotlin
scene.readProperty("/node/$uid/translation")   // "[0.0,0.0,0.0]"; uid e.g. from pick()
scene.readProperty("/node/$uid/rotation")      // the node's quaternion now, [x, y, z, w]
scene.readProperty("/node/$uid/visible")       // "true"
scene.readProperty("/scene/active_camera")     // "\"camera\"" — the active camera
```

A node's property is `translation`, `rotation` or `scale` (whole, or one component: `/0`, `/1`, …),
`visible` or `weights`. An older pointer `/nodes/{i}/…` names a node by its glTF node index. The runtime
does not keep the rest of the glTF document (names, meshes, materials): such a pointer reads `null`.
Bindings are read with `getBinding`, not `readProperty` (`/bindings/…` is always `null`).

### Fast-forward: `advance`

`scriptJson` is a JSON array of steps: `{"deltaMs": 16, "inputs": {"bindings": {…}, "triggers": […]}}`
(write, then step) or `{"until": "<event>", "maxMs": 5000}` (step at 60 Hz until the scene reports the
event). Events along the way arrive in `onEvent`. Returns `TrideKitAdvance.Completed(ticks)` when the
script ran to its end, or `TrideKitAdvance.Stopped(step, reason, ticks)` when it stopped early (e.g. an
`until` that never saw its event). Text that is not a host script stops at once:
`Stopped(0, "not a host script: …", 0)`. Only a failure of the runtime itself throws `TrideException`.

## Order of calls and the first frame

```kotlin
val scene = withContext(Dispatchers.Default) { TrideKitScene(bytes) }
scene.onEvent { e -> Log.i("app", e.name) }           // 1. listen: the initial on-enter events come with the first step
scene.setBinding("progress", TrideValue.Number(0.6))  // 2. the first values and triggers
scene.trigger("start")
// 3. TrideSceneView(scene = scene, onViewCreated = { scene.play() }) — the first step takes them
```

- **Nothing steps before `play()`** (or `tickOnce`, `advance`). Creating the scene and setting it on a
  view do not step it. Subscribe before `play()`: the first step runs the initial states' `onEnter`
  actions, and their events go to the handlers subscribed by then.
- **Writes and triggers before the first step wait for it.** That step first enters the scene at rest
  (initial states, their `onEnter` actions, every input at its default), then takes what the app wrote.
  So a value the app wrote wins over what an initial state's `onEnter` action writes to the same input,
  and a property the scene smooths (a Smooth node in its bindings) eases from the scene at rest to the
  value, as it does when the value comes a frame later and in the editor; a direct binding takes the
  value at once.
- **A trigger waits for its transition's exit time.** A trigger fired while the transition it opens
  still waits for its exit time is not lost: the transition is taken when the clip reaches the exit
  time, unless the layer has left the state by then. A trigger itself lasts one step.
- **Triggers fired together run one after another.** Triggers fired before one step run in the
  order the app fired them, each on its own pass of that step: `trigger("prepare")` then
  `trigger("sprout")` leads the scene through both transitions, as with a frame between them. A value
  written between two triggers is seen by the trigger after it; of two triggers out of the same state
  the one fired first wins; the same trigger fired twice counts twice. Setting a trigger off
  (`setBinding(name, false)`) takes back its latest fire still waiting.
- **Scene time is not wall time.** Each display frame hands the scene the time since the last one,
  counted as at most two frames of the view's rate (33 ms at 60, 67 ms at `preferredFps` 30). When
  frames come further apart (a stall, a phone that cannot keep the rate) the scene runs slower than the
  clock rather than jumping. The first step after `play()` is one 60 Hz frame long.

`tick` across the hosts — the same scene, different units:

| Host | Call | Takes |
|---|---|---|
| TrideKit for Android, TrideKit (iOS, macOS) | `tickOnce(dtMs)` / `tickOnce(dtMs:)` | the step in milliseconds |
| `tride-core` (the runtime under TrideKit) | `tick(dtMs)` | milliseconds since the previous tick |
| Tride Web, `TrideScene` | `tick(dtSec)` | seconds since the previous tick, at most 0.1 |
| `advance` scripts, every host | `deltaMs` | milliseconds |

The scene's logic steps a fixed 60 times a second over the time it is given, whichever the host.

## `TrideSceneView` — the view (`studio.tride.kit.compose`)

A composable over `FilamentSurfaceView` (a `SurfaceView`) that draws the scene with Filament.

| | |
|---|---|
| `scene` | the scene; a new scene = a new view and a new Filament engine |
| `renderPolicy` | `ON_DEMAND` (default) — a frame is drawn only when a step changed something; `CONTINUOUS` — every display frame while the scene plays |
| `pixelScale` | drawable pixels per dp; below the screen's (e.g. `2f` on a 3× phone) is cheaper for the GPU; `null` — the screen's (also after another value) |
| `preferredFps` | frames drawn a second, e.g. `30` on a slow or hot phone; the scene's logic is woken no more often but still runs 60 steps a second (animations and timings stay the same while the phone keeps that rate, see "Order of calls and the first frame"). `null` (default) — every display frame; above the screen's rate — the screen's; 0 or less — the default and one diagnostic. Change it at any time: the scene is not reloaded (also `FilamentSurfaceView.preferredFps`) |
| `renderOverrides` | render switches over the scene's own settings, see "Render knobs"; `null` (default) — the scene's settings. Change it at any time: the scene is not reloaded (also `FilamentSurfaceView.renderOverrides`) |
| `backend` | `AUTO` — Vulkan on a device that declares Vulkan 1.1 (Android 10+), OpenGL ES on the emulator and elsewhere; `VULKAN`, `OPENGL` — explicitly |
| `onViewCreated` | the view exists — call `scene.play()` here; the `FilamentSurfaceView` is passed in |

### Render knobs

The scene's render settings are the designer's. The app may change four switches over them, for example
on a hot phone: `TrideRenderOverrides(msaa, msaaSamples, bloom, shadows, depthOfField)`, every field
`null` by default. MSAA goes both ways (`msaaSamples` 2, 4 or 8; another count keeps the scene's and
reports one diagnostic); bloom, shadows and depth of field can only be switched off (`true` keeps the
scene's). The scene's other settings (bloom strength, fog, tone mapping) stay as the designer set them,
and animated values go on. Set the knobs on the view (`renderOverrides`) or on the scene
(`scene.setRenderOverrides(knobs)`, read back with `scene.renderOverrides`); `null` returns the scene's
settings, and `scene.sceneRenderSettings` is what the scene itself sets. A change applies live, on the
same scene. The player never changes them on its own:

```kotlin
val power = context.getSystemService(PowerManager::class.java)
power.addThermalStatusListener(context.mainExecutor) { status ->
    val hot = status >= PowerManager.THERMAL_STATUS_SEVERE
    scene.setRenderOverrides(if (hot) TrideRenderOverrides(msaa = false, bloom = false) else null)
}
```

Pause and the GPU: a paused scene takes no steps, and the view draws only what changes, with `CONTINUOUS` as
with `ON_DEMAND`: once its picture stands, the GPU rests.

`FilamentSurfaceView.onFrameDrawn` reports a frame of the scene once the GPU driver has executed it — the
moment the scene is actually on screen. The view draws nothing before it has a scene, so the first report
(`1`) is the scene's first frame, also when the scene is set after the view is on screen (the usual async
load). That frame can take a while for a scene with many materials (its shaders compile); show your own
placeholder until it arrives. Counts may be skipped, but the newest frame is always reported in the end.
`backend` on the view says which backend is in use.

Without Compose: `FilamentSurfaceView(context, backend)` and `view.scene = scene`; `view.dispose()`
releases Filament — call it yourself when the view goes away. Another scene may be set on the same view
later (or `null`, then a scene): the old Filament engine is released and the new scene is drawn by a fresh
one on the same surface; the old scene is not closed. Frame counts go on across scenes. A closed scene or a
disposed view is refused with `IllegalStateException`, and the scene shown stays.

`view.scene = scene` does the whole work of showing the scene before it returns, but does not wait long for what does
not come: a part of the first frame late by more than 0.1 s, or pictures still being read after 0.5 s (one half-second
for all scenes, views and calls in any five seconds), are left to the view's next frames.

| While a late first frame is on its way | |
|---|---|
| the view | keeps its last picture, or is empty after a change of size or transparency; never a part of the scene |
| `onFrameDrawn` | comes later, with the scene's first frame; take a snapshot or hide a placeholder there |
| `play()`, `pause()` | remembered |
| `tickOnce`, `advance`, `reset` | run at once; their result is on screen with the first frame |
| touches | reach the scene; `pick` answers an empty list |
| `setImage`, `imageLoading`, `clearImage` | wait for the scene, the main thread is free |
| a failure | comes to `onLoadError`, not from the setter |
| the app in the background, the view closed | the scene is finished once the app is back; let go |

## Lifecycle

The view never closes the scene. Close it once the view is gone. Compose disposes a group's effects and
views in reverse order of declaration, so `DisposableEffect(scene)` goes **before** `TrideSceneView` —
then the view goes first and the effect closes the scene:

```kotlin
DisposableEffect(scene) { onDispose { scene.pause(); scene.close() } }
TrideSceneView(scene = scene, modifier = Modifier.fillMaxSize(), onViewCreated = { scene.play() })
```

- A scene whose view is gone stays alive: bindings, triggers and `advance` work, nothing is drawn until
  a new view shows the scene.
- The view steps and draws only while its window is shown. With the app in the background (the activity
  stopped) a playing scene takes no steps: its clock, timelines and triggers stand still, as on iOS. Back
  on screen it goes on from where it stood — the time away is not caught up, and a value written meanwhile
  lands on the first step. A view hidden with `GONE` inside a shown window still steps.
- After `close()` every call on the scene except `pause()` and another `close()` throws
  `IllegalStateException`.

## Camera and touch

The scene sets the camera (the active camera from the editor). The view's touches reach the scene's own
interactions by themselves (the editor's Interactions panel: a tap on a node, a drag that writes a
binding). By hand: `scene.pointer(TridePointerPhase.DOWN
/ MOVE / UP / CANCEL, x, y)` in dp from the view's top-left corner (a `MotionEvent`'s pixels divided by
`resources.displayMetrics.density`) — the unit the view reports its size in, and the points of iOS: a tap
is a press that travels at most 10 dp. The view follows one finger: the first one down.

`scene.pick(x, y)` (dp too) — the visible nodes with geometry under the point, nearest first (`TrideKitHit`: `node`
— the node's uid, `instanceKey` / `instanceIndex` for instances, `distance`). It answers only when at least
one of the scene's interactions targets a node; otherwise — and before the view has reported its size — the
list is empty. A scene whose one interaction is a drag over the whole frame, with no node, always answers
`pick` with an empty list.

## The scene follows a scrolling container

A scene can answer the container it sits in — a hero that speeds up while the page is flung, a plant that
grows as it comes into view — without knowing about scrolling containers: it declares a plain **number
input** (say `boost`), and the app binds what it measures to it. The scene file holds no scroll interaction.

| `TrideInputSource` | What the input reads | Default range |
|---|---|---|
| `SCROLL_SPEED` | how fast the container moves, up or down alike, in screen heights per second; back to 0 about a tenth of a second after it stops | 0…2 onto 0…1 |
| `SCROLL_POSITION` | the scene's pass through the container: 0 as its top comes in at the bottom, 1 as its bottom leaves past the top | 0…1 onto 0…1 |

```kotlin
// Once, after the scene is loaded: the input "boost" now follows the scroll speed.
scene.bindInput("boost", TrideInputSource.SCROLL_SPEED)
// A different range: the scene's pass from 20 % to 80 % drives "grow" from 0 to 1.
scene.bindInput("grow", TrideInputSource.SCROLL_POSITION, TrideInputMapping(0.2, 0.8, 0.0, 1.0))

// A NestedScrollView whose content holds the scene's view directly:
scroller.setOnScrollChangeListener { _, _, scrollY, _, _ ->
    scene.scroll(
        offset = scrollY.toDouble(),             // how far it is scrolled
        extent = scroller.height.toDouble(),     // its visible height
        sceneTop = sceneView.top.toDouble(),     // where the scene lies in the content
        sceneHeight = sceneView.height.toDouble(),
    )
}
```

| | |
|---|---|
| `bindInput(input, source, mapping)` | from the next step the scene writes the input from the source, mapped by `TrideInputMapping(fromLow, fromHigh, toLow, toHigh)` (clamped; `null` — the default range above). Binding an input again replaces its binding. Throws `TrideException.InvalidBinding` for an input the scene lacks, one that is not a number, one the scene computes or drives by its own pointer interactions, and an empty or non-finite range |
| `unbindInput(input)` | the app may write the input again; it keeps its value. `true` when it was bound |
| `boundInputs()` | the bindings, in the order they were made: `TrideBoundInput` — `input`, `source`, `mapping` |
| `scroll(offset, extent, sceneTop, sceneHeight)` | the container, the four numbers in one unit (pixels do), all from the start of its content: how far it is scrolled, its visible height, and where the scene's top and its height lie |
| `dragAxes()` | `TrideDragAxes` (`x`, `y`): the directions the scene's own drag interactions claim. `y` means it wants vertical swipes too, which a scroll container around it would otherwise take |

- **A bound input belongs to its source.** `setBinding` on it throws until `unbindInput`. `reset()` keeps
  the bindings; a new scene starts with none, so bind again after creating another scene.
- **Nothing observes your container for you.** Call `scroll` once after the scene is created and whenever
  any of its four numbers changes (a scroll, a rotation, a layout) while a scroll source is bound. TrideKit
  refuses a value that is not finite, an `extent` of 0 or less and a negative `sceneHeight` with a
  diagnostic (`RUNTIME`, subject `scroll`) and keeps the last report.
- **The speed is measured in time, not in frames.** It is the distance over the last tenth of a second,
  divided by `extent`, so the same scrolling reads the same on a 60 and a 120 Hz screen. After `pause()` and
  `play()` the measure starts afresh: what the container moved meanwhile is not a burst of speed.
- **The values are raw.** The scene's author smooths them with a Spring on the input's data binding.

## Sound the scene hears

A scene can move to the music your app plays: its Sound effectors and Sound fields, and any property it
binds to `audio.<input>.<probe>` (bloom strength, a scale, a colour), follow what the listener hears. The
app hands the sound over and the Tride runtime analyses it — the same analysis on every platform. No
microphone, no permission.

```kotlin
// A track: TrideKit decodes it in the background and plays it with Media3 ExoPlayer (input "music").
val track = scene.attachAudioTrack(context, Uri.parse("asset:///music/focus.mp3"), loop = true)
track.play()   // at once is fine: the scene hears the music as soon as decoding reaches the playback position
track.onAnalysed = { error -> error?.let { Log.w("app", "the track cannot be decoded", it) } }
track.volume = 0.8f   // the scene hears it as loud as the listener does

// Your own ExoPlayer, here a radio stream: build it with the tap in its audio sink.
val tap = TrideKitAudioTap()
val player = ExoPlayer.Builder(context, tap.renderersFactory(context)).build()
scene.attachAudioTap(tap, input = "radio")
player.setMediaItem(MediaItem.fromUri("https://radio.example/live"))
player.prepare(); player.play()

scene.detachAudio("radio")   // the scene stops hearing the radio; the player plays on
```

| | |
|---|---|
| `attachAudioTrack(context, uri, input, loop)` | a file the app knows whole (whatever the platform decodes: mp3, AAC, Ogg, WAV, FLAC); `uri` is `asset:///…`, `file://…`, `content://…`, `android.resource://…` or `https://…`. The scene hears all of it from the start, so seeking is free. Returns a `TrideKitAudioTrack` |
| `attachAudioTap(tap, input)` | the scene hears what the player carrying `tap` plays, an endless stream such as internet radio included; the app keeps and drives the player |
| `detachAudio(input)` | the scene stops hearing `input` (its probes read 0); a track attached there stops and is released, a player plays on |
| `audioInputs` | the inputs the scene hears now |
| `TrideKitAudioTrack` | `play()`, `pause()`, `seekTo(ms)`, `positionMs`, `durationMs`, `isPlaying`, `loop`, `volume` (0…1), `muted`; `isAnalysed` — the scene has the whole file; `onAnalysed` — called once it does (`null`) or with the error when the file cannot be decoded |
| `TrideKitAudioTap` | `renderersFactory(context)` — a `RenderersFactory` whose audio sink carries the tap; `audioSink(DefaultAudioSink.Builder(context), myProcessor)` — the sink to return from your own `RenderersFactory.buildAudioSink` when the player has audio processors of its own |

- **Inputs.** `input` is the name the scene's probes listen to: `audio.music.kick` is probe `kick` of input
  `music`, the default (`TrideKitScene.DEFAULT_AUDIO_INPUT`). A scene may listen to several inputs; a sound
  attached to a busy input replaces the one there. A name is lowercase letters, digits and `_`, starting
  with a letter; another throws `IllegalArgumentException`.
- **In time with the speaker.** Before every step the scene hears the moment the listener hears: the
  player's position, which Android reports at the output (the output latency taken off). Seeks, pauses and
  new items stay in step.
- **Volume.** The scene hears what the listener hears: the volume scales its reaction, and a muted, paused,
  buffering or ended player is silence.
- **A track is decoded whole** into the scene (about 3.7 MB of analysis per stereo minute, not the
  samples), from its start, in the background. `play()` at once is fine, from any position: until decoding
  reaches the playback position the scene hears silence there (a 4-minute mp3 takes a second or two).
  `onAnalysed` says when the scene has all of it. At most two channels (left, right) are heard.
- **Your own player.** TrideKit brings `androidx.media3:media3-exoplayer` with it. `renderersFactory` and
  `audioSink` are Media3 unstable API (`@OptIn(UnstableApi::class)`); processors before the tap must not
  change the timing. One tap per player.
- **Audio focus.** A track TrideKit plays asks for audio focus and pauses when headphones are unplugged,
  like any music player; your own player behaves as you build it.
- **Threads and problems.** Attach, detach and drive tracks from the main thread; decoding and the tap work
  on their own threads. Problems arrive in `onDiagnostic` with the subject `audio.<input>`: `LOAD` for a
  file the platform cannot decode or a format the tap cannot read, `RUNTIME` for the rest.

## Pictures from the app

A scene can show your app's picture — the user's photo, an avatar, a cover — in the places its author
marked. In Tride Editor the author adds an **image input** (a binding of kind `IMAGE`, e.g. `photo`) and
binds it to the picture of an Image Texture; the picture standing there in the editor is the
**placeholder**. The scene shows the placeholder until the app hands a picture over, and again when the
picture fails. The picture is the app's: it is never written into a `.trd`, and it stays through `reset()`.

```kotlin
// A photo the user picked, from a coroutine on the main thread (lifecycleScope, viewModelScope).
val pick = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
    if (uri == null) return@registerForActivityResult
    lifecycleScope.launch {
        when (val r = scene.setImage("photo", this@MainActivity, uri)) {
            is TrideImageResult.Loaded -> Log.i("app", "photo ${r.width}x${r.height}, revision ${r.revision}")
            is TrideImageResult.Failed -> Log.w("app", "not shown: ${r.reason}")   // the placeholder is back
            TrideImageResult.Superseded -> Unit   // a later call for "photo" came first
        }
    }
}

// A picture the app downloads itself (in a coroutine): say "loading" first, then hand the bytes over.
scene.imageLoading("photo")
val bytes = withContext(Dispatchers.IO) { URL(photoUrl).readBytes() }
scene.setImage("photo", bytes)

// What the scene shows, on every change of the input.
scene.onEvent { e ->
    if (e.name == "image.photo") {
        val status = (e.payload["status"] as? TrideValue.String)?.value   // empty, loading, loaded, failed
        spinner.isVisible = status == "loading"
    }
}

scene.clearImage("photo")   // no picture: the placeholder shows
```

| | |
|---|---|
| `setImage(name, bytes)` | JPEG, PNG or WebP bytes (HEIF from Android 8). The input turns `loading` at once, the bytes are decoded off the main thread, then `Loaded(revision, width, height)` (the next step shows the picture), `Failed(reason)` (the input turns `failed`, the placeholder shows) or `Superseded` (see below). A `suspend` function; its scene calls run on the main thread whatever the caller's |
| `setImage(name, context, uri)` | the same from a `content://` (the photo picker, MediaStore), `file://` or `android.resource://` uri; a uri that cannot be opened is `Failed` |
| `setImage(name, bitmap)` | the same from your own `Bitmap`, already upright; do not recycle it before the call returns |
| `imageLoading(name)` | a picture is on its way and the app has no bytes yet (its own download): the scene sees `loading`, the picture shown stays |
| `clearImage(name)` | no picture: the placeholder shows, the pixels are let go |

- **Four states.** The scene reads the input's status — `empty`, `loading`, `loaded`, `failed` — in its
  state machine (a transition on `bindings.photo == 'loaded'`, say), and `getBinding("photo")` returns
  it. Every change comes to `onEvent` as the event `image.<input>` with `status`, `revision`, `width`,
  `height` (the picture shown; `0 × 0` when none) and, for a failure, `reason`; a failure also comes to
  `onDiagnostic` once (`LOAD`, subject `image.<input>`).
- **When it shows.** The scene lays the picture in on its next step; a paused scene shows it after its
  next `tickOnce`.
- **The newest call wins.** A decode that a later `setImage` / `imageLoading` / `clearImage` of the same
  input overtook ends `Superseded`: the scene never saw that picture, there is nothing to show.
- **No flash on a replacement.** While the next picture loads, the previous one stays on screen.
- **Fill or fit is the author's.** The Image Texture frames the picture as set in the editor: `stretch`
  (the default), `fill` — the placeholder's proportions, filled whole, the picture cropped around its
  centre — or `fit` — the whole picture, the margins in the Image Texture's edge mode (black, say). The
  app passes a picture of any size and proportions.
- **Size.** TrideKit turns the photo upright by its EXIF orientation and scales it down to 2048 px on the
  long side, the proportions kept; colours are sRGB (a Display P3 photo is converted).
- **One picture, several places.** An input bound to several fields is decoded and uploaded once.
- **Memory.** The decoded picture is kept while the scene shows it (a new view of the same scene starts
  with it) and let go once a newer picture replaced it or the input was cleared or failed.

## Threads

- **The main thread's:** everything that steps, draws, touches, subscribes or closes — `play`, `pause`,
  `tickOnce`, `reset`, `advance`, `close`, `onEvent` / `onStateChange` / `onDiagnostic` and their
  `cancel()`, `pointer`, `pick`, `scroll`, `imageLoading`, `clearImage`, the audio
  calls, and the view. From another thread such a call throws `IllegalStateException` naming the thread,
  at the call. `onEvent`, `onStateChange` and `onDiagnostic` are called on the main thread too.
- **Any thread:** the `TrideKitScene(bytes)` constructor (reading the file is real work — e.g.
  `withContext(Dispatchers.Default) { TrideKitScene(bytes) }`) and the calls that only talk to the runtime:
  `setBinding`, `getBinding`, `trigger`, `setInputs`, `inputsJson`, `readProperty`, `currentState`,
  `layerCount` / `layerId` / `layerName`, `availableBindings`, `validateBindings`, `bindInput` / `unbindInput` / `boundInputs`,
  `dragAxes`. The runtime locks itself; a value written from another thread lands on one of the next steps,
  and the state change it causes still arrives on the main thread. Write from the main thread when the
  exact frame matters.
- `setImage` is a `suspend` function: call it from any coroutine, its scene calls run on the main thread.

## Errors

These throw:

| Call | Exception | When |
|---|---|---|
| `TrideKitScene(bytes)` | `TrideException.LoadFailed` | not a `.trd`; a file that unpacks to more than 1 GiB; a broken manifest or schema; damaged 3D content (an index pointing nowhere, data past the end of its buffer, an index past its mesh's vertices — what the renderer would refuse); the scene's logic does not compile (a formula, the state machine, the bindings graph). The message says which |
| | `TrideException.NewerFormat` | the scene comes from a newer editor than the TrideKit in the app |
| | `IllegalStateException` | the device's ABI has no runtime build (a 32-bit phone); the message names the device's ABIs and the supported `arm64-v8a`, `x86_64` |
| `setBinding` | `TrideException.InvalidBinding` | the name is not declared; the value is of the wrong kind; a string not among an enum's `options`; a number outside the input's `min` / `max`; a text longer than the input's `maxLength`, or with a line break in a single-line input; a `QUAT` that is not a unit quaternion, a vector component that is not finite; a write to a `computed` binding, an image input or an input bound to a scroll source |
| `getBinding` | `TrideException.InvalidBinding` | the name is not declared |
| `trigger` | `TrideException.InvalidTrigger` | the name is not declared or is not a trigger |
| `advance` | `TrideException` | the runtime itself failed (not a bad script — that is `Stopped(0, …)`) |
| `validateBindings` | `MissingBindingsException` | `missing` — what is absent, `declared` — what there is |
| `attachAudioTrack`, `attachAudioTap` | `IllegalArgumentException` | `input` is not a scene input name (lowercase letters, digits and `_`, starting with a letter) |
| `setImage`, `imageLoading`, `clearImage` | `TrideException.InvalidImage` | the name is not an image input (a picture that does not decode is `Failed`, not an exception) |
| `bindInput` | `TrideException.InvalidBinding` | the scene lacks the input, it is not a number, the scene computes it or drives it with its own pointer interactions, or the range is empty or not finite |
| any after `close()` (except `pause` / `close`) | `IllegalStateException` | the scene is closed |
| a main-thread call (see "Threads") from another thread | `IllegalStateException` | the message names the thread |
| `view.scene = scene` | `IllegalStateException` | the scene is closed or the view is disposed; the scene shown stays |
| | `IllegalStateException` | `scene not built: …` — the scene cannot be drawn in this build of TrideKit, or its first frame failed; nothing is shown, the scene itself stays usable |

`TrideException.Internal` is an internal runtime failure; it does not occur in normal work.

Everything else the scene meets is a `TrideKitDiagnostic(kind, subject, message, code)` in `onDiagnostic` (and
a line in logcat, tags `tride.kit`, `tride.eval`), each one once, while the scene carries on. `code` names the problem
where it has a name (see "Problem codes"), `null` otherwise:

| `kind` | What | `subject` |
|---|---|---|
| `EVALUATION` | an expression or binding the scene could not evaluate | its address |
| `LOAD` | a node material's compiled package or a picture of it that could not be loaded: the material is drawn plainly | the material |
| `LOAD` | the app's picture that could not be read: the placeholder shows; a track that cannot be decoded | `image.<input>`, `audio.<input>` |
| `RUNTIME` | a step, touch or view-size call that failed | the call |
| `RUNTIME` | a change the scene made that this TrideKit cannot show; its address is in the message | `core` |
| `RUNTIME` | the scene is drawn only in part (a kind of content or a material value this TrideKit does not draw yet); the same text is in `scene.partialDrawNotice`. It comes after the first frame, later than the `scene` setter returns | `partialDraw` |
| `RUNTIME` | the scene did not come whole in 10 s, or is not drawn any more: see the codes below | `frameExecutor` |

`POINTER` stays in the enum and is not raised any more.

### Problem codes

`TrideKitDiagnostic.code` names a problem where it has a name, the same on iOS and the web, so an app tells
problems apart without reading the message (its words may change between releases); `null` for the rest:

```kotlin
scene.onDiagnostic { problem ->
    if (problem.code == "material.glass-simplified") report(problem.subject)
}
```

| `code` | What | `subject` |
|---|---|---|
| `material.package-missing`, `material.package-stale`, `material.package-version`, `material.package-refused` | a node material the scene cannot draw as saved is drawn plainly: open the scene in the Tride editor of this version and export it again | the material |
| `material.picture-refused` | a picture a node material samples is larger than 4096 px on a side, missing from the scene or not a PNG or JPEG: the material is drawn plainly; open the scene in the Tride editor of this version, which makes a large one smaller, and export it again | the material |
| `material.package-renderer-refused` | this device's renderer could not load the scene's compiled material, or it did not come within 10 s, or a picture of it is larger than the device's textures: the material is drawn plainly. One that comes late takes its own look by itself | `/materialOverrides/<material>` |
| `material.glass-simplified` | a material is glass (transmission, volume, index of refraction) on an object whose look draws no glass: it is drawn without it | `/materialOverrides/<material>` |
| `host` | the scene is drawn only in part, without a picture or an environment map, say; the same text is in `partialDrawNotice` | `partialDraw` |
| `scene.first-frame-stalled` | the scene did not come whole in 10 s: it shows what came of it and draws the rest when it comes | `frameExecutor` |
| `runtime` | the scene is not drawn any more: the renderer refused a part of its data twice, the second time after a new start; the view keeps its last picture. The scene shown again in a view starts anew | `frameExecutor` |
| `environment.map-without-diffuse` | an environment map without its own diffuse light: the light is taken from the map approximately | `/environments` |
| `environment.light-not-built`, `environment.sky-not-drawn` | the environment's light or the sky could not be built: the light before it stays, the sky is not drawn | `/environments` |
| `view.grading-not-built`, `view.pixelation-not-built` | the colour grading or the pixelation could not be built: the frame is drawn without it | `/render_settings` |
| `core.notice` | a notice of the runtime (a file from a newer format, a setting not drawn yet, a change that cannot be shown) | `core` |

`readProperty` answers `null` and `pick` an empty list when there is nothing to report. TrideKit's debug
lines are off by default; turn them on with `adb shell setprop log.tag.tride.kit DEBUG`.
