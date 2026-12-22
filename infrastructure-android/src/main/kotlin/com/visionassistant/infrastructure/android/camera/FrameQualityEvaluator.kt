package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.android.imaging.FramePixels

internal class FrameQualityEvaluator(
    private val measure: (FrameBuffer, VisionGatePolicy) -> FloatArray? = { frame, policy ->
        FramePixels.measureIqa(frame, policy)
    },
) {
    fun evaluate(
        frame: FrameBuffer,
        policy: VisionGatePolicy,
        strictGlare: Boolean,
        hasFlashUnit: Boolean,
        measuredWith: VisionGatePolicy? = null,
    ): IqaReport {
        val cached = frame.qualityMetrics
        val metrics = if (cached != null && measuredWith != null && sameTileExtractionConfig(policy, measuredWith)) {
            cached
        } else measure(frame, policy) ?: floatArrayOf()
        return buildIqaReportWithPosture(frame, metrics, policy, strictGlare, hasFlashUnit)
    }

    /** Reuse the single YUV pass only if all metric extraction parameters match. */
    private fun sameTileExtractionConfig(a: VisionGatePolicy, b: VisionGatePolicy): Boolean =
        a.minMeanLuma == b.minMeanLuma &&
            a.glareTileLumaThreshold == b.glareTileLumaThreshold &&
            a.iqaPercentile == b.iqaPercentile &&
            a.glareTilePixelRatio == b.glareTilePixelRatio &&
            a.lapStepDivisor == b.lapStepDivisor &&
            a.flatDarkSharpnessMax == b.flatDarkSharpnessMax &&
            a.flatDarkLumaMax == b.flatDarkLumaMax &&
            a.fingerGlowSharpnessMax == b.fingerGlowSharpnessMax &&
            a.fingerGlowLumaMax == b.fingerGlowLumaMax &&
            a.fingerGlowRedGreenRatio == b.fingerGlowRedGreenRatio &&
            a.fingerGlowRedBlueRatio == b.fingerGlowRedBlueRatio

    internal companion object {
        /** The camera reports 8-bit luminance, bounded tile fractions and optional
         * occlusion and colour data. Colour cast is relative to mean luma and can exceed one. */
        private fun valid(metrics: FloatArray): Boolean =
            metrics.size in 4..6 && metrics.all { it.isFinite() } &&
            metrics[0] >= 0f && metrics[1] in 0f..255f &&
            metrics[2] in 0f..1f && metrics[3] in 0f..1f &&
            (metrics.size < 5 || metrics[4] in 0f..1f) &&
            (metrics.size < 6 || metrics[5] >= 0f)

        private fun reject(issue: IqaIssue) = IqaReport(
            passed = false, laplacianP90 = 0f, meanLuma = 0f,
            darkTileRatio = 0f, glareTileRatio = 0f, guidanceReason = issue,
        )

        fun buildIqaReportWithPosture(
            frame: FrameBuffer,
            metrics: FloatArray,
            policy: VisionGatePolicy,
            checkGlareStrict: Boolean,
            hasFlashUnit: Boolean,
        ): IqaReport {
            if (!frame.isUsable) return reject(IqaIssue.MEASUREMENT_UNAVAILABLE)
            val pitch = frame.pitchDegAtCapture
            val roll = frame.rollDegAtCapture
            if (policy.requireUpright && pitch.isFinite() &&
                !CameraTiltEvaluator.isUpright(pitch, if (roll.isFinite()) roll else 0f, policy)
            ) {
                return reject(IqaIssue.EXTREME_PITCH_ANGLE)
            }
            val speed = frame.gyroRmsAtCaptureRadSec
            if (speed.isFinite() && speed > policy.maxGyroRmsRadSec * policy.captureMotionMultiplier)
                return reject(IqaIssue.CAMERA_MOVING)
            return buildIqaReport(
                metrics = metrics,
                policy = policy,
                checkGlareStrict = checkGlareStrict,
                hasFlashUnit = hasFlashUnit,
            )
        }

        fun buildIqaReport(
            metrics: FloatArray,
            policy: VisionGatePolicy,
            checkGlareStrict: Boolean,
            hasFlashUnit: Boolean,
        ): IqaReport {
            if (!valid(metrics)) return reject(IqaIssue.MEASUREMENT_UNAVAILABLE)
            val lapP90 = metrics[0]
            val meanLuma = metrics[1]
            val darkRatio = metrics[2]
            val glareRatio = metrics[3]
            val occludedClusterRatio = if (metrics.size >= 5) metrics[4] else 0f
            val colorCastStrength = if (metrics.size >= 6) metrics[5] else 0f

            val issue = when {
                occludedClusterRatio >= policy.maxOccludedClusterRatio &&
                    lapP90 < policy.occlusionLaplacianMax -> {
                    IqaIssue.LENS_OCCLUDED_CHECK_FINGER
                }
                meanLuma < policy.minMeanLuma || darkRatio > policy.maxDarkTileRatio -> {
                    if (hasFlashUnit) IqaIssue.TOO_DARK_ENABLE_TORCH else IqaIssue.TOO_DARK_NO_TORCH
                }
                meanLuma > policy.maxMeanLuma -> {
                    IqaIssue.OVEREXPOSED_BACKLIGHT
                }
                checkGlareStrict && glareRatio > policy.maxClippedGlareRatio &&
                    lapP90 < policy.minLaplacianP90 * policy.glareDetailRetentionMultiplier -> {
                    IqaIssue.SPECULAR_GLARE_TILT_SLIGHTLY
                }
                lapP90 < policy.minLaplacianP90 -> IqaIssue.LOW_DETAIL
                else -> IqaIssue.OK_VALID
            }

            return IqaReport(
                passed = issue == IqaIssue.OK_VALID,
                laplacianP90 = lapP90,
                meanLuma = meanLuma,
                darkTileRatio = darkRatio,
                glareTileRatio = glareRatio,
                guidanceReason = issue,
                occludedClusterRatio = occludedClusterRatio,
                colorCastStrength = colorCastStrength,
            )
        }
    }
}
