package com.visionassistant.domain.task.model

import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole

enum class PortabilityTier {
    TIER_1_QNN_HTP_CONTEXT_BIN,
    TIER_2_QNN_DLC_ON_DEVICE,
    TIER_3_PORTABLE_ORT_LITERT,
}

data class DeviceProfile(
    val manufacturer: String,
    val deviceModel: String,
    val socModel: String,
    val socFamilyKey: String,
    val htpArch: String,
    val totalRamMb: Int,
    val availableRamMb: Int,
    val freeDiskMb: Long,
    val supportsOpenCl: Boolean,
    val supportsHexagonCdsprpc: Boolean,
    val recommendedTier: PortabilityTier,
    val htpSmokeProbePassed: Boolean = false,
    // The VLM plugin has separate loader dependencies from the specialist graphs.
    val genieRuntimeReady: Boolean = false,
)

data class BundleVariant(
    val tier: PortabilityTier,
    val socAllowlist: List<String> = emptyList(),
    val htpGenerations: List<String> = emptyList(),
    val runtimePlugin: String,
    val computeUnit: String,
    val compressedBytes: Long,
    val unpackedBytes: Long,
)

data class BundleEntry(
    val bundleId: BundleId,
    val displayNameVi: String,
    val version: String,
    val requiredForFeatures: List<String>,
    val minRamMb: Int,
    val variants: List<BundleVariant>,
)

data class ModelDescriptor(
    val modelId: ModelRole,
    val inputWidthPx: Int = 640,
    val inputHeightPx: Int = 640,
    val classifierInputPx: Int = 0,
    val banknoteHead: BanknoteHead? = null,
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
    val minFusedConfidenceScore: Float? = null,
    val requireDenominationAgreement: Boolean = false,
    val keepOriginalCurrencyRgb: Boolean = false,
    val perClassThresholds: List<Float> = emptyList(),
    val gateMinScore: Float? = null,
    val maxClassEntropy: Float? = null,
    val oodMaxLogitThreshold: Float? = null,
    val candidateMinScore: Float? = null,
    val candidateMaxOverlapIou: Float? = null,
    val candidateMaxUnionArea: Float? = null,
    val imageMaxTokens: Int = VlmGenerationConfig.DEFAULT_IMAGE_MAX_TOKENS,
    val maxNewTokens: Int = VlmGenerationConfig.DEFAULT_MAX_PREDICT_TOKENS,
    val contextWindowTokens: Int = VlmGenerationConfig.DEFAULT_CONTEXT_WINDOW_TOKENS,
    val peakRamBudgetMb: Int = 320,
    val runtimePlugin: String = "portable_ort",
    val artifactRootPath: String = "",
    val runtimeRootPath: String = "",
    val installedTier: PortabilityTier? = null,
    val artifactFormat: String = "",
    val backendLibrary: String = "",
    val dspArch: String = "",
    val bundleVersion: String = "",
)

data class ModelCatalog(
    val schemaVersion: Int,
    val catalogRevision: String,
    val lockedVlmModelId: String = ModelRole.VISION_LANGUAGE.wireId,
    val systemSafetyPromptVi: String = "",
    val bundles: List<BundleEntry>,
    val descriptors: Map<ModelRole, ModelDescriptor> = emptyMap(),
)

enum class ProvisionStatus {
    CHECKING,
    DOWNLOADING,
    VERIFYING,
    READY,
    WIFI_REQUIRED,
    INSUFFICIENT_STORAGE,
    NETWORK_ERROR,
    INTEGRITY_ERROR,
}

data class ProvisionProgress(
    val status: ProvisionStatus,
    val percent: Int = 0,
    val requiredMb: Long = 0L,
    val availableMb: Long = 0L,
    val activeBundle: BundleId? = null,
    val downloadedMb: Long = 0L,
    val totalMb: Long = 0L,
)

data class PromptCatalog(
    val scenePrompt: String,
    val ocrPrompt: String,
    val publicSignPrompt: String,
    val vqaQuestionPrefix: String,
    val vqaAnswerPrefix: String,
    val vqaFollowUpPrefix: String,
    val visualSonarPromptTemplate: String = DEFAULT_VISUAL_SONAR_PROMPT_TEMPLATE,
) {
    fun visualSonarPrompt(targetQueryVi: String): String =
        visualSonarPromptTemplate.replace("{target}", targetQueryVi)

    companion object {
        const val DEFAULT_VISUAL_SONAR_PROMPT_TEMPLATE =
            "Trong ảnh có \"{target}\" không? Nếu có, trả lời ngắn gọn trong 1 câu nêu vị trí bên trái, ở giữa hay bên phải và vật ở gần. Nếu không thấy, nói ngắn gọn là chưa thấy trong góc này, không khẳng định vật không tồn tại."
    }
}

enum class OtaCheckStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    WIFI_REQUIRED,
    OFFLINE_FALLBACK,
    REJECTED_UNTRUSTED_OR_INCOMPATIBLE,
}

data class OtaCheckResult(
    val status: OtaCheckStatus,
    val activeVersion: String = "",
    val catalogSeq: Long = 0L,
    val messageVi: String = "",
    val catalogSha256: String = "",
) {
    val revision get() = CatalogRevision(catalogSeq, activeVersion, catalogSha256)
}

/** Identity of one signed catalog. A version string alone need not identify the same files. */
data class CatalogRevision(val sequence: Long, val version: String, val sha256: String)
