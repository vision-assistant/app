package com.visionassistant.application.mode.finder

import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.domain.finder.VisualSonarGate
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** In-F5 gyro-gated VLM Visual Sonar runner. */
internal class VlmVisualSonarRunner(
    private val frameSource: FrameSource,
    private val vlmEngine: VlmEngine,
    private val memoryBudget: MemoryBudgetManager,
    private val haptics: HapticFeedback,
    private val timingPolicy: SessionTimingPolicy,
    private val isThermalThrottling: () -> Boolean,
    private val isThermalSevere: () -> Boolean,
    private val monotonicClockMs: () -> Long,
    private val compute: CoroutineContext,
    private val isCurrent: () -> Boolean,
    private val article: StateFlow<Long?>,
    private val suppressThinkingPulse: () -> Boolean = { false },
) {
    suspend fun run(
        modelStore: ModelStore,
        targetQueryVi: String,
        promptTemplateVi: String,
        feedback: SonarFeedback,
        awaitIntro: suspend () -> Unit,
    ) {
        if (isThermalSevere()) return feedback.onThermalStopped()
        val catalog = modelStore.loadCatalog()
        val model = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
        if (model.artifactRootPath.isBlank()) throw InferenceFailure(TaskFailureReason.MODEL_NOT_INSTALLED)
        val config = VlmGenerationConfig(maxPredictTokens = timingPolicy.sonarMaxPredictTokens)
        withContext(compute) { memoryBudget.prepareForVlm() }
        if (!vlmEngine.load(model, config)) throw InferenceFailure(TaskFailureReason.VLM_UNAVAILABLE)
        awaitIntro()
        if (!isCurrent()) return
        ScanLoop(
            feedback, catalog.systemSafetyPromptVi, promptTemplateVi.replace("{target}", targetQueryVi),
            config.maxPredictTokens,
        ).run()
    }

    private data class Token(val framing: Long?, val guide: Long)

    private inner class ScanLoop(
        private val feedback: SonarFeedback,
        private val systemPrompt: String,
        private val userPrompt: String,
        private val maxTokens: Int,
    ) {
        private val quality = VisionGatePolicy()
        private val gate = VisualSonarGate(timingPolicy, monotonicClockMs())
        private val pollMs = timingPolicy.sonarPollMs.coerceAtLeast(MIN_SONAR_POLL_MS)
        private var firstResult = true
        private var generating = false

        private var listeningRevision = 0L

        private fun current(token: Token) = isCurrent() && article.value == null &&
            token.guide == listeningRevision && token.framing == frameSource.framingRevision?.value

        suspend fun run() = coroutineScope {
            val guidance = launch(start = CoroutineStart.UNDISPATCHED) {
                article.collect { owner ->
                    if (owner != null && isCurrent()) {
                        listeningRevision++
                        if (generating) vlmEngine.abortGeneration()
                        gate.onScanFinished(monotonicClockMs(), requirePan = false)
                    }
                }
            }
            val framing = frameSource.framingRevision?.let { changes ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    changes.drop(1).collect {
                        if (!isCurrent() || article.value != null) return@collect
                        if (generating) vlmEngine.abortGeneration()
                        gate.onScanFinished(monotonicClockMs(), requirePan = false)
                        feedback.onReframed()
                    }
                }
            }
            val motion = launch(start = CoroutineStart.UNDISPATCHED) {
                frameSource.finderRotation().collect { sample ->
                    if (isCurrent() && article.value == null && gate.observeGyro(sample, monotonicClockMs())) vlmEngine.abortGeneration()
                }
            }
            try {
                while (isCurrent()) {
                    if (isThermalSevere()) {
                        feedback.onThermalStopped()
                        break
                    }
                    if (article.value != null) {
                        delay(pollMs)
                        continue
                    }
                    val revision = Token(frameSource.framingRevision?.value, listeningRevision)
                    val frame = captureWhenSteady()
                    if (frame == null) {
                        if (!isCurrent()) break
                        delay(pollMs)
                        continue
                    }
                    try {
                        currentCoroutineContext().ensureActive()
                        if (current(revision)) scan(frame, revision)
                    } finally {
                        frame.closeZeroFill()
                    }
                }
            } finally {
                guidance.cancel()
                framing?.cancel()
                motion.cancel()
            }
        }

        private suspend fun captureWhenSteady(): FrameBuffer? {
            val now = monotonicClockMs()
            if (!gate.isReadyToScan(now, isThermalThrottling())) return null
            if (!gate.hasRecentGyro(now)) {
                val posture = withContext(compute) { frameSource.samplePosture(quality) }
                if (!posture.isSteady || !isCurrent()) return null
            }
            return frameSource.captureWithGate(quality, strictGlare = false)
        }

        private suspend fun scan(frame: FrameBuffer, revision: Token) {
            val report = withContext(compute) { frameSource.evaluateQuality(frame, quality, false) }
            if (!current(revision)) return
            if (!report.passed) {
                feedback.onIqaGuidance(report.guidanceReason)
                gate.onScanFinished(monotonicClockMs(), requirePan = false)
                return
            }
            gate.beginScan(monotonicClockMs())
            pulse(HapticSignal.CAPTURE_CONFIRM)
            feedback.onScanStarted()
            val answer = try {
                generating = true
                generate(frame)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!current(revision)) return
                throw failure
            } finally {
                generating = false
            }
            currentCoroutineContext().ensureActive()
            if (!current(revision)) return
            if (gate.movedDuringScan) {
                vlmEngine.abortGeneration()
                pulse(HapticSignal.WARNING_DOUBLE_PULSE)
                feedback.onMovedTooFast()
                gate.onScanFinished(monotonicClockMs(), requirePan = false)
                return
            }
            if (answer.isBlank()) {
                pulse(HapticSignal.WARNING_DOUBLE_PULSE)
                feedback.onEmptyScan()
            } else {
                pulse(HapticSignal.RESULT_READY)
                feedback.onScanResult(answer, firstResult)
                if (!current(revision)) return
                firstResult = false
                if (isCurrent() && !suppressThinkingPulse()) pulse(HapticSignal.THINKING_PULSE)
            }
            gate.onScanFinished(monotonicClockMs(), requirePan = true)
        }

        private suspend fun generate(frame: FrameBuffer): String {
            val text = StringBuilder()
            vlmEngine.generateStream(
                frame = frame,
                systemPromptVi = systemPrompt,
                userPromptVi = userPrompt,
                resetKvCache = true,
                maxTokensOverride = maxTokens,
            ).collect { chunk ->
                currentCoroutineContext().ensureActive()
                if (isCurrent() && !gate.movedDuringScan) text.append(chunk)
            }
            return text.toString().trim()
        }

        private fun pulse(signal: HapticSignal) = haptics.emit(signal, feedback.hapticsEnabled)
    }

    private companion object {
        const val MIN_SONAR_POLL_MS = 10L
    }
}

internal class SonarFeedback(
    val hapticsEnabled: Boolean,
    val onScanStarted: () -> Unit,
    val onScanResult: suspend (String, Boolean) -> Unit,
    val onMovedTooFast: () -> Unit,
    val onIqaGuidance: (IqaIssue) -> Unit,
    val onThermalStopped: () -> Unit,
    val onReframed: () -> Unit,
    val onEmptyScan: () -> Unit = {},
)
