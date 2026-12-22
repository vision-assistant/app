package com.visionassistant.domain.currency

import com.visionassistant.domain.vision.RectNorm

data class NoteCandidate(
    val boxNorm: RectNorm,
    val detectorDenomVnd: Long,
    val detectorScore: Float,
    val classifierProbsByDenom: Map<Long, Float> = emptyMap(),
    /** Absent on the nine-class release. It is not evidence of a zero rejection probability. */
    val nonVndProb: Float? = null,
    val freeEnergy: Float = 0f,
)
