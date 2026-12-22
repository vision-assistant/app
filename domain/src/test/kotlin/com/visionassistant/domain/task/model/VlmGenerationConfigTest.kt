package com.visionassistant.domain.task.model

import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import org.junit.Assert.assertEquals
import org.junit.Test

class VlmGenerationConfigTest {
    @Test
    fun greedyWithRepetitionPenaltyIsSharedByColdStartAndEveryMode() {
        val legacy = ModelDescriptor(ModelRole.VISION_LANGUAGE, contextWindowTokens = 2048)
        val startup = listOf(VlmGenerationConfig(), VlmGenerationConfig.forDescriptor(legacy))
        for (config in startup + FeatureMode.entries.map(VlmGenerationConfig::forMode)) {
            assertEquals(4096, config.contextWindowTokens)
            assertEquals(512, config.imageMaxTokens)
            assertEquals(0f, config.temperature, 0f)
            assertEquals(1, config.topK)
            assertEquals(1f, config.topP, 0f)
            assertEquals(1.05f, config.repetitionPenalty, 1e-4f)
            assertEquals(42, config.seed)
        }
    }

    @Test
    fun largerContextDoesNotIncreaseProductOutputLimits() {
        assertEquals(192, VlmGenerationConfig().maxPredictTokens)
        assertEquals(160, VlmGenerationConfig.forMode(FeatureMode.SCENE).maxPredictTokens)
        assertEquals(160, VlmGenerationConfig.forMode(FeatureMode.VQA).maxPredictTokens)
        assertEquals(224, VlmGenerationConfig.forMode(FeatureMode.OCR).maxPredictTokens)
        assertEquals(64, VlmGenerationConfig.forMode(FeatureMode.TRAFFIC_SIGN).maxPredictTokens)
    }
}
