package com.visionassistant.application.mode.finder

import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.application.workspace.session.WorkspaceSession
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.finder.VisualSonarGate
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.domain.vision.VlmEnhanceMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VisualSonarTest {
    @Test
    fun defaultVisualSonarTimingPolicyMatchesPhase1Lock() {
        val defaults = SessionTimingPolicy()
        assertEquals(550L, defaults.sonarStillHoldMs)
        assertEquals(3_000L, defaults.sonarNormalCooldownMs)
        assertEquals(5_000L, defaults.sonarThermalCooldownMs)
        assertEquals(8.0f, defaults.sonarNextAngleDeg, 0.01f)
        assertEquals(5_000L, defaults.sonarFallbackRescanMs)
        assertEquals(36, defaults.sonarMaxPredictTokens)
        assertEquals(5_000L, defaults.finderNotFoundReminderMs)
    }

    @Test
    fun visualSonarGateEnforcesStillHoldCooldownGyroPanAndNoGyroFallback() {
        val policy = SessionTimingPolicy(
            sonarStillHoldMs = 350L,
            sonarNormalCooldownMs = 3_000L,
            sonarThermalCooldownMs = 5_000L,
            sonarNextAngleDeg = 8.0f,
            sonarFallbackRescanMs = 5_000L,
        )

        // Device with active gyro: requires 350ms still before first scan, then 8 deg pan + 3.0s cooldown + 350ms still
        val gyroGate = VisualSonarGate(policy, startNowMs = 0L)
        assertTrue(gyroGate.observeGyro(RotationSample(100L, 0.05f), 100L).not())
        assertFalse(gyroGate.isReadyToScan(350L, isThrottling = false))
        assertTrue(gyroGate.observeGyro(RotationSample(450L, 0.05f), 450L).not())
        assertTrue(gyroGate.isReadyToScan(450L, isThrottling = false))

        gyroGate.beginScan(450L)
        gyroGate.onScanFinished(1_000L, requirePan = true)
        assertFalse(gyroGate.isReadyToScan(4_100L, isThrottling = false)) // 0 deg panned even after 3.0s cooldown

        // Rotate ~14 deg over 400ms (0.60 rad/s * 0.4s = 0.24 rad ~= 13.75 deg)
        gyroGate.observeGyro(RotationSample(2_000L, 0.60f), 2_000L)
        gyroGate.observeGyro(RotationSample(2_400L, 0.60f), 2_400L)
        // Too noisy during pan -> stillSinceMs reset; need 350ms stillness after stopping pan
        gyroGate.observeGyro(RotationSample(4_000L, 0.05f), 4_000L)
        assertFalse(gyroGate.isReadyToScan(4_200L, isThrottling = false))
        gyroGate.observeGyro(RotationSample(4_360L, 0.05f), 4_360L)
        assertTrue(gyroGate.isReadyToScan(4_360L, isThrottling = false))
        assertFalse("Thermal throttling extends cooldown to 5.0s", gyroGate.isReadyToScan(4_360L, isThrottling = true))

        // Device without gyro: falls back to sonarFallbackRescanMs = 5.0s
        val fallbackGate = VisualSonarGate(policy, startNowMs = 0L)
        assertFalse(fallbackGate.isReadyToScan(349L, isThrottling = false))
        assertTrue(fallbackGate.isReadyToScan(350L, isThrottling = false))
        fallbackGate.beginScan(350L)
        fallbackGate.onScanFinished(1_000L, requirePan = true)
        assertFalse(fallbackGate.isReadyToScan(5_900L, isThrottling = false))
        assertTrue(fallbackGate.isReadyToScan(6_000L, isThrottling = false))
    }

    @Test
    fun sessionManagerVisualSonarCapturesSpeaksAbortsOnMoveAndRespectsThermalSevere() = runTest {
        var nowMs = 0L
        var severe = false
        val rotationFeed = MutableSharedFlow<RotationSample>(extraBufferCapacity = 16)
        val signals = mutableListOf<HapticSignal>()
        val capturedFrames = mutableListOf<FrameBuffer>()
        val scanPrompts = mutableListOf<Pair<Int?, String>>()
        val scanResults = mutableListOf<Pair<String, Boolean>>()
        val spoken = mutableListOf<String>()
        var moveAbortEvents = 0
        var thermalStopEvents = 0
        var abortCalls = 0
        var replyText = "Ở giữa bàn có chùm chìa khóa."
        var vlmDelayMs = 0L

        val vlm = object : VlmEngine {
            override var isLoaded = false
            override var isKvCacheClean = false
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor): Boolean {
                isLoaded = true
                return true
            }
            override suspend fun unload() { isLoaded = false }
            override fun markKvCacheDirty() { isKvCacheClean = false }
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ) = flow {
                assertEquals(VlmEnhanceMode.ENHANCE_NONE, enhanceMode)
                scanPrompts += maxTokensOverride to userPromptVi
                if (vlmDelayMs > 0L) delay(vlmDelayMs)
                emit(replyText)
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() { abortCalls++ }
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
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                spoken += clauseVi
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }
        val frameSource = object : FrameSource {
            private var seq = 1L
            override val hasRearCamera = true
            override val torchState = MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) =
                FrameBuffer(4, 4, ByteArray(48) { 17 }, nowMs, seq++).also { capturedFrames += it }
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = flowOf()
            override fun finderRotation(): Flow<RotationSample> = rotationFeed
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }
        val modelStore = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "1", systemSafetyPromptVi = "S", bundles = emptyList())
            override suspend fun isBundleVerified(bundleId: BundleId) = true
            override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/tmp/m")
        }
        val timing = SessionTimingPolicy(
            sonarStillHoldMs = 100L,
            sonarPollMs = 50L,
            sonarNormalCooldownMs = 200L,
            sonarFallbackRescanMs = 200L,
            sonarMaxPredictTokens = 36,
            finderMotionSamples = 2,
            finderMotionConfirmMs = 100L,
        )
        val manager = WorkspaceSession(
            frameSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences(autoReadResult = true) }, timing),
            HapticFeedback { sig, _ -> signals += sig },
            timingPolicy = timing,
            monotonicClockMs = { nowMs },
            compute = StandardTestDispatcher(testScheduler),
            isThermalSevereProvider = { severe },
        )

        val job = manager.startVlmVisualSonar(
            scope = this,
            modelStore = modelStore,
            targetQueryVi = "chìa khóa",
            feedback = SonarFeedback(
                hapticsEnabled = true,
                onScanStarted = {},
                onScanResult = { text, isFirst -> scanResults += text to isFirst },
                onMovedTooFast = { moveAbortEvents++ },
                onIqaGuidance = {},
                onThermalStopped = { thermalStopEvents++ },
                onReframed = {},
            ),
            onFailure = {},
        )!!

        // Let VisualSonarRunner initialize gate anchor at nowMs = 0 before holding still past 100ms
        runCurrent()
        nowMs = 150L
        advanceTimeBy(200L)
        runCurrent()
        assertTrue(capturedFrames.single().isWiped)
        assertTrue(capturedFrames.single().rgbBytes.all { it == 0.toByte() })
        assertEquals(1, scanPrompts.size)
        assertEquals(36, scanPrompts.single().first)
        assertTrue(scanPrompts.single().second.contains("chìa khóa"))
        assertTrue(scanPrompts.single().second.contains("không khẳng định vật không tồn tại"))
        assertEquals(listOf("Ở giữa bàn có chùm chìa khóa." to true), scanResults)
        assertTrue(HapticSignal.CAPTURE_CONFIRM in signals)
        assertTrue(HapticSignal.RESULT_READY in signals)
        assertTrue(HapticSignal.THINKING_PULSE in signals)

        // Rapid hand move during second VLM scan cancels result (FR-FIND-14)
        vlmDelayMs = 400L
        replyText = "Kết quả sai do rung"
        nowMs = 600L
        advanceTimeBy(300L)
        runCurrent()
        nowMs = 620L
        rotationFeed.emit(RotationSample(620L, 4.0f))
        nowMs = 760L
        rotationFeed.emit(RotationSample(760L, 4.2f))
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(2, capturedFrames.size)
        assertTrue(capturedFrames.last().isWiped)
        assertTrue(capturedFrames.last().rgbBytes.all { it == 0.toByte() })
        assertEquals(1, moveAbortEvents)
        assertTrue(abortCalls >= 1)
        assertTrue(HapticSignal.WARNING_DOUBLE_PULSE in signals)
        assertEquals(1, scanResults.size)

        // Severe thermal stops visual sonar safely
        severe = true
        nowMs = 1_500L
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(1, thermalStopEvents)
        job.join()
    }

    @Test
    fun visualSonarBlankVlmReplyEmitsGuidanceAndRequiresPanWithoutInfiniteLoop() = runTest {
        var nowMs = 0L
        var scans = 0
        val signals = mutableListOf<HapticSignal>()
        val vlm = object : VlmEngine {
            override var isLoaded = false
            override var isKvCacheClean = false
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor): Boolean {
                isLoaded = true
                return true
            }
            override suspend fun unload() { isLoaded = false }
            override fun markKvCacheDirty() { isKvCacheClean = false }
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                scans++
                return flowOf("   \n  ")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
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
        val rotationFeed = MutableSharedFlow<RotationSample>(extraBufferCapacity = 16)
        val frameSource = object : FrameSource {
            private var seq = 1L
            override val hasRearCamera = true
            override val torchState = MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = FrameBuffer(4, 4, ByteArray(48), nowMs, seq++)
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = flowOf()
            override fun finderRotation(): Flow<RotationSample> = rotationFeed
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(true, 40f, 120f, 0.05f, 0.01f, IqaIssue.OK_VALID)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }
        val modelStore = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "1", systemSafetyPromptVi = "S", bundles = emptyList())
            override suspend fun isBundleVerified(bundleId: BundleId) = true
            override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/tmp/m")
        }
        val timing = SessionTimingPolicy(
            sonarStillHoldMs = 100L,
            sonarPollMs = 50L,
            sonarNormalCooldownMs = 200L,
            sonarFallbackRescanMs = 5_000L,
        )
        val manager = WorkspaceSession(
            frameSource, vlm, MemoryBudgetManager(vlm, specialist, speechEngine),
            SpeechController(speechEngine, { AppPreferences(autoReadResult = true) }, timing),
            HapticFeedback { sig, _ -> signals += sig },
            timingPolicy = timing,
            monotonicClockMs = { nowMs },
            compute = StandardTestDispatcher(testScheduler),
        )
        val job = manager.startVlmVisualSonar(
            scope = this,
            modelStore = modelStore,
            targetQueryVi = "chìa khóa",
            feedback = SonarFeedback(
                hapticsEnabled = true,
                onScanStarted = {},
                onScanResult = { _, _ -> },
                onMovedTooFast = {},
                onIqaGuidance = {},
                onThermalStopped = {},
                onReframed = {},
            ),
            onFailure = {},
        )!!
        runCurrent()
        nowMs = 150L
        advanceTimeBy(150L)
        runCurrent()
        assertEquals(1, scans)
        assertTrue(HapticSignal.WARNING_DOUBLE_PULSE in signals)

        // Cooldown (200ms) alone must NOT re-scan while gyro stays still without panning (requirePan = true).
        rotationFeed.emit(RotationSample(400L, 0.02f))
        nowMs = 700L
        rotationFeed.emit(RotationSample(700L, 0.02f))
        advanceTimeBy(400L)
        runCurrent()
        assertEquals("Blank reply must require pan instead of hot-looping after cooldown", 1, scans)

        job.cancel()
    }

    @Test
    fun lowDetailCaptureTriggersSingleRefocusRetryAndThreeFrameBlurRecovery() = runTest {
        var nowMs = 0L
        var captures = 0
        var refocusCalls = 0
        val vlm = object : VlmEngine {
            override var isLoaded = true
            override var isKvCacheClean = false
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) =
                flowOf("OK")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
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
            override val torchState = MutableStateFlow(CameraLight.OFF)
            override suspend fun captureBestFrame(policy: VisionGatePolicy): FrameBuffer {
                captures++
                return FrameBuffer(4, 4, ByteArray(48), nowMs, captures.toLong())
            }
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = flowOf()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(false, 1.0f, 120f, 0.0f, 0.0f, IqaIssue.LOW_DETAIL)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override suspend fun refocusCenter(): Boolean {
                refocusCalls++
                return true
            }
            override fun release() = Unit
        }
        val hints = mutableListOf<IqaIssue>()
        var terminal: IqaIssue? = null
        val job = launch {
            com.visionassistant.application.workspace.capture.captureWithAutoTorch(
                frameSource = frameSource,
                haptics = HapticFeedback { _, _ -> },
                timingPolicy = SessionTimingPolicy(),
                compute = StandardTestDispatcher(testScheduler),
                policy = VisionGatePolicy(),
                strict = false,
                vibrate = false,
                autoLight = true,
                isCurrentEpoch = { true },
                isBusy = { false },
                reject = { issue, term -> if (term) terminal = issue else hints += issue },
                accept = { true },
            )
        }
        advanceTimeBy(2_000L)
        runCurrent()
        job.join()
        assertEquals(1, refocusCalls)
        assertEquals(4, captures)
        assertEquals(IqaIssue.LOW_DETAIL, terminal)
        assertEquals(3, hints.size)
    }
}
