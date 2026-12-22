package com.visionassistant.domain.currency

import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.DenominationCount
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.task.result.ValidatedBanknote
import com.visionassistant.domain.vision.RectNorm

class BanknoteNmsTally(
    private val agnosticIouMax: Float = defaults.agnosticIouMax,
    private val containmentIouMax: Float = defaults.containmentIouMax,
    // Share of the smaller surviving box occluded by another retained box.
    private val partialOverlapWarnIoMin: Float = defaults.partialOverlapWarnIoMin,
    private val requireAgreement: Boolean = defaults.requireDenominationAgreement,
    private val requiresVndInput: Boolean = defaults.requiresVndInput,
    private val fusionAlpha: Float = defaults.fusionAlpha,
    private val minConfidentScore: Float = defaults.minConfidentScore,
    private val marginThreshold: Float = defaults.marginThreshold,
    private val nonVndThreshold: Float = defaults.nonVndThreshold,
    private val energyThreshold: Float? = defaults.energyThreshold,
) {
    companion object {
        private val defaults = BanknoteFusionPolicy()

        fun forModel(desc: ModelDescriptor): BanknoteNmsTally {
            val policy = BanknoteFusionPolicy.fromDescriptor(desc)
            return BanknoteNmsTally(
                agnosticIouMax = policy.agnosticIouMax,
                containmentIouMax = policy.containmentIouMax,
                partialOverlapWarnIoMin = policy.partialOverlapWarnIoMin,
                requireAgreement = policy.requireDenominationAgreement,
                requiresVndInput = policy.requiresVndInput,
                fusionAlpha = policy.fusionAlpha,
                minConfidentScore = policy.minConfidentScore,
                marginThreshold = policy.marginThreshold,
                nonVndThreshold = policy.nonVndThreshold,
                energyThreshold = policy.energyThreshold,
            )
        }

        val CANONICAL_VND_DENOMINATIONS: Set<Long> = setOf(
            1_000L, 2_000L, 5_000L, 10_000L, 20_000L, 50_000L, 100_000L, 200_000L, 500_000L
        )
    }

    private data class ScoredPhysicalNote(
        val boxNorm: RectNorm,
        val bestDenomVnd: Long,
        val bestFusedScore: Float,
        val marginOverRunnerUp: Float,
        val isNonVndRejected: Boolean,
        val headsAgree: Boolean,
    )

    fun evaluate(
        candidates: List<NoteCandidate>,
        hasExcludedInput: Boolean = false,
    ): CurrencyResult {
        if (hasExcludedInput || candidates.isEmpty()) {
            return CurrencyResult(
                outcome = TallyOutcome.UNDETERMINED_NO_ZERO_SUM,
                requiresVndInput = requiresVndInput,
                totalConfirmedVnd = 0L,
                confirmedNotes = emptyList(),
                denominationCounts = emptyList(),
                ambiguousNoteCount = 0,
                hasRejectedNonVnd = hasExcludedInput,
            )
        }

        val scored = scoreCandidates(candidates)
        val (uniqueNotes, hasHeavyPartialOverlap) = deduplicatePhysicalNotes(scored)
        val hasEdgeClipped = uniqueNotes.any { !it.isNonVndRejected && it.boxNorm.touchesBorder() }

        val confirmed = mutableListOf<ValidatedBanknote>()
        var ambiguousCount = 0
        var nonVndRejectedCount = 0
        for (note in uniqueNotes) {
            if (note.isNonVndRejected) {
                nonVndRejectedCount++
                continue
            }
            val confident = (!requireAgreement || note.headsAgree) && note.bestFusedScore >= minConfidentScore &&
                note.marginOverRunnerUp >= marginThreshold &&
                note.bestDenomVnd in CANONICAL_VND_DENOMINATIONS
            if (confident) {
                confirmed.add(ValidatedBanknote(note.bestDenomVnd, note.bestFusedScore, note.boxNorm))
            } else {
                ambiguousCount++
            }
        }
        // Overlap is a warning about the retained boxes, never evidence of an additional note.

        if (confirmed.isEmpty()) {
            return CurrencyResult(
                outcome = TallyOutcome.UNDETERMINED_NO_ZERO_SUM,
                requiresVndInput = requiresVndInput,
                totalConfirmedVnd = 0L,
                confirmedNotes = emptyList(),
                denominationCounts = emptyList(),
                ambiguousNoteCount = ambiguousCount,
                hasRejectedNonVnd = nonVndRejectedCount > 0,
                hasEdgeClippedNotes = hasEdgeClipped,
            )
        }

        val totalVnd = confirmed.fold(0L) { acc, note -> acc + note.denominationVnd }
        val denominationCounts = confirmed
            .groupBy { it.denominationVnd }
            .entries
            .sortedByDescending { it.key }
            .map { DenominationCount(denominationVnd = it.key, count = it.value.size) }

        val outcome = if (ambiguousCount > 0 || hasHeavyPartialOverlap || nonVndRejectedCount > 0) {
            TallyOutcome.PARTIAL_SUM_WITH_WARNING
        } else {
            TallyOutcome.VALID_VND_SUM
        }

        return CurrencyResult(
            outcome = outcome,
            requiresVndInput = requiresVndInput,
            totalConfirmedVnd = totalVnd,
            confirmedNotes = confirmed,
            denominationCounts = denominationCounts,
            ambiguousNoteCount = ambiguousCount,
            overlapWarning = hasHeavyPartialOverlap,
            hasRejectedNonVnd = nonVndRejectedCount > 0,
            hasEdgeClippedNotes = hasEdgeClipped,
        )
    }

    private fun scoreCandidates(candidates: List<NoteCandidate>): List<ScoredPhysicalNote> {
        val useSoftmaxNonVnd = nonVndThreshold <= 1.0f
        return candidates.mapNotNull { cand ->
            val other = cand.nonVndProb
            val normalizeBayesVnd = !useSoftmaxNonVnd && other != null
            val vndProbSum = if (normalizeBayesVnd) {
                CANONICAL_VND_DENOMINATIONS.sumOf { (cand.classifierProbsByDenom[it] ?: 0f).toDouble() }.toFloat()
            } else {
                1f
            }
            val denomScores = CANONICAL_VND_DENOMINATIONS.map { denom ->
                val detPart = if (cand.detectorDenomVnd == denom) cand.detectorScore else 0f
                val rawClsPart = cand.classifierProbsByDenom[denom] ?: 0f
                val clsPart = if (normalizeBayesVnd && vndProbSum > 1e-6f) rawClsPart / vndProbSum else rawClsPart
                val fused = if (cand.classifierProbsByDenom.isEmpty()) {
                    detPart
                } else {
                    fusionAlpha * detPart + (1f - fusionAlpha) * clsPart
                }
                denom to fused
            }.sortedByDescending { it.second }

            val top = denomScores.firstOrNull() ?: return@mapNotNull null
            val second = denomScores.getOrNull(1)?.second ?: 0f
            val et = energyThreshold
            val energyRejected = et != null && cand.freeEnergy > et
            val nonVndRejected = !requiresVndInput && (energyRejected ||
                (useSoftmaxNonVnd && other != null && (other >= nonVndThreshold ||
                    (cand.classifierProbsByDenom.isNotEmpty() && (1f - fusionAlpha) * other > top.second))))
            val cls = cand.classifierProbsByDenom[cand.detectorDenomVnd]
            val agrees = cls != null && cls > 0f && (!useSoftmaxNonVnd || other == null || cls > other) &&
                cand.classifierProbsByDenom.none { (value, score) -> value != cand.detectorDenomVnd && score >= cls }
            ScoredPhysicalNote(
                headsAgree = agrees,
                boxNorm = cand.boxNorm,
                bestDenomVnd = top.first,
                bestFusedScore = top.second,
                marginOverRunnerUp = top.second - second,
                isNonVndRejected = nonVndRejected,
            )
        }.sortedWith(
            compareBy<ScoredPhysicalNote> { it.isNonVndRejected }
                .thenByDescending { it.bestFusedScore },
        )
    }

    private fun deduplicatePhysicalNotes(
        scored: List<ScoredPhysicalNote>,
    ): Pair<List<ScoredPhysicalNote>, Boolean> {
        val uniqueNotes = mutableListOf<ScoredPhysicalNote>()
        var hasHeavyPartialOverlap = false
        for (item in scored) {
            var duplicate = false
            for (kept in uniqueNotes) {
                val iou = item.boxNorm.iouWith(kept.boxNorm)
                val ioMin = item.boxNorm.ioMinWith(kept.boxNorm)
                if (iou > agnosticIouMax || ioMin > containmentIouMax) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) {
                if (!item.isNonVndRejected &&
                    uniqueNotes.any { !it.isNonVndRejected && it.boxNorm.ioMinWith(item.boxNorm) >= partialOverlapWarnIoMin }
                ) {
                    hasHeavyPartialOverlap = true
                }
                uniqueNotes.add(item)
            }
        }
        return uniqueNotes to hasHeavyPartialOverlap
    }
}
