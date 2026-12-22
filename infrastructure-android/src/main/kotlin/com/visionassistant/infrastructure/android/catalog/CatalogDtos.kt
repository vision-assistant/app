package com.visionassistant.infrastructure.android.catalog

import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.BundleEntry
import com.visionassistant.domain.task.model.BundleVariant
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class BundleVariantDto(
    val tier: PortabilityTier,
    val socAllowlist: List<String> = emptyList(),
    val htpGenerations: List<String> = emptyList(),
    val runtimePlugin: String,
    val computeUnit: String,
    val compressedBytes: Long,
    val unpackedBytes: Long,
) {
    fun toDomain(): BundleVariant = BundleVariant(
        tier = tier,
        socAllowlist = socAllowlist,
        htpGenerations = htpGenerations,
        runtimePlugin = runtimePlugin,
        computeUnit = computeUnit,
        compressedBytes = compressedBytes,
        unpackedBytes = unpackedBytes,
    )
}

@Serializable
internal data class BundleEntryDto(
    val bundleId: String,
    val displayNameVi: String,
    val version: String,
    val requiredForFeatures: List<String>,
    val minRamMb: Int,
    val variants: List<BundleVariantDto>,
) {
    fun toDomain(): BundleEntry? {
        val typedId = BundleId.fromWireId(bundleId) ?: return null
        return BundleEntry(
            bundleId = typedId,
            displayNameVi = displayNameVi,
            version = version,
            requiredForFeatures = requiredForFeatures,
            minRamMb = minRamMb,
            variants = variants.map { it.toDomain() },
        )
    }
}

@Serializable
internal data class ModelDescriptorDto(
    val modelId: String,
    val inputWidthPx: Int = 640,
    val inputHeightPx: Int = 640,
    val classifierInputPx: Int = 0,
    val tensorLayout: String = "NCHW",
    val resizePolicy: String = "LETTERBOX",
    val padValueRgb8: Int = 114,
    val normScale: Float = 1f / 255f,
    val normMeanRgb: List<Float> = listOf(0f, 0f, 0f),
    val normStdRgb: List<Float> = listOf(1f, 1f, 1f),
    val minConfidenceScore: Float = 0.35f,
    val classAwareNmsIou: Float = 0.45f,
    val classAgnosticNmsIou: Float = 0.60f,
    val maxDetections: Int = 30,
    val fusionAlpha: Float = 0.40f,
    val uncertainMarginThreshold: Float = 0.16f,
    val containmentIouMax: Float = 0.50f,
    val nonVndThreshold: Float = 1.01f,
    val energyThreshold: Float? = null,
    val gateMinScore: Float? = null,
    val maxClassEntropy: Float? = null,
    val oodMaxLogitThreshold: Float? = null,
    val candidateMinScore: Float? = null,
    val candidateMaxOverlapIou: Float? = null,
    val candidateMaxUnionArea: Float? = null,
    val banknoteHead: String? = null,
    val requireDenominationAgreement: Boolean = false,
    val keepOriginalCurrencyRgb: Boolean = false,
    val minFusedConfidenceScore: Float? = null,
    val perClassThresholds: List<Float> = emptyList(),
    val maxNewTokens: Int = 192,
    val contextWindowTokens: Int = VlmGenerationConfig.DEFAULT_CONTEXT_WINDOW_TOKENS,
    val imageMaxTokens: Int = VlmGenerationConfig.DEFAULT_IMAGE_MAX_TOKENS,
    val peakRamBudgetMb: Int = 320,
    val runtimePlugin: String = "portable_ort",
) {
    fun toDomain(typedId: ModelRole): ModelDescriptor {
        val parsedBanknoteHead = banknoteHead?.let(BanknoteHead::valueOf)
        return ModelDescriptor(
            modelId = typedId,
            inputWidthPx = inputWidthPx,
            inputHeightPx = inputHeightPx,
            classifierInputPx = classifierInputPx,
            tensorLayout = tensorLayout,
            resizePolicy = resizePolicy,
            padValueRgb8 = padValueRgb8,
            normScale = normScale,
            normMeanRgb = normMeanRgb,
            normStdRgb = normStdRgb,
            minConfidenceScore = minConfidenceScore,
            classAwareNmsIou = classAwareNmsIou,
            classAgnosticNmsIou = classAgnosticNmsIou,
            maxDetections = maxDetections,
            fusionAlpha = fusionAlpha,
            uncertainMarginThreshold = uncertainMarginThreshold,
            containmentIouMax = containmentIouMax,
            nonVndThreshold = nonVndThreshold,
            energyThreshold = if (parsedBanknoteHead == BanknoteHead.VND_LEXICAL) null else energyThreshold,
            gateMinScore = gateMinScore,
            maxClassEntropy = maxClassEntropy,
            oodMaxLogitThreshold = oodMaxLogitThreshold,
            candidateMinScore = candidateMinScore,
            candidateMaxOverlapIou = candidateMaxOverlapIou,
            candidateMaxUnionArea = candidateMaxUnionArea,
            banknoteHead = parsedBanknoteHead,
            requireDenominationAgreement = requireDenominationAgreement,
            keepOriginalCurrencyRgb = keepOriginalCurrencyRgb,
            minFusedConfidenceScore = minFusedConfidenceScore,
            perClassThresholds = perClassThresholds,
            maxNewTokens = maxNewTokens,
            contextWindowTokens = contextWindowTokens,
            imageMaxTokens = imageMaxTokens,
            peakRamBudgetMb = peakRamBudgetMb,
            runtimePlugin = runtimePlugin,
        )
    }
}

@Serializable
internal data class ModelCatalogDto(
    val schemaVersion: Int,
    val catalogRevision: String,
    val lockedVlmModelId: String = ModelRole.VISION_LANGUAGE.wireId,
    val systemSafetyPromptVi: String = "",
    val bundles: List<BundleEntryDto>,
    val defaultDescriptors: Map<String, ModelDescriptorDto> = emptyMap(),
) {
    fun toDomain(): ModelCatalog = ModelCatalog(
        schemaVersion = schemaVersion,
        catalogRevision = catalogRevision,
        lockedVlmModelId = lockedVlmModelId,
        systemSafetyPromptVi = systemSafetyPromptVi,
        bundles = bundles.mapNotNull { it.toDomain() },
        descriptors = defaultDescriptors.mapNotNull { (key, dto) ->
            ModelRole.fromWireId(key)?.let { it to dto.toDomain(it) }
        }.toMap(),
    )
}

@Serializable
internal data class SignEntryDto(
    val classId: Int,
    val enKey: String,
    @SerialName("qcvnCode") val standardCode: String,
    val categoryVi: String,
    val titleVi: String,
    val guidanceVi: String,
    val blockedSafetyClass: Boolean = false,
) {
    fun toDomain(): SignEntry = SignEntry(
        classId = classId,
        enKey = enKey,
        standardCode = standardCode,
        categoryVi = categoryVi,
        titleVi = titleVi,
        guidanceVi = guidanceVi,
        blockedSafetyClass = blockedSafetyClass,
    )
}

@Serializable
internal data class CocoEntryDto(
    val classId: Int,
    val enLabel: String,
    val primaryVi: String,
    val synonymsVi: List<String>,
) {
    fun toDomain(): CocoEntry = CocoEntry(
        classId = classId,
        enLabel = enLabel,
        primaryVi = primaryVi,
        synonymsVi = synonymsVi,
    )
}

@Serializable
internal data class PromptCatalogDto(
    val scenePrompt: String,
    val ocrPrompt: String,
    val publicSignPrompt: String,
    val vqaQuestionPrefix: String,
    val vqaAnswerPrefix: String,
    val vqaFollowUpPrefix: String,
    val visualSonarPromptTemplate: String = PromptCatalog.DEFAULT_VISUAL_SONAR_PROMPT_TEMPLATE,
) {
    fun toDomain(): PromptCatalog = PromptCatalog(
        scenePrompt = scenePrompt,
        ocrPrompt = ocrPrompt,
        publicSignPrompt = publicSignPrompt,
        vqaQuestionPrefix = vqaQuestionPrefix,
        vqaAnswerPrefix = vqaAnswerPrefix,
        vqaFollowUpPrefix = vqaFollowUpPrefix,
        visualSonarPromptTemplate = visualSonarPromptTemplate,
    )
}
