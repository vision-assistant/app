package com.visionassistant.domain.vision

import com.visionassistant.domain.task.FeatureMode

data class VisionGatePolicy(
    val burstCount: Int = 5,
    val minLaplacianP90: Float = 2.2f,
    val ocrMinLaplacianP90: Float = 3.5f,
    val minMeanLuma: Float = 14f,
    val maxMeanLuma: Float = 248f,
    val maxDarkTileRatio: Float = 0.85f,
    val glareTileLumaThreshold: Int = 252,
    val maxClippedGlareRatio: Float = 0.55f,
    val glareDetailRetentionMultiplier: Float = 2.0f,
    val maxOccludedClusterRatio: Float = 0.70f,
    val occlusionLaplacianMax: Float = 2.0f,
    // 1.75 rad/s (≈ 100°/s): limits rotational smear under handheld 1/60s exposure; fingerGlow ratios (R/G>=1.32, R/B>=1.42) detect skin subsurface scattering over lens.
    val maxGyroRmsRadSec: Float = 1.75f,
    val requireUpright: Boolean = false,
    val minPitchDeg: Float = -55f,
    val maxPitchDeg: Float = 92f,
    val maxRollDeg: Float = 30f,
    val captureMotionMultiplier: Float = 1.5f,
    val lapStepDivisor: Int = 480,
    val iqaPercentile: Float = 0.90f,
    val glareTilePixelRatio: Float = 0.35f,
    val flatDarkSharpnessMax: Float = 2.8f,
    val flatDarkLumaMax: Float = 28.0f,
    val fingerGlowSharpnessMax: Float = 3.5f,
    val fingerGlowLumaMax: Float = 145.0f,
    val fingerGlowRedGreenRatio: Float = 1.32f,
    val fingerGlowRedBlueRatio: Float = 1.42f,
    val previewDimLumaThreshold: Float = 34f,
    val previewDimDarkRatioThreshold: Float = 0.70f,
    val previewClearLumaThreshold: Float = 44f,
    val previewClearDarkRatioThreshold: Float = 0.55f,
    val previewDimConsecutiveCount: Int = 3,
    val previewClearConsecutiveCount: Int = 2,
    val previewDimIntervalMs: Long = 500L,
    val previewGridSize: Int = 16,
    val previewTargetWidthPx: Int = 1_600,
    val previewTargetHeightPx: Int = 1_200,
    val postureWindowMs: Long = 180L,
    val burstCaptureDeadlineMs: Long = 1_200L,
    val cameraWarmupSettleMs: Long = 280L,
    val afSettleTimeoutMs: Long = 450L,
    val afSettlePollMs: Long = 40L,
    val minAfObservationMs: Long = 120L,
    val focusAutoCancelSec: Long = 3L,
    val rebindAspectRatioTolerance: Float = 0.25f,
) {
    val blurThreshold: Float get() = minLaplacianP90
    val minBrightness: Float get() = minMeanLuma
    val maxBrightness: Float get() = maxMeanLuma
    val glareRatioMax: Float get() = maxClippedGlareRatio

    fun minLaplacianFor(mode: FeatureMode?): Float =
        if (mode == FeatureMode.OCR) ocrMinLaplacianP90 else minLaplacianP90

    fun forMode(mode: FeatureMode?): VisionGatePolicy = when (mode) {
        FeatureMode.OCR -> copy(
            minLaplacianP90 = ocrMinLaplacianP90,
            captureMotionMultiplier = 1.0f,
        )
        FeatureMode.TRAFFIC_SIGN -> copy(
            minLaplacianP90 = minLaplacianP90,
            requireUpright = true,
            minPitchDeg = -30f,
            maxPitchDeg = 55f,
            maxRollDeg = 30f,
        )
        else -> copy(minLaplacianP90 = minLaplacianFor(mode))
    }

    companion object {
        fun forMode(mode: FeatureMode?): VisionGatePolicy = VisionGatePolicy().forMode(mode)
    }
}
