package com.visionassistant.application.workspace.capture

import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun captureWithAutoTorch(
    frameSource: FrameSource,
    haptics: HapticFeedback,
    timingPolicy: SessionTimingPolicy,
    compute: CoroutineContext,
    policy: VisionGatePolicy,
    strict: Boolean,
    vibrate: Boolean,
    autoLight: Boolean,
    isCurrentEpoch: () -> Boolean,
    isBusy: () -> Boolean,
    reject: (IqaIssue, Boolean) -> Unit,
    accept: suspend (FrameBuffer) -> Boolean,
) {
    var lit = false
    var refocusedForBlur = false
    var consecutiveBlurAttempts = 0
    var frame: FrameBuffer? = null
    var transferred = false
    try {
        do {
            val sample = frameSource.captureWithGate(policy, strict)
                ?: throw InferenceFailure(TaskFailureReason.CAMERA_UNAVAILABLE)
            frame = sample
            currentCoroutineContext().ensureActive()
            if (!isCurrentEpoch()) return
            val report = withContext(compute) { frameSource.evaluateQuality(sample, policy, strict) }
            if (!isCurrentEpoch()) return
            if (report.passed) {
                consecutiveBlurAttempts = 0
                if (lit) {
                    frameSource.turnOffTorch()
                }
                lit = false
                haptics.emit(HapticSignal.CAPTURE_CONFIRM, vibrate)
                transferred = accept(sample)
                return
            }
            if (report.guidanceReason != IqaIssue.LOW_DETAIL) {
                consecutiveBlurAttempts = 0
            }
            val refusal = when {
                report.guidanceReason == IqaIssue.LOW_DETAIL -> when {
                    !refocusedForBlur && frameSource.refocusCenter() -> {
                        refocusedForBlur = true
                        consecutiveBlurAttempts = 1
                        null
                    }
                    refocusedForBlur && consecutiveBlurAttempts < 3 -> {
                        consecutiveBlurAttempts++
                        null
                    }
                    else -> IqaIssue.LOW_DETAIL
                }
                report.guidanceReason != IqaIssue.TOO_DARK_ENABLE_TORCH -> report.guidanceReason
                lit || frameSource.torchState.value == CameraLight.ON -> IqaIssue.TOO_DARK_AFTER_LIGHT
                !frameSource.hasFlashUnit -> IqaIssue.TOO_DARK_NO_TORCH
                !autoLight -> IqaIssue.TOO_DARK_ENABLE_TORCH
                frameSource.setTorch(true) -> {
                    lit = true
                    null
                }
                else -> IqaIssue.LIGHT_FAILED
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrentEpoch()) return
            if (refusal != null) {
                haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, vibrate)
                reject(refusal, true)
                return
            }
            reject(report.guidanceReason, false)
            sample.closeZeroFill()
            val settleMs = if (report.guidanceReason == IqaIssue.LOW_DETAIL) {
                policy.afSettleTimeoutMs.coerceIn(50L, 250L)
            } else {
                timingPolicy.torchSettleMs
            }
            delay(settleMs)
        } while (isCurrentEpoch())
    } finally {
        if (lit && (isCurrentEpoch() || !isBusy())) frameSource.turnOffTorch()
        if (!transferred) frame?.closeZeroFill()
    }
}

private fun CoroutineScope.launchThinkingPulse(
    timingPolicy: SessionTimingPolicy,
    speechController: SpeechController,
    haptics: HapticFeedback,
    vibrate: Boolean,
    isCurrentEpoch: () -> Boolean,
    isFinished: () -> Boolean,
): Job = launch {
    delay(timingPolicy.thinkingDelayMs)
    while (isCurrentEpoch() && !isFinished()) {
        if (!speechController.isSpeaking.value && !speechController.shouldYieldToTalkBack()) {
            haptics.emit(HapticSignal.THINKING_PULSE, vibrate)
        }
        delay(timingPolicy.thinkingPeriodMs)
    }
}

internal suspend fun collectSessionResult(
    output: Flow<TaskOutput>,
    timingPolicy: SessionTimingPolicy,
    speechController: SpeechController,
    haptics: HapticFeedback,
    vibrate: Boolean,
    isCurrentEpoch: () -> Boolean,
    onFinalPhase: () -> Unit,
    publish: (TaskOutput) -> Unit,
) = coroutineScope {
    var finished = false
    var pulse = launchThinkingPulse(timingPolicy, speechController, haptics, vibrate, isCurrentEpoch) { finished }
    try {
        output.collect { item ->
            currentCoroutineContext().ensureActive()
            if (!isCurrentEpoch() || finished) return@collect
            if (item.isWaitingForSecondaryVlm) {
                pulse.cancel()
                if (!speechController.isSpeaking.value && !speechController.shouldYieldToTalkBack()) {
                    haptics.emit(HapticSignal.THINKING_PULSE, vibrate)
                }
                pulse = launchThinkingPulse(timingPolicy, speechController, haptics, vibrate, isCurrentEpoch) { finished }
            } else if (!item.latestClauseForTts.isNullOrBlank() || item.streamText.isNotBlank()) {
                pulse.cancel()
            }
            if (item.isFinal) {
                finished = true
                onFinalPhase()
                val valid = !item.isOfflineModelMissing && item.failureReason == null
                if (!valid) {
                    haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, vibrate)
                } else if (!speechController.isSpeaking.value) {
                    haptics.emit(HapticSignal.RESULT_READY, vibrate)
                    if (vibrate) haptics.awaitAudioIdle(320L)
                }
            }
            // Presentation dispatches speech separately. Stopping TTS never cancels this producer.
            publish(item)
        }
        if (!finished && isCurrentEpoch()) throw InferenceFailure(TaskFailureReason.NO_OUTPUT)
    } finally {
        pulse.cancel()
    }
}
