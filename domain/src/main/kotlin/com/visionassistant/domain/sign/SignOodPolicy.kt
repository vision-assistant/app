package com.visionassistant.domain.sign

import com.visionassistant.domain.task.model.ModelDescriptor

// S25-calibrated OOD sign rejection & VLM ROI gate defaults: maxClassEntropy = 0.40, oodMaxLogitThreshold = 0.35 (in model_catalog.json).
data class SignOodPolicy(
    val perClassThresholds: List<Float> = emptyList(),
    val gateMinScore: Float = 0.0f,
    val maxClassEntropy: Float = Float.NaN,
    val oodMaxLogitThreshold: Float = Float.NaN,
    val nmsIouThreshold: Float = 0.45f,
    val marginThreshold: Float = 0.15f,
    val candidateMinScore: Float = 0.25f,
    val candidateMaxOverlapIou: Float = 0.30f,
    val candidateMaxUnionArea: Float = 0.65f,
) {
    companion object {
        fun fromDescriptor(desc: ModelDescriptor): SignOodPolicy = SignOodPolicy(
            perClassThresholds = desc.perClassThresholds,
            gateMinScore = desc.gateMinScore ?: 0.0f,
            maxClassEntropy = desc.maxClassEntropy ?: Float.NaN,
            oodMaxLogitThreshold = desc.oodMaxLogitThreshold ?: Float.NaN,
            nmsIouThreshold = desc.classAwareNmsIou,
            marginThreshold = desc.uncertainMarginThreshold,
            candidateMinScore = desc.candidateMinScore ?: 0.25f,
            candidateMaxOverlapIou = desc.candidateMaxOverlapIou ?: 0.30f,
            candidateMaxUnionArea = desc.candidateMaxUnionArea ?: 0.65f,
        )
    }
}
