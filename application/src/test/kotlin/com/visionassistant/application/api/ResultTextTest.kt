package com.visionassistant.application.api

import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.sign.TrafficSignMatch
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.DenominationCount
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.result.ValidatedBanknote
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultTextTest {
    @Test
    fun currencyAddsBorderProximityHintOnlyWhenNotesClipped() {
        val clipped = CurrencyResult(
            outcome = TallyOutcome.VALID_VND_SUM,
            totalConfirmedVnd = 50_000L,
            confirmedNotes = listOf(ValidatedBanknote(50_000L, 0.95f, RectNorm(0.01f, 0.2f, 0.5f, 0.6f))),
            denominationCounts = listOf(DenominationCount(50_000L, 1)),
            ambiguousNoteCount = 0,
            hasEdgeClippedNotes = true,
        )
        val clippedText = ResultText.currency(clipped, includeSessionDisclaimer = false)
        assertTrue(clippedText.contains("sát mép ảnh"))

        val clean = clipped.copy(hasEdgeClippedNotes = false)
        val cleanText = ResultText.currency(clean, includeSessionDisclaimer = false)
        assertFalse(cleanText.contains("sát mép ảnh"))
    }

    @Test
    fun signAddsBorderProximityHintOnlyWhenSignsClipped() {
        val signEntry = SignEntry(0, "Stop", "P.122", "Dừng lại", "Dừng lại.", "", false)
        val clippedSign = SignResult.RoadSignsDetected(
            signs = listOf(TrafficSignMatch(DetectionBox(0, "Stop", 0.94f, RectNorm(0.2f, 0.01f, 0.5f, 0.4f)), signEntry)),
            hasEdgeClippedSigns = true,
        )
        val clippedOut = ResultText.final(FeatureMode.TRAFFIC_SIGN, TaskOutput(signResult = clippedSign, isFinal = true))
        assertTrue(clippedOut.contains("sát mép ảnh"))

        val centeredOut = ResultText.final(
            FeatureMode.TRAFFIC_SIGN,
            TaskOutput(signResult = clippedSign.copy(hasEdgeClippedSigns = false), isFinal = true),
        )
        assertEquals("Dừng lại.", centeredOut)
    }
}
