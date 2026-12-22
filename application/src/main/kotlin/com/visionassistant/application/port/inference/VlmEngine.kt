package com.visionassistant.application.port.inference

import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.VlmEnhanceMode
import kotlinx.coroutines.flow.Flow

interface VlmEngine {
    val isLoaded: Boolean
    val isKvCacheClean: Boolean
    val lastGenerationTruncated: Boolean
    suspend fun load(descriptor: ModelDescriptor): Boolean
    suspend fun load(descriptor: ModelDescriptor, generationConfig: VlmGenerationConfig): Boolean =
        load(
            descriptor.copy(
                imageMaxTokens = generationConfig.imageMaxTokens,
                contextWindowTokens = generationConfig.contextWindowTokens,
            )
        )
    suspend fun unload()
    fun markKvCacheDirty()
    fun generateStream(
        frame: FrameBuffer,
        systemPromptVi: String,
        userPromptVi: String,
        resetKvCache: Boolean,
        maxTokensOverride: Int? = null,
        enhanceMode: Int = VlmEnhanceMode.ENHANCE_NONE,
    ): Flow<String>
    fun continueMultiTurn(
        followUpQuestionVi: String,
        maxTokensOverride: Int? = null,
    ): Flow<String>
    fun abortGeneration()
}
