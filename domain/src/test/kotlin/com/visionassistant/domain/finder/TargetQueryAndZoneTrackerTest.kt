package com.visionassistant.domain.finder

import com.visionassistant.domain.currency.BanknoteFusionPolicy
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.sign.SignOodPolicy
import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.PreferencesSchema
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VisionGatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetQueryAndZoneTrackerTest {
    private val sampleLexicon = listOf(
        CocoEntry(39, "bottle", "chai nước", listOf("chai nước", "chai")),
        CocoEntry(41, "cup", "cốc", listOf("cốc", "ly")),
        CocoEntry(67, "cell phone", "điện thoại", listOf("điện thoại")),
    )
    private val parser = TargetQueryParser(sampleLexicon)

    @Test
    fun parsesExactStrippedAndUnsupportedQueriesPerFrFind01To15() {
        val exact = parser.parse("tìm giúp tôi cái cốc")
        assertTrue(exact is TargetParseResult.ExactSupported)
        assertEquals(41, (exact as TargetParseResult.ExactSupported).match.classId)

        val modified = parser.parse("tìm giúp tôi cái cốc màu đỏ trên bàn")
        assertTrue(modified is TargetParseResult.ModifiedRequiresConfirm)
        assertEquals("màu đỏ trên bàn", (modified as TargetParseResult.ModifiedRequiresConfirm).strippedModifiersVi)

        val unsupported = parser.parse("chiếc nhẫn kim cương")
        assertTrue(unsupported is TargetParseResult.Unsupported)
    }

    @Test
    fun tracksZoneTransitionsWithHysteresisIgnoresStaleFramesAndExpiresTtl() {
        val tracker = ZoneTracker(SessionTimingPolicy(finderConfirmConsecutiveHits = 2, finderFrameTtlMs = 1500L))
        val leftBox = DetectionBox(41, "cup", 0.9f, RectNorm(0.05f, 0.2f, 0.25f, 0.6f))
        val centerBox = DetectionBox(41, "cup", 0.9f, RectNorm(0.45f, 0.2f, 0.65f, 0.6f))

        val first = tracker.update("cốc", listOf(leftBox), frameSeq = 1L, nowMs = 1000L)!!
        assertEquals(SpatialZone.LEFT, first.zone)
        assertTrue(first.zoneChanged)

        // Out-of-order stale frameSeq ignored
        assertNull(tracker.update("cốc", listOf(centerBox), frameSeq = 1L, nowMs = 1200L))

        // EMA alpha=0.35 + hysteresis band 0.388 requires consecutive samples to confirm LEFT -> CENTER
        tracker.update("cốc", listOf(centerBox), frameSeq = 2L, nowMs = 1300L)
        tracker.update("cốc", listOf(centerBox), frameSeq = 3L, nowMs = 1400L)
        tracker.update("cốc", listOf(centerBox), frameSeq = 4L, nowMs = 1500L)
        val settled = tracker.update("cốc", listOf(centerBox), frameSeq = 5L, nowMs = 1600L)!!
        assertEquals(SpatialZone.CENTER, settled.zone)
        assertTrue(settled.zoneChanged)

        // Expiration after TTL
        assertFalse(tracker.checkExpired(2000L))
        assertTrue(tracker.checkExpired(3500L))
    }

    @Test
    fun centralizedPoliciesExposeZeroHardcodeDefaultsAndBounds() {
        val gate = VisionGatePolicy()
        assertEquals(-55f, gate.minPitchDeg, 0f)
        assertEquals(92f, gate.maxPitchDeg, 0f)
        assertEquals(16, gate.previewGridSize)
        assertEquals(0.90f, gate.iqaPercentile, 1e-4f)

        val timing = SessionTimingPolicy()
        assertEquals(1_000L, timing.finderIntervalMs)
        assertEquals(0.2f, timing.finderHzMin, 1e-4f)
        assertEquals(5.0f, timing.finderHzMax, 1e-4f)
        assertEquals(2_000L, timing.torchConfirmTimeoutMs)
        assertEquals(320L, timing.torchSettleMs)

        val audio = SpeechAudioPolicy()
        assertEquals(0.002, audio.noiseMin, 1e-6)
        assertEquals(0.04, audio.noiseMax, 1e-6)
        assertEquals(150, audio.calibrationWindowMs)
        assertEquals(150L, audio.touchExplorationMicSettleMs)

        val vlmCfg = VlmGenerationConfig.forMode(FeatureMode.OCR)
        assertEquals(512, vlmCfg.imageMaxTokens)
        assertEquals(4096, vlmCfg.contextWindowTokens)
        assertTrue(vlmCfg.maxPredictTokens > 0)

        val signPolicy = SignOodPolicy.fromDescriptor(
            ModelDescriptor(
                modelId = ModelRole.TRAFFIC_SIGN,
                gateMinScore = 0.25f,
                maxClassEntropy = 0.65f,
                oodMaxLogitThreshold = 1.5f,
            )
        )
        assertEquals(0.25f, signPolicy.gateMinScore, 1e-4f)
        assertEquals(0.65f, signPolicy.maxClassEntropy, 1e-4f)
        assertEquals(1.5f, signPolicy.oodMaxLogitThreshold, 1e-4f)

        val banknotePolicy = BanknoteFusionPolicy.fromDescriptor(
            ModelDescriptor(
                ModelRole.BANKNOTE_FUSION,
                banknoteHead = BanknoteHead.VND_LEXICAL,
                energyThreshold = null,
                keepOriginalCurrencyRgb = true,
            )
        )
        assertNull(banknotePolicy.energyThreshold)
        assertTrue(banknotePolicy.keepOriginalCurrencyRgb)
        assertTrue(BanknoteFusionPolicy().keepOriginalCurrencyRgb)

        assertEquals(ThemeMode.AUTO, PreferencesSchema.parseThemeMode("SYSTEM"))
        assertEquals(ThemeMode.DARK, PreferencesSchema.parseThemeMode("DARK"))
        assertEquals(ThemeMode.AUTO, PreferencesSchema.parseThemeMode(null))
    }

    @Test
    fun deep15_zoneTrackerRequiresConsecutiveHitsForMultiplicityFlicker() {
        val tracker = ZoneTracker(SessionTimingPolicy(finderConfirmConsecutiveHits = 2, finderFrameTtlMs = 2000L))
        val main = DetectionBox(41, "cup", 0.92f, RectNorm(0.05f, 0.2f, 0.25f, 0.6f))
        val edgeNoise = DetectionBox(41, "cup", 0.55f, RectNorm(0.85f, 0.2f, 0.98f, 0.6f))

        val first = tracker.update("cốc", listOf(main), frameSeq = 1L, nowMs = 100L)!!
        assertEquals(SpatialZone.LEFT, first.zone)
        assertTrue(first.zoneChanged)

        // Single-frame flicker of a second object on the edge must NOT re-trigger zoneChanged.
        val flicker = tracker.update("cốc", listOf(main, edgeNoise), frameSeq = 2L, nowMs = 200L)!!
        assertEquals(SpatialZone.LEFT, flicker.zone)
        assertFalse("Single-frame multiplicity flicker must require confirmation hits", flicker.zoneChanged)

        // Confirmed second consecutive frame updates multiplicity cleanly.
        val confirmed = tracker.update("cốc", listOf(main, edgeNoise), frameSeq = 3L, nowMs = 300L)!!
        assertTrue(confirmed.zoneChanged)
    }

    @Test
    fun followsTheSameObjectAcrossScoreSwapsThenClearsTheOldPositionOnLoss() {
        val tracker = ZoneTracker()
        val left = DetectionBox(41, "cup", 0.95f, RectNorm(.05f, .25f, .15f, .45f))
        val right = left.copy(boxNorm = RectNorm(.85f, .25f, .95f, .45f))
        val first = tracker.update("cốc", listOf(left, right.copy(score = .3f)), 1L, 100L)!!
        val swapped = tracker.update("cốc", listOf(right, left.copy(score = .2f)), 2L, 200L)!!
        assertEquals(first.bestBoxNorm, swapped.bestBoxNorm)
        assertFalse(swapped.targetSwitched)
        assertFalse(swapped.zoneChanged)
        val changed = tracker.update("cốc", listOf(right), 3L, 300L)!!
        assertTrue(changed.targetSwitched)
        assertEquals(SpatialZone.RIGHT, changed.zone)
        assertEquals(right.boxNorm.centerX, changed.smoothedCenterX)
        val lost = tracker.update("cốc", emptyList(), 4L, 400L)!!
        assertTrue(lost.zoneChanged)
        assertNull(lost.bestBoxNorm)
        assertFalse(tracker.update("cốc", emptyList(), 5L, 500L)!!.zoneChanged)
        assertEquals(SpatialZone.LEFT, tracker.update("cốc", listOf(left), 6L, 600L)!!.zone)
    }

    @Test
    fun expiryDoesNotReadmitStaleFramesButResetAllowsANewCameraSequence() {
        val tracker = ZoneTracker(SessionTimingPolicy(finderFrameTtlMs = 500L))
        val box = DetectionBox(41, "cup", .9f, RectNorm(.7f, .2f, .9f, .5f))
        tracker.update("cốc", listOf(box), 10L, 100L)
        assertNull(tracker.update("cốc", emptyList(), 9L, 550L))
        assertFalse(tracker.checkExpired(600L))
        assertTrue(tracker.checkExpired(601L))
        assertFalse(tracker.checkExpired(602L))
        assertNull(tracker.update("cốc", listOf(box), 10L, 700L))
        tracker.reset()
        val reacquired = tracker.update("cốc", listOf(box), 1L, 800L)!!
        assertTrue(reacquired.zoneChanged)
        assertFalse(reacquired.targetSwitched)
        assertEquals(SpatialZone.RIGHT, reacquired.zone)
    }

    @Test
    fun longerCompoundMatchesWinWithoutUnaccentedOrSynonymCollisions() {
        val lex = listOf(
            CocoEntry(2, "Chair", "ghế tựa", listOf("ghế tựa", "ghế")),
            CocoEntry(24, "Bench", "ghế dài", listOf("ghế dài", "băng ghế")),
            CocoEntry(10, "Cup", "cốc nước", listOf("cốc nước", "cốc")),
            CocoEntry(114, "Airplane", "máy bay", listOf("máy bay")),
            CocoEntry(232, "Trophy", "cúp vô địch", listOf("cúp vô địch", "cúp thưởng")),
            CocoEntry(263, "Helicopter", "máy bay trực thăng", listOf("máy bay trực thăng", "trực thăng")),
        )
        val p = TargetQueryParser(lex)
        assertEquals(263, (p.parse("tìm máy bay trực thăng") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(263, (p.parse("tim may bay truc thang") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(114, (p.parse("tìm máy bay") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(24, (p.parse("tìm ghế dài") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(2, (p.parse("tìm ghế") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(232, (p.parse("tim cup vo dich") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(10, (p.parse("tim coc") as TargetParseResult.ExactSupported).match.classId)
    }
}
