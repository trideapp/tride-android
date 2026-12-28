/**
 * What TrideKit's own views and checks ask of a `TrideKitScene` beyond its public calls, handed on to its
 * implementation (`SceneImpl`): attaching a bridge, the view's frames, the sound inputs, the picture load, the
 * test counters. One source for both platforms: each one's `TrideKitScene` holds its `SceneImpl` as `impl`.
 *
 * Public API (internal): `attach` (the synchronous build) / `build` / `stepBuild` / `finishBuild` / `isBuilding` / `isBuildingInto` / `awaitBuildPrepared` / `nextBuildStep` /
 * `prepareStartedForChecks` /
 * `buildReport` / `detach` / `attachedBridge`, `onFrame` / `loopResumed` / `wakeOnce`,
 * `hasFrameInFlight` / `awaitFrameInFlight`, `isClosed`, `drawsTransparent`, `checkOpenOnMain`, `audio` /
 * `audioHeard`, `loadImage` / `keptPictures`, `viewportSize`, `tickCount`, `reportFromView`,
 * `deliverCoreNotices`, `drawnEntities` / `drawnCamera` (the checks' way to a drawn object),
 * `frameExecutorApplies` (the executor's `apply` calls).
 */
package studio.tride.kit

internal val TrideKitScene.attachedBridge: FilamentSceneBridge? get() = impl.attachedBridge
internal val TrideKitScene.audio: SceneAudioInputs get() = impl.audio
internal val TrideKitScene.isClosed: Boolean get() = impl.isClosed
internal val TrideKitScene.viewportSize: Pair<Float, Float> get() = impl.viewportSize
internal val TrideKitScene.hasFrameInFlight: Boolean get() = impl.hasFrameInFlight
internal val TrideKitScene.tickCount: Long get() = impl.tickCount

internal fun TrideKitScene.checkOpenOnMain() = impl.checkOpenOnMain()
internal fun TrideKitScene.attach(bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener? = null) = impl.attach(bridge, assets, listener)
internal fun TrideKitScene.build(bridge: FilamentSceneBridge, assets: KitAssets?, listener: SceneBuildListener) = impl.build(bridge, assets, listener)
internal fun TrideKitScene.stepBuild(bridge: FilamentSceneBridge, oneStep: Boolean = false): Boolean = impl.stepBuild(bridge, oneStep)
internal fun TrideKitScene.displayFrame(frameTimeNanos: Long, periodNs: Long) = impl.displayFrame(frameTimeNanos, periodNs)
internal fun TrideKitScene.isBuildingInto(bridge: FilamentSceneBridge): Boolean = impl.isBuildingInto(bridge)
internal fun TrideKitScene.awaitBuildPrepared() = impl.awaitBuildPrepared()
internal val TrideKitScene.nextBuildStep: String? get() = impl.nextBuildStep
internal var TrideKitScene.prepareStartedForChecks: (() -> Unit)?
    get() = impl.prepareStartedForChecks
    set(value) { impl.prepareStartedForChecks = value }
internal fun TrideKitScene.finishBuild() = impl.finishBuild()
internal val TrideKitScene.isBuilding: Boolean get() = impl.isBuilding
internal val TrideKitScene.buildReport: Map<String, Double> get() = impl.buildReport
internal val TrideKitScene.buildLongestStep: String get() = impl.buildLongestStep
internal fun TrideKitScene.detach(from: FilamentSceneBridge) = impl.detach(from)
internal fun TrideKitScene.onFrame(frameTimeNanos: Long, maxDtMs: Float = SceneImpl.MAX_DT_MS) = impl.onFrame(frameTimeNanos, maxDtMs)
internal fun TrideKitScene.loopResumed() = impl.loopResumed()
internal fun TrideKitScene.wakeOnce(dtMs: Float, maxStepMs: Float = SceneImpl.MAX_DT_MS) = impl.wakeOnce(dtMs, maxStepMs)
internal fun TrideKitScene.awaitFrameInFlight() = impl.awaitFrameInFlight()
internal fun TrideKitScene.drawsTransparent(): Boolean = impl.drawsTransparent()
internal fun TrideKitScene.audioHeard(input: String): Heard? = impl.audioHeard(input)
internal fun TrideKitScene.keptPictures(name: String): Set<Long> = impl.keptPictures(name)
internal suspend fun TrideKitScene.loadImage(name: String, decode: () -> HostPixels): TrideImageResult = impl.loadImage(name, decode)
internal fun TrideKitScene.reportFromView(subject: String, message: String) = impl.reportFromView(subject, message)
internal fun TrideKitScene.deliverCoreNotices() = impl.deliverCoreNotices()
internal fun TrideKitScene.drawnEntities(): Map<String, Int> = impl.drawnEntities()
internal fun TrideKitScene.drawnCamera(): String? = impl.drawnCamera()
internal val TrideKitScene.frameExecutorApplies: Long get() = impl.executorApplies
