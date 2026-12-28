# TrideKit for Android — Tride 0.26.0

Plays Tride scenes (`.trd`) in an Android app: the Tride runtime, Filament rendering (Vulkan on a phone,
OpenGL ES on the emulator) and a Compose view over them. A scene is built in Tride Editor ([tride-editor](https://github.com/trideapp/tride-editor)) and exported
as `.trd`; the app only writes values into it (bindings) and fires triggers, and the scene decides what to
show. It is the same scene and the same runtime as on the iPhone and in the browser.

This repository is built from the Tride source repository: one commit is one release; changes are not
accepted here — questions and bugs: support@tride.ws. Licence — `LICENSE` (Tride Players Licence 1.3); third-party
components and their licences — `THIRD_PARTY_NOTICES.md`; which build the release comes from — `SNAPSHOT.md`;
what is new — `CHANGELOG.md`.

## What is inside

| | |
|---|---|
| Maven Central | `ws.tride:tride-core`, `tridekit`, `tridekit-compose`, `tridekit-multiplatform` 0.26.0 and the Filament they are built on, `ws.tride.filament:filament-android`, `gltfio-android`, `filament-utils-android` — `mavenCentral()`, no account or token |
| `maven/` | the same packages as a Maven repository in a folder, to build offline |
| GitHub Packages | the same packages as this repository's Maven packages — Gradle fetches them with a GitHub token |
| Releases | `TridePlayer.apk` — the example player, ready to install |
| `Sources/` | the libraries' Kotlin sources: `tridekit` (the Filament bridge, `TrideKitScene`), `tridekit-compose` (`TrideSceneView`), `tride-core` (the uniffi binding over the prebuilt runtime `.so`). They also sit beside each AAR as a `-sources.jar` — Android Studio shows them when you jump into the library's code |
| `Examples/TridePlayer` | the example's source — a Gradle project that takes TrideKit from `maven/` |
| `Examples/TridePlayerKMP` | the Kotlin Multiplatform example — a shared Compose Multiplatform screen on `tridekit-multiplatform`, the Android and desktop apps (see "Kotlin Multiplatform") |
| `Docs/` | [API](Docs/API.md) |

## Installing the APK

`TridePlayer.apk` is under Releases. A phone with Android 7.0+ (arm64) or an x86_64 / arm64 emulator:
`adb install -r TridePlayer.apk`, or copy the file to the phone and open it. The APK is signed with a debug
key: it will not install over a version from another source — remove the old one first.

TridePlayer: "Open .trd…" at the top opens a scene exported from Tride Editor (a file on the phone). Touches
reach the scene's own interactions. "Bindings" lists every value and trigger
of the scene with its current value.

## Your own app

Requirements: Kotlin 2.4, `compileSdk 37`, `minSdk 24`; ABIs `arm64-v8a` and `x86_64`. TrideKit, the
Filament it is built on (`ws.tride.filament`, Tride's build of Filament), JNA and the rest come from Google
and Maven Central by themselves.

- The example builds with Android Gradle Plugin 9.2.1 + Gradle 9.7.0 + JDK 22 (Gradle 9.7 runs on JDK
  17–26), R8 included. Kotlin is built into AGP 9: the `org.jetbrains.kotlin.android` plugin is not
  needed, `org.jetbrains.kotlin.plugin.compose` stays.
- `abiFilters` is required (step 2): the Tride runtime is built only for `arm64-v8a` and `x86_64`, while
  Filament and JNA also bring 32-bit libraries. Without the filter the APK installs on a 32-bit phone, and
  there `TrideKitScene(…)` throws an `IllegalStateException` naming the ABIs; with the filter such a phone
  simply does not install the app. On 64-bit devices the filter also drops the unused 32-bit libraries.

1. The repositories in `settings.gradle.kts` — the usual two; TrideKit and its Filament are on Maven
   Central:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

   Up to 0.20.0 TrideKit was `studio.tride:*` on GitHub Packages only; from 0.21.0 it is `ws.tride:*`
   (the Kotlin packages, `studio.tride.kit`, are the same). To build offline, copy this repository's
   `maven/` folder into the project (e.g. as `tride-maven`) and put it first:

```kotlin
        exclusiveContent {
            forRepository { maven { url = uri(file("tride-maven")) } }
            filter {
                includeGroup("ws.tride")             // TrideKit
                includeGroup("ws.tride.filament")    // the Filament TrideKit is built on
            }
        }
```

   The same packages are also this repository's GitHub Packages (`https://maven.pkg.github.com/trideapp/tride-android`):
   Gradle asks it for a GitHub token (classic) with `read:packages` even for a public package.

2. The app module's dependency (the Compose view brings `tridekit` and `tride-core` with it):

```kotlin
android { defaultConfig { ndk { abiFilters += listOf("arm64-v8a", "x86_64") } } }   // required, see the requirements
dependencies { implementation("ws.tride:tridekit-compose:0.26.0") }
```

3. Put a `.trd` exported from Tride Editor into `src/main/assets/` and show it:

```kotlin
@Composable
fun SceneView() {
    val context = LocalContext.current
    var scene by remember { mutableStateOf<TrideKitScene?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            // Reading the file is real work: off the main thread.
            scene = withContext(Dispatchers.Default) {
                TrideKitScene(context.assets.open("scene.trd").use { it.readBytes() })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = e.message   // a broken file, a scene from a newer editor, a 32-bit phone
        }
    }
    scene?.let { s ->
        // Before the view: Compose disposes in reverse order — the view goes first, then the scene closes.
        DisposableEffect(s) { onDispose { s.pause(); s.close() } }
        TrideSceneView(scene = s, modifier = Modifier.fillMaxSize(), pixelScale = 2f, onViewCreated = { s.play() })
    }
    loadError?.let { Text(it) }
}
```

Then `scene.setBinding("<name>", TrideValue.Number(value))` for the scene's inputs, `scene.trigger("<name>")`
for its triggers, `scene.onEvent { … }` for the scene's events and `scene.onDiagnostic { … }` for problems it
meets (their codes: "Problem codes" in [Docs/API.md](Docs/API.md)). Subscribe and write the first values before `play()`: the first step takes them and brings the
initial events (see "Order of calls and the first frame" in [Docs/API.md](Docs/API.md)). The whole API is in [Docs/API.md](Docs/API.md). Which Tride the app carries —
`TrideKitScene.buildInfo` (release, commit, `.trd` format); attach it to bug reports.

## Frame statistics: when to lower quality

`scene.frameStats()` (main thread; `TrideKitScene.frameStats()` in Kotlin Multiplatform too) tells you whether
the view showing the scene keeps up. It is `null` while no view shows the scene; a new view, or another scene on
the view, counts from zero. The counters only grow: read twice and take the difference over the window you want.

```kotlin
var last = scene.frameStats()
// once a second, on the main thread
val now = scene.frameStats() ?: return
val before = last ?: now
last = now
val gpuBehind = now.framesDroppedByGpu - before.framesDroppedByGpu
val mainBehind = now.vsyncsMissed - before.vsyncsMissed
if (gpuBehind > 3) view.pixelScale = 2f              // fewer pixels, or preferredFps = 30, or render knobs off
if (mainBehind > 3) { /* your own work on the main thread is too long */ }
```

| Field | Means |
|---|---|
| `framesDrawn` | Frames handed to Filament |
| `framesDroppedByGpu` | Frames Filament skipped because the GPU had not finished the ones before: **the GPU is behind**. On the desktop (`TrideKitOffscreen`) also frames not drawn while both read-backs of the frames before were out |
| `vsyncsMissed` | Display periods by which frames that were due came late: **the main thread is behind**. A render rate that does not divide the screen's (50 or 45 on 60 Hz) or a low one (30 on 120 Hz) is on time; an on-demand view with nothing to draw counts nothing. On Android, from 0.26, a period is the frame the screen gives, measured as frames come, not the rate it says: a Galaxy S21 says 120 Hz and often shows 60, so the same delay is about half the number 0.25 counted there (check a threshold of your own). Until the main thread has been free early in four frames, and again after the screen changes its rate, a frame in time is never counted and a steady delay may be counted short. On the desktop a period is that of `displayRefreshRate` |
| `stepsLate` | Wakes that found the scene's background step unfinished (its own thread is behind) |
| `gpuMillis` | GPU time of the last frame Filament timed (median of its recent ones), ms; `null` before three frames were timed or where the backend times none (OpenGL ES without timer queries measures until the GPU is done) |
| `gpuFramesTimed`, `gpuMillisTotal` | Frames Filament timed on the GPU, each once, and their GPU time added up, ms (`null` until one was timed, always where the backend times none). A window's mean GPU time of a frame: the difference of `gpuMillisTotal` over that of `gpuFramesTimed` |
| `ticks`, `tickMillis` | The scene's ticks that reached the view and the time the runtime spent in them, ms, on whichever thread ticks (`tickOnce`, `advance`, `reset` not counted) |
| `targetFrameMillis` | The frame time the view aims at: `1000 × interval / refreshRate` for its `preferredFps` on its display (the desktop assumes 60 Hz unless the app sets `displayRefreshRate`) |
| `resolutionScaleX`, `resolutionScaleY` | The scale dynamic resolution drew the last frame at; 1 when it is off |
| `adaptationLevel`, `adaptationReason`, `bottleneck` | Where the adaptive-load policy stands (below): its level (0 = nothing lowered), why (`HEAT`, `CPU`, `GPU`, `LOSSES`, `MANUAL`), the side the losses of the last 2 s show. 0, `NONE`, `UNSEEN` while it is off |

**Lower quality on `framesDroppedByGpu` and `vsyncsMissed`, not on `gpuMillis`.** `gpuMillis` is the GPU time at
the clock the GPU ran at, not spare capacity: a phone's GPU clock follows the load, so the same scene measured
7.2 ms at 60 fps and 12.0 ms at 30 on one iPhone, and on a Galaxy S21 a view's time fell 35 % when a second view
appeared while its frame rate fell from 57 to 47. With several views on one screen the view drawn second carries
its neighbour's GPU work inside its `gpuMillis` (+55–60 % on the iPhone): do not add the views' numbers.

**Measuring a scene.** For a frame-time table read `gpuFramesTimed` / `gpuMillisTotal` and `ticks` / `tickMillis`
twice and take the differences: every frame Filament timed counts once, so the mean is the frames' own, not a
sample of `gpuMillis`. A frame's GPU time arrives a few frames late: the last frames of a window count in the
next one. The same caveats hold: the GPU's clock, and the neighbour's work on a shared screen.

Device heat is not in these numbers: read `PowerManager.getThermalHeadroom` (at most once a second) yourself, or
let the scene do it (below).

### Dynamic resolution

Instead of lowering quality yourself, let Filament draw the scene at fewer pixels while the GPU is behind:

```kotlin
scene.setRenderOverrides(TrideRenderOverrides(
    dynamicResolution = TrideDynamicResolutionOverride(enabled = true, minScale = 0.5f, maxScale = 1f),
))
```

- It goes both ways: on over a scene that has it off, off over one that has it on (the scene's scales stay for
  when you clear the knob). Scales are clamped as Filament clamps them: `minScale` within 1/1024…2, `maxScale`
  within `minScale`…2, each clamp said once (`onDiagnostic`). The scene's quality setting stays.
- `temporalEffects = false` switches it off whatever `dynamicResolution` says.
- It aims at `targetFrameMillis` and reads the same GPU time as `gpuMillis`: use it on a screen with **one playing
  scene**. In a carousel play the item on screen and pause the others, or the second view shrinks for its
  neighbour's work.
- Where the GPU backend times no frame Filament keeps the full resolution; the scene says so once.
- Measured on a Galaxy S21 (busy scene, 60 fps): 56.5–57 fps with it against 54.5 without, frames dropped halved;
  at 30 fps that scene kept its rate without it and dynamic resolution never engaged. It does not replace a lower
  `preferredFps` or `pixelScale` on a hot phone.

## Adaptive load: the scene lowers its load when the phone heats up

Instead of a quality table of your own, turn on the ready policy — one line, off by default:

```kotlin
scene.adaptation = TrideKitAdaptation.BALANCED   // SHARP, SMOOTH; OFF (the default) changes nothing
scene.onAdaptationChange { change -> Log.i("app", "level ${change.level}: ${change.reason}") }   // optional
```

TrideKit reads the device's heat and the view's frame losses about once a second; the level it picks lowers, in
this order for `BALANCED`: the frame rate to 30, the sharpness (the view's pixel scale), how often the scene's
costliest cloners are recomputed, then the effects. `SHARP` keeps sharpness for last (text, fine detail), `SMOOTH`
keeps the frame rate for last (scenes under a finger). Heat Fair is level 1, Serious level 2 and one more every 2
minutes, Critical all; 2 seconds of lost frames step down one more. It steps up again one level at a time, after
a calm minute. The scene's logic always runs 60 steps a second and the number of clones never changes.

- **The heat signal**: Android 11+ — `PowerManager.getThermalHeadroom(10)` at most every 10 s (the thresholds of
  Android 15, else 0.85 / 0.95 / 1.0), the thermal status as confirmation; Android 10 — the thermal status;
  Android 7–9 and the desktop JVM — none: the policy sees frame losses only (the log says so once).
- The view's `preferredFps` and `pixelScale` are the ceilings (60 and the screen's density when unset);
  `scene.minFps` and `scene.minPixelScale` the floors (default: no rate floor; half the density, never below 1).
- `scene.adaptationLevel = 2` sets the level yourself; `null` gives it back to the policy.
- `scene.frameStats()` carries `adaptationLevel`, `adaptationReason` and `bottleneck`; the same in Kotlin
  Multiplatform (`TrideKitScene.adaptation`).
- Simpler effects: noise and Curl fields drop their finest octaves where those change the result by at most 5 %
  of its range, so the motion turns a little smoother; a Curl cloud rebuilds its paths once when the step comes and
  once when it goes. The cheaper bloom of this step is not built yet: the bloom stays as designed (the log says so
  once).

## Sound the scene hears

A scene can move to the music your app plays: its Sound effectors and Sound fields, and any property it
binds to `audio.<input>.<probe>` (bloom strength, a scale, a colour), follow the sound. No microphone, no
permission. `attachAudioTrack(context, uri)` plays a file the scene hears; `attachAudioTap(tap, input)` lets
it hear your own ExoPlayer, built with the tap in its audio sink, internet radio included;
`detachAudio(input)` stops. See [Docs/API.md](Docs/API.md).

```kotlin
val track = scene.attachAudioTrack(context, Uri.parse("asset:///music/focus.mp3"))   // input "music"
track.play()   // at once: the scene hears the music as soon as decoding reaches the playback position
```

## Pictures from the app

A scene can show your app's picture — the user's photo, an avatar, a cover — in the places its author
marked. In Tride Editor the author adds an **image input** (a binding of kind `image`, e.g. `photo`) and
binds it to the picture of an Image Texture; the picture already standing there is the **placeholder**.
The scene shows the placeholder until the app hands a picture over, and again when the picture fails. The
picture is the app's: it is never written into a `.trd`.

```kotlin
// From a coroutine (lifecycleScope, viewModelScope); the photo picker gives a content:// uri.
scene.imageLoading("photo")                         // the scene sees "loading"; the picture shown stays
when (val r = scene.setImage("photo", context, uri)) {
    is TrideImageResult.Loaded -> Log.i("app", "photo ${r.width}x${r.height}")   // from the next step
    is TrideImageResult.Failed -> Log.w("app", "not shown: ${r.reason}")         // the placeholder is back
    TrideImageResult.Superseded -> Unit             // a later call for "photo" came first
}
scene.clearImage("photo")                           // no picture: the placeholder shows
```

- `setImage(name, bytes)` takes JPEG, PNG or WebP bytes (HEIF from Android 8); `setImage(name, context,
  uri)` reads a `content://`, `file://` or `android.resource://` uri; `setImage(name, bitmap)` takes your
  own upright `Bitmap`. Each ends in `Loaded`, `Failed(reason)` or `Superseded` — a later `setImage` /
  `imageLoading` / `clearImage` of the same input came first, so the scene never saw this picture.
- `imageLoading(name)` says a picture is on its way before you have its bytes (your own download).
- A name that is no image input of the scene throws `TrideException.InvalidImage` and changes nothing; a
  picture the device cannot decode or a uri it cannot open is `Failed`, never a throw.
- The scene's state machine reads the input's status — `empty`, `loading`, `loaded`, `failed` — which is
  also what `getBinding("photo")` returns; every change comes to `onEvent` as the event `image.<input>`
  (`status`, `revision`, `width`, `height`, `reason`).
- Fill or fit is the author's: the Image Texture stretches the picture, fills the placeholder's
  proportions (cropped around the centre) or fits it whole with margins. The app passes any size.
- TrideKit decodes off the main thread, turns the photo upright by its EXIF orientation and scales it
  down to 2048 px on the long side. While a new picture loads the previous one stays: no flash of the
  placeholder. A paused scene shows a new picture after its next `tickOnce`.

More in [Docs/API.md](Docs/API.md).

## The scene follows a scrolling container

A scene can answer the container it sits in — it declares a plain number input (say `boost`) and the app
binds what it measures to it: `TrideInputSource.SCROLL_SPEED` (how fast the container moves, up or down
alike, in screen heights per second) or `SCROLL_POSITION` (the scene's pass through the container, 0 as its
top comes in at the bottom, 1 as its bottom leaves past the top). Nothing watches your container for you:
report it with `scroll(offset, extent, sceneTop, sceneHeight)` — the four numbers in one unit — once after
the scene is created and whenever it moves.

```kotlin
scene.bindInput("boost", TrideInputSource.SCROLL_SPEED)   // unbindInput("boost") lets go

// A NestedScrollView whose content holds the scene's view directly:
scroller.setOnScrollChangeListener { _, _, scrollY, _, _ ->
    scene.scroll(
        offset = scrollY.toDouble(), extent = scroller.height.toDouble(),
        sceneTop = sceneView.top.toDouble(), sceneHeight = sceneView.height.toDouble(),
    )
}
```

`bindInput(input, source, mapping)` takes a `TrideInputMapping` to pick the range, `boundInputs()` lists the
bindings, `dragAxes()` says whether the scene's drags also claim vertical swipes. A bound input belongs to
its source: `setBinding` on it throws until `unbindInput`. See [Docs/API.md](Docs/API.md).

## Kotlin Multiplatform

`ws.tride:tridekit-multiplatform` gives the scene and its view to common code (Compose Multiplatform): one
dependency in `commonMain`, the targets `android` and `jvm` (desktop).

```kotlin
// shared/build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies { implementation("ws.tride:tridekit-multiplatform:0.26.0") }
    }
}
```

```kotlin
// commonMain
val scene = remember(bytes) { TrideKitScene(bytes).also { it.play() } }
DisposableEffect(scene) { onDispose { scene.close() } }   // before the view: the view goes first
TrideSceneView(scene, Modifier.fillMaxSize())
```

`TrideKitScene` (package `studio.tride.kit.multiplatform`) has the platform names for what common code needs:
`play` / `pause` / `isPlaying`, `tickOnce`, `reset`, `availableBindings`, `setBinding` / `getBinding` with a
`TrideValue` of its own, `trigger`, `pointer` (a finger the app hands on, in dp), `onEvent`, `onStateChange`,
`close`. Diagnostics (`onDiagnostic`), `setInputs` and `validateBindings` are not in common code in this
release. The render knobs (`setRenderOverrides`, dynamic resolution included) and frame statistics
(`frameStats`) are in common code. Pictures, sound and scrolling stay in `tridekit` / `tridekit-compose`, which
`androidMain` can use directly. Main thread only.

On Android it is TrideKit itself. On the desktop (`jvm`) it is TrideKit for desktop (`ws.tride:tridekit-jvm`,
which the package brings) and draws on Windows x64 (Vulkan) and macOS arm64 (Metal). The native library
comes in a runtime jar per platform, which the desktop app adds itself:

```kotlin
// desktopApp/build.gradle.kts
dependencies {
    implementation("ws.tride:tridekit-jvm-runtime-macos-arm64:0.26.0")   // or tridekit-jvm-runtime-windows-x64
}
```

Elsewhere (Linux, another architecture, Windows without a Vulkan loader, a desktop app without the runtime
jar) `TrideKitPlatform.isSupported` is `false` and `TrideKitScene(bytes)` throws
`TrideUnsupportedPlatformException` naming the reason (and logs it once) — handle it like a file that did
not load. The desktop plays no sound yet. `Examples/TridePlayerKMP/desktopApp/build.gradle.kts` picks the
runtime jar of the platform it builds on.

Without the package, TrideKit goes into `androidMain` and the scene is your own `expect` composable; declared
in `commonMain`, `tridekit-compose` resolves but common code does not see its classes. A library module
takes Android with `com.android.kotlin.multiplatform.library` (AGP 9 no longer combines `kotlin.multiplatform`
with `com.android.library`). `Examples/TridePlayerKMP` is the whole recipe: a shared Compose Multiplatform
screen, the Android app and the desktop app around it.

## The example from source

```bash
cd Examples/TridePlayer
./gradlew :app:assembleRelease      # JAVA_HOME = JDK 17–26, ANDROID_HOME = an Android SDK with Platform 37
adb install -r app/build/outputs/apk/release/app-release.apk
```

The Kotlin Multiplatform example:

```bash
cd Examples/TridePlayerKMP
./gradlew :androidApp:assembleRelease   # the Android app: androidApp/build/outputs/apk/release/
./gradlew :desktopApp:run               # the desktop app
```

Use `release` for speed: a debuggable build (`assembleDebug`) uploads a scene's meshes several times slower,
and a scene with growing geometry stutters on it.

## Versions

A scene opens in the TrideKit of the same release and newer. In an older TrideKit, a scene from a newer
editor that uses something TrideKit does not know does not open ("newer format": update Tride); any other
scene from a newer editor opens with a warning that part of it may not show. Take the editor from the
release with the same number in `tride-editor`.

From 0.26 a picture in a scene file larger than 4096 px on a side is not drawn (`setImage` scales its own). The
editor of 0.26 makes such a picture smaller when the scene is opened: open it there and export it again.
