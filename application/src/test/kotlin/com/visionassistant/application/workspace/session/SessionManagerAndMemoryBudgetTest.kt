package com.visionassistant.application.workspace.session

import com.visionassistant.application.mode.finder.FinderFeedback
import com.visionassistant.application.mode.finder.ObjectTracker
import com.visionassistant.application.mode.vqa.VqaSession
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.TrackingHint
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionManagerAndMemoryBudgetTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onDemandMemorySwapsBetweenVlmAndSpecialistsAndBackgroundPreservesVqaAnchor() = runTest {
        val vault = FrameBufferVault()
        var vlmLoaded = true
        var specUnloaded = 0

        val vlm = object : VlmEngine {
            override val isLoaded get() = vlmLoaded
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true.also { vlmLoaded = true }
            override suspend fun unload() { vlmLoaded = false }
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Ok")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) { specUnloaded++ }
            override fun unloadAll() { specUnloaded++ }
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }

        val budget = MemoryBudgetManager(vlm, specialist, speechEngine)
        budget.prepareForVlm()
        assertEquals(1, specUnloaded)
        budget.prepareForSpecialist()
        assertFalse(vlmLoaded)

        // Dark IQA triggers torch retry, busy rejects concurrent shot, background keeps VQA anchor
        val torchEvents = mutableListOf<Boolean>()
        var captureCalls = 0
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy): FrameBuffer? {
                captureCalls++
                return FrameBuffer(4, 4, ByteArray(48), 10L, captureCalls.toLong())
            }
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                if (frame.frameSeq == 1L) IqaReport(false, 25f, 10f, 0.9f, 0f, IqaIssue.TOO_DARK_ENABLE_TORCH)
                else IqaReport(true, 30f, 120f, 0f, 0f, IqaIssue.OK_VALID)
            override fun turnOffTorch() {
                torchEvents.add(false)
                torchState.value = CameraLight.OFF
            }
            override suspend fun setTorch(enabled: Boolean): Boolean {
                torchState.value = if (enabled) CameraLight.ON else CameraLight.OFF
                torchEvents.add(enabled)
                return true
            }
            override fun release() = Unit
        }

        val session = WorkspaceSession(
            frameSource, vlm, budget,
            SpeechController(speechEngine, { AppPreferences() }),
            HapticFeedback { _, _ -> },
        )
        val slowTask = object : VisionTask(FeatureMode.SCENE, usesVlmPrimary = true) {
            override fun executeSingleShot(frame: FrameBuffer) = flow {
                delay(400L)
                emit(TaskOutput(streamText = "Phòng khách.", isFinal = true))
            }
        }

        var failureSecond: TaskFailureReason? = null
        val job1 = session.runSingleShot(this, slowTask, false, onPartialUpdate = {}, onIqaRejected = { _, _ -> }, onFailure = {})
        assertNotNull(job1)
        advanceTimeBy(350L)
        runCurrent()
        assertTrue(captureCalls >= 2)
        assertTrue(true in torchEvents)

        session.runSingleShot(this, slowTask, false, onPartialUpdate = {}, onIqaRejected = { _, _ -> }, onFailure = { failureSecond = it })
        assertEquals(TaskFailureReason.BUSY_REJECTED, failureSecond)
        job1?.cancel()
        runCurrent()

        // Preserve VQA anchor on background
        vault.replace(FrameBuffer(4, 4, ByteArray(48), 100L, 9L))
        val vqa = VqaSession(vlm, FakeStore(), vault, PromptCatalog("S", "O", "P", "Q", "A", "F"))
        session.onAppBackgroundedPreserveVqa(vqa)
        budget.onLowMemoryTrim()
        assertNotNull(vault.currentAnchorFrame)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun optApp3_prepareForModeSwitchFreesHeavyEnginesWithoutLeavingRecoveringOrNonIdle() = runTest {
        var vlmLoaded = true
        var specUnloaded = 0
        val vlm = object : VlmEngine {
            override val isLoaded get() = vlmLoaded
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true.also { vlmLoaded = true }
            override suspend fun unload() { vlmLoaded = false }
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Ok")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) { specUnloaded++ }
            override fun unloadAll() { specUnloaded++ }
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 30f, 120f, 0f, 0f, IqaIssue.OK_VALID)
            override fun turnOffTorch() = Unit
            override suspend fun setTorch(enabled: Boolean) = true
            override fun release() = Unit
        }

        val session = WorkspaceSession(
            frameSource,
            vlm,
            MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences() }),
            HapticFeedback { _, _ -> },
        )

        // Switching to specialist mode on low RAM must unload VLM cleanly without setting recovering=true or leaving IDLE_GUIDE.
        session.prepareForModeSwitch(this, FeatureMode.CURRENCY)
        assertFalse(session.recovering)
        assertEquals(com.visionassistant.domain.task.SessionState.IDLE_GUIDE, session.lifecycleState.value)
        runCurrent()
        assertFalse(vlmLoaded)
        assertFalse(session.recovering)
        assertEquals(com.visionassistant.domain.task.SessionState.IDLE_GUIDE, session.lifecycleState.value)

        // Immediate task launch after mode switch must succeed (never rejected with TaskFailureReason.RECOVERING).
        val failures = mutableListOf<TaskFailureReason>()
        val results = mutableListOf<String>()
        val quickTask = object : VisionTask(FeatureMode.CURRENCY, usesVlmPrimary = false) {
            override fun executeSingleShot(frame: FrameBuffer) = flowOf(TaskOutput(streamText = "Hai trăm nghìn đồng.", isFinal = true))
        }
        val job = session.runSingleShot(
            this,
            quickTask,
            false,
            onPartialUpdate = { results += it.streamText },
            onIqaRejected = { _, _ -> },
            onFailure = { failures += it },
        )
        assertNotNull(job)
        runCurrent()
        assertTrue(failures.isEmpty())
        assertEquals(listOf("Hai trăm nghìn đồng."), results)
        assertEquals(com.visionassistant.domain.task.SessionState.IDLE_GUIDE, session.lifecycleState.value)

        // Switching back to VLM mode unloads specialists while preserving IDLE_GUIDE & non-recovering state.
        session.prepareForModeSwitch(this, FeatureMode.SCENE)
        assertFalse(session.recovering)
        runCurrent()
        assertEquals(1, specUnloaded)
        assertFalse(session.recovering)
        assertEquals(com.visionassistant.domain.task.SessionState.IDLE_GUIDE, session.lifecycleState.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun torchIsAlwaysTurnedOffWhenCancelledMidEnableOrExternallyCancelled() = runTest {
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Ok")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val torchGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var torchOn = false
        var turnOffCalls = 0
        val torchStateFlow = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = torchStateFlow
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(false, 30f, 10f, 0.9f, 0f, IqaIssue.TOO_DARK_ENABLE_TORCH)
            override suspend fun setTorch(enabled: Boolean): Boolean {
                if (enabled) {
                    torchGate.await()
                    torchOn = true
                    torchStateFlow.value = CameraLight.ON
                }
                return enabled
            }
            override fun turnOffTorch() {
                turnOffCalls++
                torchOn = false
                torchStateFlow.value = CameraLight.OFF
            }
            override fun release() = Unit
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = WorkspaceSession(
            frameSource,
            vlm,
            MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences() }),
            HapticFeedback { _, _ -> },
            compute = dispatcher,
        )
        val task = object : VisionTask(FeatureMode.SCENE, usesVlmPrimary = true) {
            override fun executeSingleShot(frame: FrameBuffer) = flowOf(TaskOutput(streamText = "Ok", isFinal = true))
        }

        // Case 1: cancelAndBumpEpoch runs while setTorch(true) is suspending; setTorch later finishes turning torch on.
        session.runSingleShot(
            this, task, hapticsEnabled = false, autoLight = true,
            onPartialUpdate = {}, onIqaRejected = { _, _ -> }, onFailure = {},
        )
        runCurrent()
        val offBeforeFinish = turnOffCalls
        session.cancelAndBumpEpoch()
        torchGate.complete(Unit)
        runCurrent()
        assertFalse("Torch must be turned off after cancelAndBumpEpoch race", torchOn)
        assertTrue("finally block must turnOffTorch again after delayed setTorch(true)", turnOffCalls > offBeforeFinish)

        // Case 2: Job cancelled directly during torchSettleMs (key still == currentEpoch) must turn off torch.
        val settleTorchGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val settleSource = object : FrameSource by frameSource {
            override suspend fun setTorch(enabled: Boolean): Boolean {
                torchOn = enabled
                return settleTorchGate.await()
            }
        }
        val session2 = WorkspaceSession(
            settleSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences() }), HapticFeedback { _, _ -> }, compute = dispatcher,
        )
        val job2 = session2.runSingleShot(
            this, task, hapticsEnabled = false, autoLight = true,
            onPartialUpdate = {}, onIqaRejected = { _, _ -> }, onFailure = {},
        )!!
        settleTorchGate.complete(true)
        runCurrent()
        assertTrue(torchOn)
        job2.cancel()
        runCurrent()
        assertFalse("External job cancellation must turn off torch", torchOn)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun audio3_sessionManagerSuppressesResultReadyEarconWhileStreamedTtsIsSpeaking() = runTest {
        val pcmGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Ok")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean =
                pcmGate.await()
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }
        val signals = mutableListOf<com.visionassistant.domain.speech.HapticSignal>()
        val speechCtrl = SpeechController(speechEngine, { AppPreferences(autoReadResult = true) })
        val session = WorkspaceSession(
            frameSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            speechCtrl, HapticFeedback { sig, _ -> signals += sig }, compute = StandardTestDispatcher(testScheduler),
        )
        val task = object : VisionTask(FeatureMode.SCENE, usesVlmPrimary = true) {
            override fun executeSingleShot(frame: FrameBuffer) = flowOf(
                TaskOutput(streamText = "Trước mặt có bàn.", latestClauseForTts = "Trước mặt có bàn.", isFinal = false),
                TaskOutput(streamText = "Trước mặt có bàn.", isFinal = true),
            )
        }
        session.runSingleShot(
            scope = this,
            task = task,
            hapticsEnabled = true,
            onPartialUpdate = { out ->
                out.latestClauseForTts?.let { speechCtrl.speakSingle(this, it) }
            },
            onIqaRejected = { _, _ -> },
            onFailure = {},
        )
        runCurrent()
        assertTrue(speechCtrl.isSpeaking.value)
        assertFalse("Must not play RESULT_READY earcon over active TTS playback", com.visionassistant.domain.speech.HapticSignal.RESULT_READY in signals)
        pcmGate.complete(true)
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun audioHapticSync1_suppressesThinkingPulseDuringSpeechAndCancelsOnFirstStreamChunk() = runTest {
        val pcmGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Ok")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean =
                pcmGate.await()
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }
        val signals = mutableListOf<com.visionassistant.domain.speech.HapticSignal>()
        val speechCtrl = SpeechController(speechEngine, { AppPreferences(autoReadResult = true) })
        val session = WorkspaceSession(
            frameSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            speechCtrl, HapticFeedback { sig, _ -> signals += sig },
            timingPolicy = com.visionassistant.domain.task.timing.SessionTimingPolicy(thinkingDelayMs = 200L, thinkingPeriodMs = 200L),
            compute = StandardTestDispatcher(testScheduler),
        )
        val streamStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finishGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val task = object : VisionTask(FeatureMode.SCENE, usesVlmPrimary = true) {
            override fun executeSingleShot(frame: FrameBuffer) = flow {
                streamStarted.await()
                emit(TaskOutput(streamText = "Có bàn.", latestClauseForTts = "Có bàn.", isFinal = false))
                finishGate.await()
                emit(TaskOutput(streamText = "Có bàn.", isFinal = true))
            }
        }
        session.runSingleShot(
            scope = this,
            task = task,
            hapticsEnabled = true,
            onPartialUpdate = {},
            onIqaRejected = { _, _ -> },
            onFailure = {},
        )
        runCurrent()
        // Speak during inference (after WorkspaceSession.start() clears prior audio): pulse must skip while speaking.
        speechCtrl.speakSingle(this, "Đang đọc mẫu.")
        runCurrent()
        assertTrue(speechCtrl.isSpeaking.value)
        advanceTimeBy(700L)
        runCurrent()
        assertFalse("Must not emit THINKING_PULSE while TTS is active", com.visionassistant.domain.speech.HapticSignal.THINKING_PULSE in signals)

        // End initial speech, allow stream chunk to arrive -> pulse is cancelled before emitting
        pcmGate.complete(true)
        runCurrent()
        streamStarted.complete(Unit)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()
        assertFalse("Must cancel THINKING_PULSE after first stream chunk", com.visionassistant.domain.speech.HapticSignal.THINKING_PULSE in signals)

        finishGate.complete(Unit)
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun rapidModeSwitchAndCaptureCancelsAndJoinsStaleSwitchBeforeVlmWork() = runTest {
        var vlmLoaded = false
        val unloadStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowUnloadFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val vlm = object : VlmEngine {
            override val isLoaded get() = vlmLoaded
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor): Boolean {
                vlmLoaded = true
                events += "vlm:load"
                return true
            }
            override suspend fun unload() {
                events += "vlm:unload_start"
                unloadStarted.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    allowUnloadFinish.await()
                }
                vlmLoaded = false
                events += "vlm:unload_done"
            }
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("Cảnh đẹp.")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("Ok")
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }

        val session = WorkspaceSession(
            frameSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences(autoReadResult = true) }),
            HapticFeedback { _, _ -> },
            compute = StandardTestDispatcher(testScheduler),
        )
        // Switching to specialist mode begins unloading VLM; rapid switch back + immediate capture must cancel/join
        // the stale unload BEFORE VLM loads so late unload never clobbers vlmLoaded.
        vlmLoaded = true
        var completed = false
        try {
            session.prepareForModeSwitch(this, FeatureMode.CURRENCY)
            runCurrent()
            assertTrue(unloadStarted.isCompleted)

            // Rapidly switch back to VLM mode & immediately shoot
            session.prepareForModeSwitch(this, FeatureMode.SCENE)
            val sceneTask = object : VisionTask(FeatureMode.SCENE, usesVlmPrimary = true) {
                override fun executeSingleShot(frame: FrameBuffer) = flow {
                    vlm.load(ModelDescriptor(ModelRole.VISION_LANGUAGE, artifactRootPath = "/tmp/vlm"))
                    emit(TaskOutput(streamText = "Cảnh đẹp.", isFinal = true))
                }
            }
            session.runSingleShot(
                scope = this,
                task = sceneTask,
                hapticsEnabled = false,
                onPartialUpdate = {},
                onIqaRejected = { _, _ -> },
                onFailure = {},
                onCompleted = { _, _ -> completed = true; false },
            )
            runCurrent()
            assertFalse("Capture must wait for stale modeSwitchCleanup to finish before running VLM work", completed)
        } finally {
            allowUnloadFinish.complete(Unit)
        }
        runCurrent()
        assertTrue(completed)
        assertTrue("Late CURRENCY modeSwitch unload must not clobber VLM loaded by subsequent SCENE capture", vlmLoaded)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun memWarmVlm1_keepsVlmWarmForSpecialistWhenFlagshipHasRamButEvictsWhenConstrainedOrTrimmed() = runTest {
        var vlmLoaded = true
        var unloadCount = 0
        var specUnloadAllCount = 0
        var lowMemoryOrLowRam = false

        val vlm = object : VlmEngine {
            override val isLoaded get() = vlmLoaded
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true.also { vlmLoaded = true }
            override suspend fun unload() {
                vlmLoaded = false
                unloadCount++
            }
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = emptyFlow<String>()
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = emptyFlow<String>()
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() { specUnloadAllCount++ }
        }
        val speech = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }

        val budget = MemoryBudgetManager(
            vlmEngine = vlm,
            specialistEngine = specialist,
            speechEngine = speech,
            shouldEvictVlmForSpecialist = { lowMemoryOrLowRam },
        )

        budget.prepareForSpecialist()
        assertTrue(vlmLoaded)
        assertEquals(0, unloadCount)

        lowMemoryOrLowRam = true
        budget.prepareForSpecialist()
        assertFalse(vlmLoaded)
        assertEquals(1, unloadCount)

        vlmLoaded = true
        lowMemoryOrLowRam = false
        budget.onLowMemoryTrim()
        assertFalse(vlmLoaded)
        assertEquals(2, unloadCount)
        assertEquals(1, specUnloadAllCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun continuousFinderEmitsWarningDoublePulseOnMoveSlowerAndNotFoundReminderAfterCooldown() = runTest {
        val frames = kotlinx.coroutines.flow.MutableSharedFlow<FrameBuffer>(extraBufferCapacity = 16)
        val rotations = kotlinx.coroutines.flow.MutableSharedFlow<RotationSample>(extraBufferCapacity = 16)
        var currentNowMs = 0L
        var detections: List<DetectionBox> = emptyList()
        val signals = mutableListOf<HapticSignal>()
        var moveSlowerCount = 0
        var reminderCount = 0

        val vlm = object : VlmEngine {
            override val isLoaded = false
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = emptyFlow<String>()
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = emptyFlow<String>()
            override fun abortGeneration() = Unit
        }
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = detections
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), currentNowMs, 1L)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = frames
            override fun finderRotation(): Flow<RotationSample> = rotations
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }
        val timing = SessionTimingPolicy(
            finderMotionSamples = 2,
            finderMotionConfirmMs = 100L,
            finderNotFoundReminderMs = 5_000L,
        )
        val tracker = ObjectTracker(specialist, FakeStore("/tmp/yoloe-11s"), listOf(CocoEntry(41, "cup", "cốc", listOf("cốc"))), timing)
        val match = TargetLexiconMatch(41, "cốc", "cup", "cốc")
        val session = WorkspaceSession(
            frameSource,
            vlm,
            MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences(autoReadResult = true) }),
            HapticFeedback { sig, _ -> signals += sig },
            timingPolicy = timing,
            monotonicClockMs = { currentNowMs },
            compute = StandardTestDispatcher(testScheduler),
        )

        var seq = 1L
        suspend fun emitFrame(atMs: Long) {
            currentNowMs = atMs
            frames.emit(FrameBuffer(4, 4, ByteArray(48), atMs, seq++))
            runCurrent()
        }

        val job = session.startContinuousFinder(
            scope = backgroundScope,
            tracker = tracker,
            match = match,
            feedback = FinderFeedback(
                hapticsEnabled = true,
                onGuidanceUpdate = {},
                onRotation = { hint -> if (hint == TrackingHint.MOVE_SLOWER) moveSlowerCount++ },
                onObservationExpired = {},
                onVisibility = {},
                onNotFoundReminder = { reminderCount++ },
                onReframed = {},
            ),
            onFailure = {},
        )!!
        runCurrent()

        // 1. Continuous NOT_FOUND for < 5000ms starts baseline without firing reminder; crossing >= 5000ms fires once.
        emitFrame(100L)
        emitFrame(4_500L)
        assertEquals(0, reminderCount)
        emitFrame(5_100L)
        assertEquals(1, reminderCount)

        // 2. Detecting the target clears NOT_FOUND timer cleanly.
        detections = listOf(DetectionBox(41, "cup", 0.90f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f)))
        emitFrame(6_000L)
        detections = emptyList()
        emitFrame(7_000L)
        emitFrame(10_500L)
        assertEquals(1, reminderCount)

        // 3. Sustained fast panning triggers MOVE_SLOWER + WARNING_DOUBLE_PULSE.
        currentNowMs = 11_000L
        rotations.emit(RotationSample(11_000L, 4.0f))
        currentNowMs = 11_150L
        rotations.emit(RotationSample(11_150L, 4.2f))
        runCurrent()
        assertTrue(moveSlowerCount >= 1)
        assertTrue(HapticSignal.WARNING_DOUBLE_PULSE in signals)

        session.cancelAndBumpEpoch()
        job.cancel()
        runCurrent()
    }

    private class FakeStore(private val rootPath: String = "") : ModelStore {
        override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
        override suspend fun isBundleVerified(bundleId: BundleId) = true
        override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = rootPath)
    }
}
