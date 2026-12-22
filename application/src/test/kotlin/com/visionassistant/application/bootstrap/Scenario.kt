package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.permitsInput
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.delivery.ModelSmoke
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.CatalogRevision
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*

/** Only the hardware, store and transport are replaced. All tasks, policies and sessions are real. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Scenario(
    val test: TestScope,
    val install: Install = Install(),
    timing: SessionTimingPolicy = SessionTimingPolicy(),
    initial: DeviceAccess = access,
    settings: AppPreferences = AppPreferences(),
    freshInstall: Boolean = false,
    uiScope: kotlinx.coroutines.CoroutineScope = test.backgroundScope,
) {
    val clock = test.testScheduler
    private val compute = StandardTestDispatcher(clock)
    val camera = Camera { clock.currentTime }
    val vlm = Vision()
    val voice = VoicePort()
    val detectors = Detectors()
    val prefs = Prefs(settings.copy(hasSeenIntro = !freshInstall))
    val signals = mutableListOf<HapticSignal>()
    var thermalSevere = false
    var currencyHead: BanknoteHead? = null
    private val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
    private val glossary = Definitions(prompts,
        listOf(CocoEntry(0, "cup", "cốc", listOf("ly")), CocoEntry(1, "cow", "bò", emptyList())),
        listOf(SignEntry(0, "stop", "R.122", "Hiệu lệnh", "Dừng lại", "")))
    private val models = object : ModelStore {
        override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
        override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId,
            artifactRootPath = "/test", bundleVersion = "fixture", installedTier = install.tier,
            banknoteHead = if (modelId == ModelRole.BANKNOTE_FUSION) currencyHead else null,
            requireDenominationAgreement = currencyHead != null,
            nonVndThreshold = if (currencyHead == BanknoteHead.VND_ASCENDING_WITH_OTHER) 0.75f else 1.01f,
            minFusedConfidenceScore = if (currencyHead == null) null else 0f)
        override suspend fun isBundleVerified(bundleId: BundleId) =
            if (bundleId == BundleId.VLM) install.vision else install.core
    }
    val controller = AssistantController(uiScope, prefs, install, install) {
        FeatureServices(camera, vlm, detectors, voice, models,
            HapticFeedback { signal, enabled -> if (enabled) signals += signal }, glossary, { false },
            { clock.currentTime }, compute, timing, thermalSevere = { thermalSevere })
    }
    val state get() = controller.state.value
    val session get() = requireNotNull(state.session)
    val retainedFrame: FrameBuffer? get() = session.photoId?.let(controller.photos::resolve)

    suspend fun pendingSave(): SystemRequest.SavePhoto {
        val request = controller.systemRequests.first() as SystemRequest.SavePhoto
        check(session.accepts(request))
        checkNotNull(controller.photos.resolve(request.photoId))
        return request
    }

    init {
        controller.foreground(initial)
        clock.runCurrent()
    }

    fun send(vararg events: Action) {
        events.forEach { controller.send(it) }
        clock.runCurrent()
    }
    /** Advance only by actions that are available to a person on the current screen. */
    fun reachGuide(id: String): FirstUse.Guide {
        val seen = mutableSetOf<FirstUse.Address>()
        while (true) {
            val step = requireNotNull(state.currentGuide) { "No guide while looking for $id" }
            if (step.tip.id == id) return step
            check(seen.add(step.address) && step.canAdvance && state.permitsInput(step.advance())) {
                "Cannot reach $id from ${step.address}"
            }
            send(step.advance())
        }
    }
    fun pass(ms: Long) {
        clock.advanceTimeBy(ms)
        clock.runCurrent()
    }
    fun feed(value: Feed = Feed.READY) = send(Action.CameraState(session.bindGeneration, value))
    fun open(mode: FeatureMode) {
        send(Action.Open(mode))
        feed()
    }
    fun photo() {
        open(FeatureMode.VQA)
        send(Action.Capture)
    }
    fun ask(text: String) = send(Action.Edit(text), Action.Submit)

    companion object {
        val access = DeviceAccess(Access.GRANTED, Access.GRANTED)
    }
}

internal class Install : ModelProvisioner, ModelSmoke {
    val checks = mutableListOf<Pair<ModelRole, Boolean>>()
    val outcomes = mutableMapOf<ModelRole, SmokeResult>()
    var smokeDelay = 0L
    override suspend fun check(id: ModelRole, retryInterrupted: Boolean): SmokeResult {
        check(core && vision)
        checks += id to retryInterrupted
        delay(smokeDelay)
        return outcomes[id] ?: SmokeResult.PASS
    }

    var core = true
    var vision = true
    var existed = false
    var tier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN
    var nextCore = ProvisionStatus.READY
    var nextVlm = ProvisionStatus.READY
    var nextOtaResult = com.visionassistant.domain.task.model.OtaCheckResult(
        com.visionassistant.domain.task.model.OtaCheckStatus.UP_TO_DATE,
        activeVersion = "1.0.0",
        catalogSeq = 1L,
        messageVi = "Ứng dụng đang ở phiên bản mới nhất.",
    )
    var latency = 0L
    var wifiConnected = false
    var preparedForUpdateCalls = 0
    var clearedPendingUpdateCalls = 0
    val calls = mutableListOf<Pair<String, Boolean>>()
    val otaChecks = mutableListOf<Boolean>()
    override suspend fun isWifiConnected() = wifiConnected
    private var installedUpdate: CatalogRevision? = null
    override fun ensureUpdateReady(target: CatalogRevision, wifiOnly: Boolean) = flow {
        if (target == installedUpdate) {
            emitAll(ensureAllBundlesReady(wifiOnly))
            return@flow
        }
        check(nextOtaResult.revision == target)
        preparedForUpdateCalls++
        val oldCore = core
        val oldVision = vision
        core = false
        vision = false
        try {
            ensureAllBundlesReady(wifiOnly).collect { progress ->
                if (progress.status == ProvisionStatus.READY) {
                    installedUpdate = target
                    existed = true
                }
                emit(progress)
            }
        } finally {
            if (installedUpdate != target) {
                core = oldCore
                vision = oldVision
                clearedPendingUpdateCalls++
            }
        }
    }

    override suspend fun checkModelUpdates(wifiOnly: Boolean): com.visionassistant.domain.task.model.OtaCheckResult {
        otaChecks += wifiOnly
        delay(latency)
        return nextOtaResult
    }
    override suspend fun hasPriorInstall() = existed
    override suspend fun areAllRequiredBundlesVerified() = core && vision
    override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
        if (!core) plan("core", wifiOnly).collect { if (it.status != ProvisionStatus.READY) emit(it) }
        if (!core) return@flow
        if (!vision) emitAll(plan("vision", wifiOnly))
        else emit(ProvisionProgress(ProvisionStatus.READY, 100))
    }
    override fun probeDeviceProfile(): DeviceProfile = error("the UI must not select a runtime")
    override fun portableAlternativeBytes() =
        if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN && vision) 2_951_255_968L else null
    override fun ensurePortableVlm(wifiOnly: Boolean) = plan("portable", wifiOnly)

    private fun plan(component: String, wifi: Boolean) = flow {
        calls += component to wifi
        emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 41))
        delay(latency)
        val status = if (component == "core") nextCore else nextVlm
        if (status == ProvisionStatus.READY) {
            if (component == "core") core = true else vision = true
            if (component == "portable") tier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT
        }
        emit(ProvisionProgress(status, if (status == ProvisionStatus.READY) 100 else 41))
    }
}

internal class Prefs(initial: AppPreferences) : PreferencesStore {
    override val preferencesFlow = MutableStateFlow(initial)
    private val prefs get() = preferencesFlow.value
    var themeWriteDelayMs = 0L
    var failThemeWrite = false
    override suspend fun updateTheme(mode: ThemeMode) {
        kotlinx.coroutines.delay(themeWriteDelayMs)
        if (failThemeWrite) throw java.io.IOException("Storage unavailable")
        preferencesFlow.value = prefs.copy(themeMode = mode)
    }
    override suspend fun updateFontScaleStep(step: Int) { preferencesFlow.value = prefs.copy(fontScaleStep = step) }
    override suspend fun updateSpeechSpeed(scale: Float) { preferencesFlow.value = prefs.copy(speechSpeedScale = scale) }
    override suspend fun updateHighContrast(enabled: Boolean) { preferencesFlow.value = prefs.copy(highContrast = enabled) }
    override suspend fun updateAutoRead(enabled: Boolean) { preferencesFlow.value = prefs.copy(autoReadResult = enabled) }
    override suspend fun rememberGuidedMode(name: String) {
        preferencesFlow.value = prefs.copy(guidedModes = prefs.guidedModes + name)
    }
    override suspend fun completeIntro() { preferencesFlow.value = prefs.copy(hasSeenIntro = true) }
    override suspend fun updateGuides(enabled: Boolean) { preferencesFlow.value = prefs.copy(showGuides = enabled) }
    override suspend fun updateVolumeShortcuts(enabled: Boolean) { preferencesFlow.value = prefs.copy(volumeShortcuts = enabled) }
    override suspend fun updateHaptics(enabled: Boolean) { preferencesFlow.value = prefs.copy(hapticFeedback = enabled) }
    override suspend fun updateWifiOnlyDownload(wifiOnly: Boolean) {
        preferencesFlow.value = prefs.copy(wifiOnlyModelDownload = wifiOnly)
    }
}

internal class Camera(private val now: () -> Long) : FrameSource {
    var quality = IqaIssue.OK_VALID
    var captureWait = 0L
    override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
    override val dimPreview = MutableStateFlow(false)
    override val framingRevision = MutableStateFlow(0L)
    val torch get() = torchState.value == CameraLight.ON
    var failTorch = false
    var torchWait = 0L
    val torchCalls = mutableListOf<Boolean>()
    val delivered = mutableListOf<FrameBuffer>()
    val frames = MutableSharedFlow<FrameBuffer>()
    val rotation = MutableSharedFlow<RotationSample>()
    override fun finderRotation() = rotation
    override val hasRearCamera = true
    fun sample() = FrameBuffer(4, 4, ByteArray(48) { 101 }, now(), delivered.size.toLong() + 1)
        .also(delivered::add)
    override suspend fun captureBestFrame(policy: VisionGatePolicy): FrameBuffer {
        delay(captureWait)
        return sample()
    }
    override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = frames
    override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
    val qualityChecks = mutableListOf<Pair<Long, Boolean>>()
    override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean): IqaReport {
        qualityChecks += frame.frameSeq to strictGlare
        return IqaReport(quality == IqaIssue.OK_VALID, 30f, 120f, 0f, 0f, quality)
    }
    override suspend fun setTorch(enabled: Boolean): Boolean {
        torchCalls += enabled
        delay(torchWait)
        if (!hasFlashUnit || failTorch) return false
        torchState.value = if (enabled) CameraLight.ON else CameraLight.OFF
        return true
    }
    override fun turnOffTorch() {
        if (torch) {
            torchCalls += false
            torchState.value = CameraLight.OFF
        }
    }
    override fun release() = Unit
}

internal class Vision : VlmEngine {
    override var isLoaded = false
    override var isKvCacheClean = false
    override var lastGenerationTruncated = false
    var canLoad = true
    var reply = "Có một chiếc cốc."
    var delayMs = 0L
    var nonCooperative = false
    var failing = false
    var unloads = 0
    val full = mutableListOf<Pair<Long, String>>()
    val continued = mutableListOf<String>()
    override suspend fun load(descriptor: ModelDescriptor): Boolean {
        isLoaded = canLoad
        return canLoad
    }
    override suspend fun unload() {
        unloads++
        isLoaded = false
        markKvCacheDirty()
    }
    override fun markKvCacheDirty() { isKvCacheClean = false }
    override fun abortGeneration() = markKvCacheDirty()
    override fun generateStream(
        frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean,
        maxTokensOverride: Int?, enhanceMode: Int,
    ): Flow<String> {
        check(frame.isUsable && resetKvCache)
        full += frame.frameSeq to userPromptVi
        return generate()
    }
    override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?): Flow<String> {
        check(isKvCacheClean)
        continued += followUpQuestionVi
        return generate()
    }
    private fun generate() = flow {
        isKvCacheClean = false
        if (nonCooperative) withContext(NonCancellable) { delay(delayMs) } else delay(delayMs)
        currentCoroutineContext().ensureActive()
        if (failing) throw InferenceFailure(TaskFailureReason.VLM_UNAVAILABLE)
        isKvCacheClean = !lastGenerationTruncated
        emit(reply)
    }
}

internal class Detectors : SpecialistVisionEngine {
    val box = RectNorm(.34f, .1f, .66f, .6f)
    var signs = listOf(DetectionBox(0, "stop", .95f, box))
    var signGateOverride: SignDetectionResult? = null
    var objects = listOf(DetectionBox(0, "cup", .95f, box))
    var notes = listOf(NoteCandidate(box, 10_000L, .98f, mapOf(10_000L to .99f)))
    val requested = mutableListOf<ModelRole>()
    override suspend fun load(descriptor: ModelDescriptor) = true.also { requested.add(descriptor.modelId) }
    override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = signs
    override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
        signGateOverride ?: super.detectSignsWithGate(frame, descriptor, labels)
    var detectDelayMs = 0L
    override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>): List<DetectionBox> {
        delay(detectDelayMs)
        return objects
    }
    val tallied = mutableListOf<Long>()
    override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor): List<NoteCandidate> {
        delay(detectDelayMs)
        tallied += frame.frameSeq
        return notes
    }
    override fun unload(modelId: ModelRole) = Unit
    override fun unloadAll() = Unit
}

internal class VoicePort : SpeechEngine {
    override val hasMicrophone = true
    override var isTtsReady = true
    override val isSttReady = true
    val alerts = MutableSharedFlow<SpeechAudioAlert>(extraBufferCapacity = 4)
    override val audioAlerts get() = alerts
    val spoken = mutableListOf<String>()
    val rates = mutableListOf<Float>()
    var speakingMs = 0L
    var transcript = "cốc"
    var listeningMs = 100L
    var recognizeDelayMs = 0L
    val captureHangoverMs = mutableListOf<Int>()
    var releases = 0
    var stopCount = 0
    override suspend fun releaseCaches() { releases++ }
    override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
        if (shouldContinue()) { spoken.add(clauseVi); rates.add(speedScale) }
        if (speakingMs > 0) kotlinx.coroutines.delay(speakingMs)
        return shouldContinue()
    }
    override fun stopAudio() { stopCount++ }
    override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean): SttResult =
        transcribeUtterance(maxDurationMs, shouldContinue, 900) {}

    override suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
        hangoverMs: Int,
        onSpeechCaptured: () -> Unit,
    ): SttResult {
        captureHangoverMs += hangoverMs
        delay(listeningMs)
        if (!shouldContinue()) return SttResult(SttStatus.CANCELLED)
        onSpeechCaptured()
        if (recognizeDelayMs > 0L) delay(recognizeDelayMs)
        return if (shouldContinue()) SttResult(SttStatus.SUCCESS, transcript) else SttResult(SttStatus.CANCELLED)
    }
}
