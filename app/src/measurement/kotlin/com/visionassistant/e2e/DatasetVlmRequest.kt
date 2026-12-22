package com.visionassistant.e2e

import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.flow.toList

internal data class DatasetVlmRequest(
    val mode: FeatureMode,
    val question: String,
    val prompt: String,
    val tokenLimit: Int,
) {
    private fun userPrompt(catalog: PromptCatalog) = when (mode) {
        FeatureMode.OCR -> prompt.ifBlank { catalog.ocrPrompt }
        FeatureMode.VQA -> if (question.isNotBlank()) "${catalog.vqaQuestionPrefix} $question" else catalog.scenePrompt
        FeatureMode.SCENE -> prompt.ifBlank { catalog.scenePrompt }
        else -> error("Not a VLM dataset row: $mode")
    }

    suspend fun execute(
        engine: VlmEngine,
        descriptor: ModelDescriptor,
        frame: FrameBuffer,
        catalog: PromptCatalog,
        systemPrompt: String,
    ): Generation? {
        val config = VlmGenerationConfig.forMode(mode)
        // The adapter owns graph reuse. Always apply the policy for this row, including on a warm graph.
        if (!engine.load(descriptor, config)) return null
        val user = userPrompt(catalog)
        val limit = tokenLimit.takeIf { it > 0 } ?: config.maxPredictTokens
        val start = System.nanoTime()
        val chunks = engine.generateStream(frame, systemPrompt, user, resetKvCache = true,
            maxTokensOverride = limit).toList()
        val elapsed = nanosToMs(System.nanoTime() - start)
        return Generation(chunks.joinToString("").trim(), elapsed, chunks.size, engine.lastGenerationTruncated)
    }

    data class Generation(val text: String, val ms: Double, val chunks: Int, val truncated: Boolean)
}
