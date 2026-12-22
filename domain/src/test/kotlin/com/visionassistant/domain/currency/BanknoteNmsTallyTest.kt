package com.visionassistant.domain.currency

import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.vision.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BanknoteNmsTallyTest {
    private val tally = BanknoteNmsTally()

    @Test
    fun deduplicatesOverlappingDetectionsOfSamePhysicalNote() {
        val box1 = RectNorm(0.10f, 0.10f, 0.50f, 0.50f)
        val box2 = RectNorm(0.12f, 0.11f, 0.51f, 0.51f) // IoU > 0.60
        val res = tally.evaluate(
            listOf(
                NoteCandidate(box1, 50_000L, 0.92f, mapOf(50_000L to 0.95f)),
                NoteCandidate(box2, 20_000L, 0.85f, mapOf(20_000L to 0.80f)),
            )
        )
        assertEquals(TallyOutcome.VALID_VND_SUM, res.outcome)
        assertEquals(50_000L, res.totalConfirmedVnd)
        assertEquals(1, res.confirmedNotes.size)
    }

    @Test
    fun separatesUncertainNotesIntoPartialSumWithWarning() {
        val goodNote = NoteCandidate(
            RectNorm(0.05f, 0.10f, 0.35f, 0.40f),
            100_000L,
            0.90f,
            mapOf(100_000L to 0.94f, 50_000L to 0.03f),
        )
        val ambiguousNote = NoteCandidate(
            RectNorm(0.55f, 0.10f, 0.85f, 0.40f),
            20_000L,
            0.40f,
            mapOf(20_000L to 0.55f, 50_000L to 0.62f), // top=0.49 vs runner-up=0.372 -> low confidence & margin 0.118 < 0.16
        )
        val res = tally.evaluate(listOf(goodNote, ambiguousNote))
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, res.outcome)
        assertEquals(100_000L, res.totalConfirmedVnd)
        assertEquals(1, res.ambiguousNoteCount)
        assertEquals(1, res.confirmedNotes.size)
    }

    @Test
    fun returnsUndeterminedWhenNoNotesAreConfidentOrWhenForeignCurrencyDetected() {
        val noValid = tally.evaluate(
            listOf(NoteCandidate(RectNorm(0.1f, 0.1f, 0.4f, 0.4f), 10_000L, 0.30f, mapOf(10_000L to 0.35f)))
        )
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, noValid.outcome)
        assertEquals(1, noValid.ambiguousNoteCount)

        val foreign = tally.evaluate(
            listOf(NoteCandidate(RectNorm(0.1f, 0.1f, 0.4f, 0.4f), 50_000L, 0.90f, mapOf(50_000L to 0.95f))),
            hasExcludedInput = true,
        )
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, foreign.outcome)
        assertTrue(foreign.hasRejectedNonVnd)
        assertEquals(0L, foreign.totalConfirmedVnd)
    }

    @Test
    fun rejectsTenClassNonVndAndSuppressesContainedCropFragment() {
        val nonVndTally = BanknoteNmsTally(nonVndThreshold = 0.75f)
        val nonVndOnly = nonVndTally.evaluate(
            listOf(
                NoteCandidate(
                    boxNorm = RectNorm(0.15f, 0.20f, 0.65f, 0.70f),
                    detectorDenomVnd = 100_000L,
                    detectorScore = 0.55f,
                    classifierProbsByDenom = mapOf(100_000L to 0.08f, 50_000L to 0.04f),
                    nonVndProb = 0.88f,
                )
            )
        )
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, nonVndOnly.outcome)
        assertTrue(nonVndOnly.hasRejectedNonVnd)
        assertEquals(0L, nonVndOnly.totalConfirmedVnd)

        // Containment suppression (IoMin > 0.50) even when IoU <= 0.45: large outer 100k wraps small fragment
        val outerNote = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.10f, 0.80f, 0.80f),
            detectorDenomVnd = 100_000L,
            detectorScore = 0.93f,
            classifierProbsByDenom = mapOf(100_000L to 0.96f, 10_000L to 0.02f),
            nonVndProb = 0.01f,
        )
        val innerCornerCrop = NoteCandidate(
            boxNorm = RectNorm(0.12f, 0.12f, 0.35f, 0.35f),
            detectorDenomVnd = 10_000L,
            detectorScore = 0.82f,
            classifierProbsByDenom = mapOf(10_000L to 0.86f, 100_000L to 0.04f),
            nonVndProb = 0.01f,
        )
        val containedRes = tally.evaluate(listOf(outerNote, innerCornerCrop))
        assertEquals(TallyOutcome.VALID_VND_SUM, containedRes.outcome)
        assertEquals(100_000L, containedRes.totalConfirmedVnd)
        assertEquals(1, containedRes.confirmedNotes.size)
    }

    @Test
    fun rejectsOpenSetCandidateWhenFreeEnergyExceedsThreshold() {
        val openSetNote = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.10f, 0.60f, 0.60f),
            detectorDenomVnd = 50_000L,
            detectorScore = 0.88f,
            classifierProbsByDenom = mapOf(50_000L to 0.90f, 20_000L to 0.05f),
            nonVndProb = 0.05f,
            freeEnergy = 1.75f,
        )
        // R4: When energyThreshold == null (default for 9-class VND_LEXICAL), high freeEnergy is NOT rejected.
        val lexicalTally = BanknoteNmsTally.forModel(
            ModelDescriptor(
                modelId = ModelRole.BANKNOTE_FUSION,
                banknoteHead = BanknoteHead.VND_LEXICAL,
                energyThreshold = null,
            )
        )
        val lexicalPass = lexicalTally.evaluate(listOf(openSetNote))
        assertEquals(TallyOutcome.VALID_VND_SUM, lexicalPass.outcome)
        assertFalse(lexicalPass.hasRejectedNonVnd)
        assertEquals(50_000L, lexicalPass.totalConfirmedVnd)

        // When an explicit energyThreshold is calibrated, candidates exceeding it are rejected.
        val zeroThresholdTally = BanknoteNmsTally(energyThreshold = 0.0f)
        val defaultRejected = zeroThresholdTally.evaluate(listOf(openSetNote))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, defaultRejected.outcome)
        assertTrue(defaultRejected.hasRejectedNonVnd)
        assertEquals(0L, defaultRejected.totalConfirmedVnd)

        val tightTally = BanknoteNmsTally(energyThreshold = -2.0f)
        val inDistNote = openSetNote.copy(freeEnergy = -5.5f)
        val accepted = tightTally.evaluate(listOf(inDistNote))
        assertEquals(TallyOutcome.VALID_VND_SUM, accepted.outcome)
        assertEquals(50_000L, accepted.totalConfirmedVnd)

        val borderlineOod = openSetNote.copy(freeEnergy = -1.2f)
        val rejectedBorderline = tightTally.evaluate(listOf(borderlineOod))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, rejectedBorderline.outcome)
        assertTrue(rejectedBorderline.hasRejectedNonVnd)
    }

    @Test
    fun v5FrozenCalWinnerParametersMatchOpenSetGating() {
        val v5Tally = BanknoteNmsTally(
            agnosticIouMax = 0.32f,
            containmentIouMax = 0.58f,
            fusionAlpha = 0.35f,
            minConfidentScore = 0.0f,
            marginThreshold = 0.0f,
            nonVndThreshold = 0.75f,
            energyThreshold = -1.6524f,
        )
        // Low fused score (< 0.50) but valid VND energy & low non_vnd passes when minConfidentScore = 0.0f & marginThreshold = 0.0f
        val dimNote = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.15f, 0.55f, 0.45f),
            detectorDenomVnd = 50_000L,
            detectorScore = 0.25f,
            classifierProbsByDenom = mapOf(50_000L to 0.52f, 20_000L to 0.45f),
            nonVndProb = 0.03f,
            freeEnergy = -3.40f,
        )
        // Energy > -1.6524 rejects even if non_vnd_prob < 0.75
        val highEnergySpoof = NoteCandidate(
            boxNorm = RectNorm(0.60f, 0.15f, 0.92f, 0.45f),
            detectorDenomVnd = 100_000L,
            detectorScore = 0.78f,
            classifierProbsByDenom = mapOf(100_000L to 0.62f, 50_000L to 0.08f),
            nonVndProb = 0.30f,
            freeEnergy = -1.20f,
        )
        val res = v5Tally.evaluate(listOf(dimNote, highEnergySpoof))
        assertTrue(res.hasRejectedNonVnd)
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, res.outcome)
        assertEquals(50_000L, res.totalConfirmedVnd)
        assertEquals(1, res.confirmedNotes.size)
    }

    @Test
    fun trace20_r4DefaultIsNullEnergyAndV6CalibratedEnforcesMinus2Point8() {
        // #R4: Default policy & ModelDescriptor must keep energyThreshold = null so uncalibrated paths are not rejected.
        val defaultPolicy = BanknoteFusionPolicy()
        assertEquals(1.01f, defaultPolicy.nonVndThreshold, 1e-6f)
        assertEquals(null, defaultPolicy.energyThreshold)

        val validHighNonVnd = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.15f, 0.55f, 0.45f),
            detectorDenomVnd = 200_000L,
            detectorScore = 0.86f,
            classifierProbsByDenom = mapOf(200_000L to 0.91f, 50_000L to 0.04f),
            nonVndProb = 0.90f,
            freeEnergy = -3.20f,
        )
        val highEnergyNote = validHighNonVnd.copy(
            boxNorm = RectNorm(0.60f, 0.15f, 0.92f, 0.45f),
            detectorDenomVnd = 100_000L,
            classifierProbsByDenom = mapOf(100_000L to 0.89f, 50_000L to 0.05f),
            nonVndProb = 0.05f,
            freeEnergy = -2.50f,
        )
        // With default energyThreshold == null, both notes pass (preserving #R4).
        val uncalibratedRes = tally.evaluate(listOf(validHighNonVnd, highEnergyNote))
        assertFalse(uncalibratedRes.hasRejectedNonVnd)
        assertEquals(300_000L, uncalibratedRes.totalConfirmedVnd)

        // #TRACE-20: V6_CALIBRATED enforces (1.01f, -2.8f) cleanly.
        val v6 = BanknoteFusionPolicy.V6_CALIBRATED
        assertEquals(1.01f, v6.nonVndThreshold, 1e-6f)
        assertEquals(-2.8f, v6.energyThreshold ?: 0f, 1e-6f)
        val v6Tally = BanknoteNmsTally(
            nonVndThreshold = v6.nonVndThreshold,
            energyThreshold = v6.energyThreshold,
        )
        val res = v6Tally.evaluate(listOf(validHighNonVnd, highEnergyNote))
        assertTrue(res.hasRejectedNonVnd)
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, res.outcome)
        assertEquals(200_000L, res.totalConfirmedVnd)
        assertEquals(1, res.confirmedNotes.size)
    }

    @Test
    fun bugApp13_v6CalibratedDisablesSoftmaxNonVndInFavorOfFreeEnergyEvenWithAgreement() {
        val v6 = BanknoteFusionPolicy.V6_CALIBRATED
        val agreedTally = BanknoteNmsTally(
            requireAgreement = true,
            fusionAlpha = v6.fusionAlpha,
            minConfidentScore = v6.minConfidentScore,
            marginThreshold = v6.marginThreshold,
            nonVndThreshold = v6.nonVndThreshold,
            energyThreshold = v6.energyThreshold,
        )
        // fused = 0.4 * 0.92 + 0.6 * 0.26 = 0.524f < (1 - 0.4) * 0.90 = 0.54f, and cls = 0.26f < other = 0.90f.
        // Because nonVndThreshold = 1.01f > 1.0f, softmax non_vnd is disabled and only freeEnergy (-5.0 <= -2.8) governs OOD.
        val domainShiftedRealNote = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.15f, 0.65f, 0.60f),
            detectorDenomVnd = 50_000L,
            detectorScore = 0.92f,
            classifierProbsByDenom = mapOf(50_000L to 0.26f, 20_000L to 0.02f),
            nonVndProb = 0.90f,
            freeEnergy = -5.0f,
        )
        val accepted = agreedTally.evaluate(listOf(domainShiftedRealNote))
        assertEquals(TallyOutcome.VALID_VND_SUM, accepted.outcome)
        assertFalse(accepted.hasRejectedNonVnd)
        assertEquals(50_000L, accepted.totalConfirmedVnd)
        assertEquals(1, accepted.confirmedNotes.size)

        val oodRejected = agreedTally.evaluate(listOf(domainShiftedRealNote.copy(freeEnergy = -1.0f)))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, oodRejected.outcome)
        assertTrue(oodRejected.hasRejectedNonVnd)
        assertEquals(0L, oodRejected.totalConfirmedVnd)

        // Bayes conditional P(denom | VND) normalization recovers rawCls = 0.09f with nonVndProb = 0.90f.
        val lowRawClsNote = NoteCandidate(
            boxNorm = RectNorm(0.15f, 0.20f, 0.70f, 0.65f),
            detectorDenomVnd = 500_000L,
            detectorScore = 0.85f,
            classifierProbsByDenom = mapOf(500_000L to 0.09f, 200_000L to 0.01f),
            nonVndProb = 0.90f,
            freeEnergy = -3.8f,
        )
        val bayesAccepted = agreedTally.evaluate(listOf(lowRawClsNote))
        assertEquals(TallyOutcome.VALID_VND_SUM, bayesAccepted.outcome)
        assertEquals(500_000L, bayesAccepted.totalConfirmedVnd)
        assertEquals(0, bayesAccepted.ambiguousNoteCount)
        assertFalse(bayesAccepted.hasRejectedNonVnd)
        assertEquals(1, bayesAccepted.confirmedNotes.size)
        assertTrue(bayesAccepted.confirmedNotes.single().fusedConfidence > 0.80f)
    }

    @Test
    fun rejectedNonVndCandidateCannotSuppressOverlappingValidVndNoteOrSkewOverlapWarning() {
        val v6 = BanknoteFusionPolicy.V6_CALIBRATED
        val tally = BanknoteNmsTally(
            requireAgreement = true,
            fusionAlpha = v6.fusionAlpha,
            minConfidentScore = v6.minConfidentScore,
            marginThreshold = v6.marginThreshold,
            nonVndThreshold = v6.nonVndThreshold,
            energyThreshold = v6.energyThreshold,
        )
        // Energy-rejected foreign/background box with higher fused score (0.98f) overlaps valid 500k VND note (0.88f).
        val rejectedHighScore = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.10f, 0.60f, 0.60f),
            detectorDenomVnd = 500_000L,
            detectorScore = 0.98f,
            classifierProbsByDenom = mapOf(500_000L to 0.98f, 200_000L to 0.02f),
            nonVndProb = 0.0f,
            freeEnergy = 0.5f,
        )
        val validOverlappingNote = NoteCandidate(
            boxNorm = RectNorm(0.12f, 0.12f, 0.58f, 0.58f),
            detectorDenomVnd = 500_000L,
            detectorScore = 0.86f,
            classifierProbsByDenom = mapOf(500_000L to 0.90f, 200_000L to 0.05f),
            nonVndProb = 0.05f,
            freeEnergy = -4.5f,
        )
        val result = tally.evaluate(listOf(rejectedHighScore, validOverlappingNote))
        assertEquals(TallyOutcome.VALID_VND_SUM, result.outcome)
        assertEquals(500_000L, result.totalConfirmedVnd)
        assertEquals(1, result.confirmedNotes.size)
        assertFalse(result.overlapWarning)
        assertFalse(result.hasRejectedNonVnd)

        // Separate (non-overlapping) rejected box beside valid partial-overlap valid notes must still keep separate behavior clean,
        // and rejected note overlapping valid note with IoMin >= 0.45 must NOT trigger overlapWarning between non-valid boxes.
        val separateRejected = NoteCandidate(
            boxNorm = RectNorm(0.65f, 0.65f, 0.95f, 0.95f),
            detectorDenomVnd = 100_000L,
            detectorScore = 0.95f,
            classifierProbsByDenom = mapOf(100_000L to 0.95f),
            nonVndProb = 0.0f,
            freeEnergy = 1.0f,
        )
        val secondRejectedNearValid = NoteCandidate(
            boxNorm = RectNorm(0.20f, 0.20f, 0.40f, 0.40f),
            detectorDenomVnd = 10_000L,
            detectorScore = 0.90f,
            classifierProbsByDenom = mapOf(10_000L to 0.90f),
            nonVndProb = 0.0f,
            freeEnergy = 1.0f,
        )
        val mixed = tally.evaluate(listOf(validOverlappingNote, separateRejected, secondRejectedNearValid))
        assertEquals(500_000L, mixed.totalConfirmedVnd)
        assertEquals(1, mixed.confirmedNotes.size)
        assertTrue(mixed.hasRejectedNonVnd)
        assertFalse("Rejected boxes must never cause physical VND overlapWarning", mixed.overlapWarning)
    }

    @Test
    fun detectsBorderProximityNotesWithinTwoPercentMargin() {
        val clippedLeft = NoteCandidate(
            boxNorm = RectNorm(0.01f, 0.20f, 0.45f, 0.65f),
            detectorDenomVnd = 50_000L,
            detectorScore = 0.94f,
            classifierProbsByDenom = mapOf(50_000L to 0.95f),
        )
        val clippedRes = tally.evaluate(listOf(clippedLeft))
        assertTrue(clippedRes.hasEdgeClippedNotes)

        val interior = NoteCandidate(
            boxNorm = RectNorm(0.10f, 0.15f, 0.70f, 0.80f),
            detectorDenomVnd = 50_000L,
            detectorScore = 0.94f,
            classifierProbsByDenom = mapOf(50_000L to 0.95f),
        )
        assertFalse(tally.evaluate(listOf(interior)).hasEdgeClippedNotes)
    }
}
