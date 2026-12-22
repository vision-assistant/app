package com.visionassistant.domain.currency

import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.model.ModelDescriptor

data class BanknoteFusionPolicy(
    val agnosticIouMax: Float = 0.45f,
    val containmentIouMax: Float = 0.50f,
    val partialOverlapWarnIoMin: Float = 0.32f,
    val fusionAlpha: Float = 0.40f,
    val minConfidentScore: Float = 0.52f,
    val marginThreshold: Float = 0.16f,
    val nonVndThreshold: Float = 1.01f,
    val energyThreshold: Float? = null,
    val requireDenominationAgreement: Boolean = false,
    val keepOriginalCurrencyRgb: Boolean = true,
    val requiresVndInput: Boolean = false,
) {
    companion object {
        // S25-calibrated Free-Energy & fusion cutoffs: V6_ENERGY_THRESHOLD = -2.8f, nonVndThreshold = 1.01f.
        const val V6_NON_VND_THRESHOLD: Float = 1.01f
        const val V6_ENERGY_THRESHOLD: Float = -2.8f

        val V6_CALIBRATED: BanknoteFusionPolicy = BanknoteFusionPolicy(
            nonVndThreshold = V6_NON_VND_THRESHOLD,
            energyThreshold = V6_ENERGY_THRESHOLD,
        )

        fun fromDescriptor(desc: ModelDescriptor): BanknoteFusionPolicy = BanknoteFusionPolicy(
            agnosticIouMax = desc.classAgnosticNmsIou,
            containmentIouMax = desc.containmentIouMax,
            fusionAlpha = desc.fusionAlpha,
            minConfidentScore = desc.minFusedConfidenceScore ?: desc.minConfidenceScore.coerceAtLeast(0.50f),
            marginThreshold = desc.uncertainMarginThreshold,
            nonVndThreshold = desc.nonVndThreshold,
            energyThreshold = if (desc.banknoteHead == BanknoteHead.VND_LEXICAL) null else desc.energyThreshold,
            requireDenominationAgreement = desc.requireDenominationAgreement,
            keepOriginalCurrencyRgb = desc.keepOriginalCurrencyRgb,
            requiresVndInput = desc.banknoteHead?.hasRejection == false,
        )
    }
}
