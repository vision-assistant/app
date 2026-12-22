package com.visionassistant.infrastructure.android

import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.finder.TargetParseResult
import com.visionassistant.domain.finder.TargetQueryParser
import com.visionassistant.domain.sign.SignOodPolicy
import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.android.audio.PauseDetector
import com.visionassistant.infrastructure.android.camera.FrameQualityEvaluator
import com.visionassistant.infrastructure.android.catalog.CocoEntryDto
import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyAndContractR4R6Test {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun r4_nullableEnergyThresholdSignOodForwardingAndAsymmetricPitchGate() {
        // 1. 9-class VND_LEXICAL with energyThreshold = null is NEVER rejected on high freeEnergy
        val desc = ModelDescriptor(
            modelId = ModelRole.BANKNOTE_FUSION,
            banknoteHead = BanknoteHead.VND_LEXICAL,
            energyThreshold = null,
            requireDenominationAgreement = true,
        )
        val tally = BanknoteNmsTally.forModel(desc)
        val res = tally.evaluate(
            listOf(
                NoteCandidate(
                    boxNorm = RectNorm(0.1f, 0.1f, 0.7f, 0.7f),
                    detectorDenomVnd = 100_000L,
                    detectorScore = 0.90f,
                    classifierProbsByDenom = mapOf(100_000L to 0.94f, 50_000L to 0.03f),
                    freeEnergy = 4.2f,
                )
            )
        )
        assertEquals(TallyOutcome.VALID_VND_SUM, res.outcome)
        assertEquals(100_000L, res.totalConfirmedVnd)

        // 2. 4-param SignOodPolicy forwarding preserves small calibrated perClassThresholds without clamping
        val signDesc = ModelDescriptor(
            modelId = ModelRole.TRAFFIC_SIGN,
            perClassThresholds = List(82) { 0.14f },
            gateMinScore = 0.0f,
            maxClassEntropy = 0.75f,
            oodMaxLogitThreshold = 1.25f,
        )
        val signPolicy = SignOodPolicy.fromDescriptor(signDesc)
        assertEquals(0.0f, signPolicy.gateMinScore, 0f)
        assertEquals(0.75f, signPolicy.maxClassEntropy, 1e-4f)
        assertEquals(1.25f, signPolicy.oodMaxLogitThreshold, 1e-4f)
        assertEquals(0.14f, signPolicy.perClassThresholds.first(), 1e-4f)

        // 3. Asymmetric pitch bounds -55f..92f allow +90 deg table-top nadir while blocking extreme skyward/inverted tilt
        val uprightPolicy = VisionGatePolicy(requireUpright = true, minPitchDeg = -55f, maxPitchDeg = 92f)
        val okMetrics = floatArrayOf(40f, 128f, 0.05f, 0.01f)
        val nadirFrame = FrameBuffer(8, 8, ByteArray(192) { 100 }, 1L, 1L, pitchDegAtCapture = 90f, gyroRmsAtCaptureRadSec = 0.1f)
        val nadirReport = FrameQualityEvaluator.buildIqaReportWithPosture(nadirFrame, okMetrics, uprightPolicy, false, true)
        assertTrue(nadirReport.passed)

        val skywardFrame = FrameBuffer(8, 8, ByteArray(192) { 100 }, 2L, 2L, pitchDegAtCapture = -60f, gyroRmsAtCaptureRadSec = 0.1f)
        assertEquals(
            IqaIssue.EXTREME_PITCH_ANGLE,
            FrameQualityEvaluator.buildIqaReportWithPosture(skywardFrame, okMetrics, uprightPolicy, false, true).guidanceReason,
        )
        val overInvertedFrame = FrameBuffer(8, 8, ByteArray(192) { 100 }, 3L, 3L, pitchDegAtCapture = 96f, gyroRmsAtCaptureRadSec = 0.1f)
        assertEquals(
            IqaIssue.EXTREME_PITCH_ANGLE,
            FrameQualityEvaluator.buildIqaReportWithPosture(overInvertedFrame, okMetrics, uprightPolicy, false, true).guidanceReason,
        )
    }

    @Test
    fun r5_expandedCocoLexiconAntiAmbiguityAndPauseDetectorCalibration() {
        val lexiconFile = File("src/main/assets/coco80_lexicon_vi.json")
        assertTrue("Expected coco80_lexicon_vi.json", lexiconFile.isFile)
        val lexicon = json.decodeFromString(
            ListSerializer(CocoEntryDto.serializer()),
            lexiconFile.readText(Charsets.UTF_8),
        ).map { it.toDomain() }
        val parser = TargetQueryParser(lexicon)

        val expectedClasses = mapOf(
            "điện thoại" to 67,
            "cái ghế" to 56,
            "cái bàn" to 60,
            "laptop" to 63,
            "tivi" to 62,
            "điều khiển" to 65,
            "balo" to 24,
            "bình nước" to 39,
        )
        expectedClasses.forEach { (query, expectedId) ->
            val parsed = parser.parse(query)
            assertTrue("Expected ExactSupported for '$query' but got $parsed", parsed is TargetParseResult.ExactSupported)
            assertEquals(expectedId, (parsed as TargetParseResult.ExactSupported).match.classId)
        }

        // Anti-ambiguity longest-span match: "ghế sofa" -> couch (57), NOT chair (56)
        val sofaParsed = parser.parse("tìm ghế sofa")
        assertTrue(sofaParsed is TargetParseResult.ExactSupported)
        assertEquals(57, (sofaParsed as TargetParseResult.ExactSupported).match.classId)

        // PauseDetector ambient calibration clamped by [noiseMin, noiseMax]
        val audioPolicy = SpeechAudioPolicy(
            sampleRateHz = 16_000,
            calibrationWindowMs = 150,
            noiseMin = 0.002,
            noiseMax = 0.04,
        )
        val quietDetector = PauseDetector(16_000, audioPolicy)
        quietDetector.append(0.0005, 2400) // 150ms very quiet -> clamped to noiseMin
        assertEquals(0.002, quietDetector.noiseFloor, 1e-6)

        val loudAtZeroDetector = PauseDetector(16_000, audioPolicy)
        loudAtZeroDetector.append(0.50, 2400) // immediate speech at t=0..150ms -> never exceeds noiseMax
        assertTrue(loudAtZeroDetector.noiseFloor in audioPolicy.noiseMin..audioPolicy.noiseMax)

        // SessionTimingPolicy finder Hz bounds
        val timing = SessionTimingPolicy()
        assertEquals(1_000L, timing.finderIntervalMs)
        assertEquals(0.2f, timing.finderHzMin, 1e-4f)
        assertEquals(5.0f, timing.finderHzMax, 1e-4f)
    }

    @Test
    fun pack182_modeGatePoliciesAndPostureRollBounds() {
        val defaultPolicy = VisionGatePolicy()
        assertEquals(5, defaultPolicy.burstCount)

        val ocrPolicy = VisionGatePolicy.forMode(com.visionassistant.domain.task.FeatureMode.OCR)
        assertEquals(1.0f, ocrPolicy.captureMotionMultiplier, 1e-4f)
        assertEquals(3.5f, ocrPolicy.minLaplacianP90, 1e-4f)

        val signPolicy = VisionGatePolicy.forMode(com.visionassistant.domain.task.FeatureMode.TRAFFIC_SIGN)
        assertTrue(signPolicy.requireUpright)
        assertEquals(-30f, signPolicy.minPitchDeg, 1e-4f)
        assertEquals(55f, signPolicy.maxPitchDeg, 1e-4f)
        assertEquals(30f, signPolicy.maxRollDeg, 1e-4f)

        val okMetrics = floatArrayOf(40f, 128f, 0.05f, 0.01f)
        val uprightOk = FrameBuffer(8, 8, ByteArray(192) { 100 }, 10L, 1L, pitchDegAtCapture = 12f, rollDegAtCapture = 20f, gyroRmsAtCaptureRadSec = 0.1f)
        assertTrue(FrameQualityEvaluator.buildIqaReportWithPosture(uprightOk, okMetrics, signPolicy, true, false).passed)

        val rolledTooMuch = FrameBuffer(8, 8, ByteArray(192) { 100 }, 11L, 2L, pitchDegAtCapture = 12f, rollDegAtCapture = 42f, gyroRmsAtCaptureRadSec = 0.1f)
        assertEquals(
            IqaIssue.EXTREME_PITCH_ANGLE,
            FrameQualityEvaluator.buildIqaReportWithPosture(rolledTooMuch, okMetrics, signPolicy, true, false).guidanceReason,
        )

        // When holding nearly nadir (|pitch| >= 55 deg), roll is gimbal-degenerate and must NOT falsely reject.
        val genericUpright = VisionGatePolicy(requireUpright = true, minPitchDeg = -55f, maxPitchDeg = 92f, maxRollDeg = 30f)
        val nadirHighRoll = FrameBuffer(8, 8, ByteArray(192) { 100 }, 12L, 3L, pitchDegAtCapture = 78f, rollDegAtCapture = 75f, gyroRmsAtCaptureRadSec = 0.1f)
        assertTrue(FrameQualityEvaluator.buildIqaReportWithPosture(nadirHighRoll, okMetrics, genericUpright, false, false).passed)
    }
}
