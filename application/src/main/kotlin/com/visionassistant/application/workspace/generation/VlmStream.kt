package com.visionassistant.application.workspace.generation

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.speech.VietnameseClauseSplitter
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

internal data class StreamedVlmResult(
    val text: String,
    val abortedExternally: Boolean,
)

/**
 * Both native decoders withhold cyclic tails before they reach the append-only stream.
 * Preserve all delivered text, including identical invoice lines. A splitter can emit
 * several clauses for a single token, or one clause spanning many tokens.
 */
internal suspend fun FlowCollector<TaskOutput>.collectClauseStreamedVlm(
    rawStream: Flow<String>,
    emitClauses: Boolean = true,
    emitPartialUi: Boolean = false,
    shouldContinue: () -> Boolean = { true },
): StreamedVlmResult {
    val acc = StringBuilder()
    val splitter = VietnameseClauseSplitter(adaptiveTwoGear = true)
    var aborted = false
    rawStream.collect { part ->
        if (aborted || !shouldContinue()) {
            aborted = true
            return@collect
        }
        if (part.isEmpty()) return@collect
        acc.append(part)
        val clauses = splitter.append(part)
        if (clauses.isNotEmpty() && emitClauses) {
            val snapshot = acc.toString().trim()
            for (clause in clauses) {
                emit(TaskOutput(streamText = snapshot, latestClauseForTts = clause, isFinal = false))
            }
        } else if (emitPartialUi) {
            val snapshot = acc.toString().trim()
            if (snapshot.isNotEmpty()) {
                emit(TaskOutput(streamText = snapshot, latestClauseForTts = null, isFinal = false))
            }
        }
    }
    currentCoroutineContext().ensureActive()
    if (aborted || !shouldContinue()) {
        return StreamedVlmResult(text = "", abortedExternally = true)
    }
    val answer = acc.toString().trim()
    if (answer.isNotEmpty() && emitClauses) {
        for (tailClause in splitter.finish()) {
            emit(TaskOutput(streamText = answer, latestClauseForTts = tailClause, isFinal = false))
        }
    }
    return StreamedVlmResult(text = answer, abortedExternally = false)
}

internal fun streamVlmSingleShot(
    vlmEngine: VlmEngine,
    modelStore: ModelStore,
    frame: FrameBuffer,
    promptVi: String,
    mode: FeatureMode,
): Flow<TaskOutput> = flow {
    val catalog = modelStore.loadCatalog()
    val desc = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
    val genConfig = VlmGenerationConfig.forMode(mode)
    val ready = vlmEngine.load(desc, genConfig)
    if (!ready) {
        emit(TaskOutput(isFinal = true, isOfflineModelMissing = desc.artifactRootPath.isBlank(), failureReason = TaskFailureReason.VLM_UNAVAILABLE))
        return@flow
    }

    val rawStream = vlmEngine.generateStream(
        frame = frame,
        systemPromptVi = catalog.systemSafetyPromptVi,
        userPromptVi = promptVi,
        resetKvCache = true,
        maxTokensOverride = genConfig.maxPredictTokens,
    )
    val text = collectClauseStreamedVlm(rawStream, emitPartialUi = mode == FeatureMode.OCR).text

    emit(
        TaskOutput(
            streamText = text,
            latestClauseForTts = null,
            isFinal = true,
            isPartialTruncated = vlmEngine.lastGenerationTruncated,
            failureReason = if (text.isBlank()) TaskFailureReason.NO_OUTPUT else null,
        )
    )
}
