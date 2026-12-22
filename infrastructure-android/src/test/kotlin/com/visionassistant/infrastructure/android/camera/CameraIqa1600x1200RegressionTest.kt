package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraIqa1600x1200RegressionTest {
    private val minimalRgb = ByteArray(12) { 120 }

    private fun frame1600x1200Meta(
        gyroRmsRadSec: Float = 0.05f,
        pitchDeg: Float = 15f,
    ): FrameBuffer = FrameBuffer(
        widthPx = 2,
        heightPx = 2,
        rgbBytes = minimalRgb,
        captureMonotonicMs = 100L,
        frameSeq = 1L,
        gyroRmsAtCaptureRadSec = gyroRmsRadSec,
        pitchDegAtCapture = pitchDeg,
    )

    @Test
    fun ispSmoothed1600x1200ScenesPassAllModes() {
        val frame = frame1600x1200Meta()

        // (a) White A4 paper with black text (OCR: meanLuma <= 248, lap >= 3.5)
        val ocrA4 = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = frame,
            metrics = floatArrayOf(4.8f, 238f, 0.0f, 0.12f, 0.0f, 0.03f),
            policy = VisionGatePolicy.forMode(FeatureMode.OCR),
            checkGlareStrict = true,
            hasFlashUnit = true,
        )
        assertTrue(ocrA4.passed)
        assertEquals(IqaIssue.OK_VALID, ocrA4.guidanceReason)

        // (b) Smooth 200.000d polymer banknote (CURRENCY: lap >= 2.2)
        val currencyNote = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = frame,
            metrics = floatArrayOf(2.8f, 148f, 0.0f, 0.0f, 0.0f, 0.25f),
            policy = VisionGatePolicy.forMode(FeatureMode.CURRENCY),
            checkGlareStrict = true,
            hasFlashUnit = true,
        )
        assertTrue(currencyNote.passed)
        assertEquals(IqaIssue.OK_VALID, currencyNote.guidanceReason)

        // (c) Mid-light indoor room (SCENE / VQA: lap >= 2.2)
        for (mode in listOf(FeatureMode.SCENE, FeatureMode.VQA)) {
            val indoor = FrameQualityEvaluator.buildIqaReportWithPosture(
                frame = frame,
                metrics = floatArrayOf(2.5f, 118f, 0.04f, 0.0f, 0.0f, 0.05f),
                policy = VisionGatePolicy.forMode(mode),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertTrue("Expected $mode indoor room to pass", indoor.passed)
            assertEquals(IqaIssue.OK_VALID, indoor.guidanceReason)
        }

        // (d) Bright sky with crisp traffic sign (TRAFFIC_SIGN: meanLuma <= 248, lap >= 2.2)
        val brightSign = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = frame,
            metrics = floatArrayOf(3.1f, 224f, 0.0f, 0.04f, 0.0f, 0.12f),
            policy = VisionGatePolicy.forMode(FeatureMode.TRAFFIC_SIGN),
            checkGlareStrict = true,
            hasFlashUnit = false,
        )
        assertTrue(brightSign.passed)
        assertEquals(IqaIssue.OK_VALID, brightSign.guidanceReason)
    }

    @Test
    fun unusable1600x1200CapturesAreRejectedAccurately() {
        val basePolicy = VisionGatePolicy()
        val steadyFrame = frame1600x1200Meta()

        // (a) Full finger occlusion (occludedClusterRatio >= 0.70 AND lapP90 < 2.0)
        val occluded = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = steadyFrame,
            metrics = floatArrayOf(1.2f, 92f, 0.0f, 0.0f, 0.78f, 0.90f),
            policy = basePolicy,
            checkGlareStrict = false,
            hasFlashUnit = true,
        )
        assertFalse(occluded.passed)
        assertEquals(IqaIssue.LENS_OCCLUDED_CHECK_FINGER, occluded.guidanceReason)

        // (b) Pitch-dark (meanLuma < 14f or darkRatio > 0.85)
        val darkByLuma = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = steadyFrame,
            metrics = floatArrayOf(5.0f, 10f, 0.60f, 0.0f, 0.0f, 0.0f),
            policy = basePolicy,
            checkGlareStrict = false,
            hasFlashUnit = true,
        )
        assertFalse(darkByLuma.passed)
        assertEquals(IqaIssue.TOO_DARK_ENABLE_TORCH, darkByLuma.guidanceReason)

        val darkByTileRatio = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = steadyFrame,
            metrics = floatArrayOf(5.0f, 18f, 0.90f, 0.0f, 0.0f, 0.0f),
            policy = basePolicy,
            checkGlareStrict = false,
            hasFlashUnit = false,
        )
        assertFalse(darkByTileRatio.passed)
        assertEquals(IqaIssue.TOO_DARK_NO_TORCH, darkByTileRatio.guidanceReason)

        // (c) Extreme blow-out (meanLuma > 248f)
        val blowout = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = steadyFrame,
            metrics = floatArrayOf(6.0f, 251f, 0.0f, 0.45f, 0.0f, 0.0f),
            policy = basePolicy,
            checkGlareStrict = true,
            hasFlashUnit = true,
        )
        assertFalse(blowout.passed)
        assertEquals(IqaIssue.OVEREXPOSED_BACKLIGHT, blowout.guidanceReason)

        // (d) Heavy hand shake (gyroRms > maxGyroRmsRadSec * captureMotionMultiplier)
        val shakyFrame = frame1600x1200Meta(
            gyroRmsRadSec = basePolicy.maxGyroRmsRadSec * basePolicy.captureMotionMultiplier + 0.15f,
        )
        val shaky = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = shakyFrame,
            metrics = floatArrayOf(12.0f, 128f, 0.0f, 0.0f, 0.0f, 0.05f),
            policy = basePolicy,
            checkGlareStrict = false,
            hasFlashUnit = true,
        )
        assertFalse(shaky.passed)
        assertEquals(IqaIssue.CAMERA_MOVING, shaky.guidanceReason)

        // (e) Extreme blur (<= 3.5f OCR, <= 2.2f Scene / Currency / Traffic Sign / VQA)
        val ocrBlur = FrameQualityEvaluator.buildIqaReportWithPosture(
            frame = steadyFrame,
            metrics = floatArrayOf(3.2f, 140f, 0.0f, 0.0f, 0.0f, 0.05f),
            policy = VisionGatePolicy.forMode(FeatureMode.OCR),
            checkGlareStrict = false,
            hasFlashUnit = true,
        )
        assertFalse(ocrBlur.passed)
        assertEquals(IqaIssue.LOW_DETAIL, ocrBlur.guidanceReason)

        for (mode in listOf(
            FeatureMode.SCENE,
            FeatureMode.CURRENCY,
            FeatureMode.TRAFFIC_SIGN,
            FeatureMode.VQA,
        )) {
            val nonOcrBlur = FrameQualityEvaluator.buildIqaReportWithPosture(
                frame = steadyFrame,
                metrics = floatArrayOf(1.9f, 140f, 0.0f, 0.0f, 0.0f, 0.05f),
                policy = VisionGatePolicy.forMode(mode),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertFalse("Expected blurred $mode capture to fail", nonOcrBlur.passed)
            assertEquals(IqaIssue.LOW_DETAIL, nonOcrBlur.guidanceReason)
        }
    }
}
