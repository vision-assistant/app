package com.visionassistant.domain.task.model

import com.visionassistant.domain.task.FeatureMode

data class VlmGenerationConfig(
    val imageMaxTokens: Int = DEFAULT_IMAGE_MAX_TOKENS,
    val maxPredictTokens: Int = DEFAULT_MAX_PREDICT_TOKENS,
    val contextWindowTokens: Int = DEFAULT_CONTEXT_WINDOW_TOKENS,
    val temperature: Float = 0.0f,
    val topP: Float = 1.0f,
    val topK: Int = 1,
    val repetitionPenalty: Float = DEFAULT_REPETITION_PENALTY,
    val seed: Int = 42,
) {
    companion object {
        const val DEFAULT_IMAGE_MAX_TOKENS = 512
        const val DEFAULT_MAX_PREDICT_TOKENS = 192
        const val DEFAULT_CONTEXT_WINDOW_TOKENS = 4096
        const val DEFAULT_REPETITION_PENALTY = 1.05f

        // Older signed catalogs describe a smaller window. Startup smoke and user requests
        // must open the same context, without changing the catalog or the task's token budget.
        fun forDescriptor(descriptor: ModelDescriptor): VlmGenerationConfig = VlmGenerationConfig(
            imageMaxTokens = descriptor.imageMaxTokens,
            maxPredictTokens = descriptor.maxNewTokens,
        )

        fun forMode(mode: FeatureMode): VlmGenerationConfig = VlmGenerationConfig(
            imageMaxTokens = DEFAULT_IMAGE_MAX_TOKENS,
            maxPredictTokens = mode.maxNewTokens.takeIf { it > 0 } ?: DEFAULT_MAX_PREDICT_TOKENS,
            contextWindowTokens = DEFAULT_CONTEXT_WINDOW_TOKENS,
        )
    }
}
