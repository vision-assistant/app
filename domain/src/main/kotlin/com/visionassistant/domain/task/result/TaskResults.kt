package com.visionassistant.domain.task.result

import com.visionassistant.domain.sign.TrafficSignMatch
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm

/** Only typed findings from the current accepted frame can be reused by a follow-up. */
sealed interface PhotoEvidence

sealed interface SignResult : PhotoEvidence {
    data class RoadSignsDetected(
        val signs: List<TrafficSignMatch>,
        val extraSignDescription: String? = null,
        val isPartialTruncated: Boolean = false,
        val hasEdgeClippedSigns: Boolean = false,
    ) : SignResult
    data object SafetyLightBlocked : SignResult
    data class PublicSignDescription(
        val text: String,
        val isPartialTruncated: Boolean = false,
    ) : SignResult
    data object ModelMissing : SignResult
    data object NoSignDetected : SignResult
}

data class DenominationCount(
    val denominationVnd: Long,
    val count: Int,
)

data class ValidatedBanknote(
    val denominationVnd: Long,
    val fusedConfidence: Float,
    val boxNorm: RectNorm,
)

enum class TallyOutcome {
    VALID_VND_SUM,
    PARTIAL_SUM_WITH_WARNING,
    UNDETERMINED_NO_ZERO_SUM,
}

data class CurrencyResult(
    val outcome: TallyOutcome,
    val totalConfirmedVnd: Long,
    val confirmedNotes: List<ValidatedBanknote>,
    val denominationCounts: List<DenominationCount>,
    val ambiguousNoteCount: Int,
    val overlapWarning: Boolean = false,
    val hasRejectedNonVnd: Boolean = false,
    val requiresVndInput: Boolean = false,
    val isOfflineModelMissing: Boolean = false,
    val hasEdgeClippedNotes: Boolean = false,
) : PhotoEvidence

data class TaskOutput(
    val streamText: String = "",
    val latestClauseForTts: String? = null,
    val isFinal: Boolean = false,
    val isPartialTruncated: Boolean = false,
    val isOfflineModelMissing: Boolean = false,
    val historyCompacted: Boolean = false,
    val isWaitingForSecondaryVlm: Boolean = false,
    val secondaryVlmEmpty: Boolean = false,
    val failureReason: TaskFailureReason? = null,
    val detections: List<DetectionBox> = emptyList(),
    val signResult: SignResult? = null,
    val currencyResult: CurrencyResult? = null,
) {
    val evidence: PhotoEvidence? get() = currencyResult ?: signResult
    val needsCaution: Boolean get() = isPartialTruncated || failureReason != null ||
        currencyResult?.let { it.requiresVndInput || it.outcome != TallyOutcome.VALID_VND_SUM } == true ||
        signResult == SignResult.NoSignDetected || signResult == SignResult.SafetyLightBlocked ||
        signResult == SignResult.ModelMissing
}
