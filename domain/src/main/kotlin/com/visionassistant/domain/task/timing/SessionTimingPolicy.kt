package com.visionassistant.domain.task.timing

import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.VisionGatePolicy

data class SessionTimingPolicy(
    val torchSettleMs: Long = 320L,
    val torchConfirmTimeoutMs: Long = 2_000L,
    val cameraStartDeadlineMs: Long = 5_000L,
    val thinkingDelayMs: Long = 1_200L,
    val thinkingPeriodMs: Long = 1_500L,
    val thermalFinderIntervalMs: Long = 1_500L,
    // sonarStillHoldMs = 550 ms (> AF 450 ms) at <= 0.25 rad/s (≈ 14°/s); 8° pan ≈ 12–15% of ~65° horizontal FOV.
    val sonarStillHoldMs: Long = 550L,
    val sonarStillMaxRadSec: Float = 0.25f,
    val sonarNormalCooldownMs: Long = 3_000L,
    val sonarThermalCooldownMs: Long = 5_000L,
    val sonarNextAngleDeg: Float = 8.0f,
    val sonarFallbackRescanMs: Long = 5_000L,
    val sonarMaxPredictTokens: Int = 36,
    val sonarPollMs: Long = 100L,
    val voiceInputLimitMs: Long = 10_000L,
    val singleShotHardTimeoutMs: Long = 16_000L,
    // Qwen3-VL-4B NPU cold-load (~6–8 s) + <= 220 ms/token decode envelope before deadline abort.
    val generationStartAllowanceMs: Long = 8_000L,
    val generationPerTokenAllowanceMs: Long = 220L,
    // Hysteresis pair around 1.75 rad/s (≈ 100°/s) to 1.225 rad/s prevents handheld shake/settle chatter.
    val finderMotionHigh: Float = VisionGatePolicy().maxGyroRmsRadSec,
    val finderMotionLow: Float = finderMotionHigh * .70f,
    val finderMotionSamples: Int = 2,
    // 160 ms debounce (~5–8 IMU samples at 50 Hz); gaps beyond 420 ms fall back to frame-level checks.
    val finderMotionConfirmMs: Long = 160L,
    val finderMotionFreshMs: Long = 420L,
    val finderIntervalMs: Long = 1_000L,
    val finderHzMin: Float = 0.2f,
    val finderHzMax: Float = 5.0f,
    val finderFrameTtlMs: Long = 1_800L,
    val finderNotFoundReminderMs: Long = 5_000L,
    val finderEmaAlpha: Float = 0.35f,
    val finderLeftBoundaryNorm: Float = 1f / 3f,
    val finderRightBoundaryNorm: Float = 2f / 3f,
    // 0.055 normalized horizontal deadband prevents left/center/right zone flickering on hand micro-tremor.
    val finderZoneHysteresisNorm: Float = 0.055f,
    val finderConfirmConsecutiveHits: Int = 2,
    val finderTargetSwitchJumpNorm: Float = 0.28f,
    val objectTrackerWindowSize: Int = 3,
    val objectTrackerMinHits: Int = 2,
    val objectTrackerKeepScoreFactor: Float = 0.75f,
    val vqaMaxRetainedTurnsBeforeCompact: Int = 8,
    val ttsMaxClauseChars: Int = SpeechAudioPolicy().clauseSoftMaxChars,
    val ttsAudioPollMs: Long = 10L,
    val volumeDebounceMs: Long = 250L,
    // Matches Android ViewConfiguration.getLongPressTimeout() (500 ms).
    val volumeLongPressMs: Long = 500L,
    val downloadProgressStepPercent: Int = 20,
    val downloadProgressMinIntervalMs: Long = 8_000L,
    val downloadHeartbeatMs: Long = 25_000L,
    val downloadCheckingIntroDelayMs: Long = 2_000L,
    val vlmSmokeWaitCueDelayMs: Long = 5_000L,
    val processingCueDelayMs: Long = 1_500L,
    val bootTipRotationMs: Long = 6_100L,
    val severeThermalAlertCooldownMs: Long = 30_000L,
    val guideFollowUpBeatMs: Long = 650L,
    val zoomConfirmTimeoutMs: Long = 2_000L,
) {
    fun deadlineMs(mode: FeatureMode?): Long {
        val tokens = mode?.maxNewTokens ?: 0
        if (tokens == 0 || mode == FeatureMode.CURRENCY) return singleShotHardTimeoutMs
        return maxOf(singleShotHardTimeoutMs, generationStartAllowanceMs + generationPerTokenAllowanceMs * tokens)
    }
}
