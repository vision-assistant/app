package com.visionassistant.application.mode.vqa

import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.generation.collectClauseStreamedVlm
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Serialised by WorkspaceSession. The visible transcript and the model's context window are distinct. */
class VqaSession(
    private val vlmEngine: VlmEngine,
    private val modelStore: ModelStore,
    private val frameVault: FrameBufferVault,
    private val promptCatalog: PromptCatalog,
    val gatePolicy: VisionGatePolicy = VisionGatePolicy.forMode(FeatureMode.VQA),
    timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
) {
    private val limit = timingPolicy.vqaMaxRetainedTurnsBeforeCompact.also { require(it > 0) }
    private var turns = emptyList<ConversationTurn>()
    private var nextIndex = 1

    var wasHistoryCompacted: Boolean = false
        private set
    val willCompact: Boolean get() = turns.size >= limit
    val conversationHistory: List<ConversationTurn> get() = turns.toList()
    val hasAnchoredImage: Boolean get() = frameVault.currentAnchorFrame != null

    fun replaceAnchorStaged(frameSource: FrameSource, candidateFrame: FrameBuffer): IqaReport {
        val report = frameSource.evaluateQuality(candidateFrame, gatePolicy, strictGlare = false)
        if (report.passed) acceptAnchor(candidateFrame) else candidateFrame.closeZeroFill()
        return report
    }

    internal fun acceptAnchor(frame: FrameBuffer): PhotoId {
        val photoId = frameVault.replace(frame)
        resetContext()
        return photoId
    }

    private fun prompt(
        history: List<ConversationTurn>,
        question: String,
        evidenceContextVi: String?,
    ): String {
        val contextHeader = evidenceContextVi?.trim()?.takeIf { it.isNotEmpty() }?.let {
            "Thông tin nhận diện trước đó trên ảnh này: $it\n"
        }.orEmpty()
        if (history.isEmpty()) {
            return if (contextHeader.isEmpty()) question
            else "$contextHeader${promptCatalog.vqaQuestionPrefix} $question"
        }
        val historyBlock = history.joinToString("\n") {
            "${promptCatalog.vqaQuestionPrefix} ${it.userQuestion}\n${promptCatalog.vqaAnswerPrefix} ${it.assistantAnswer}"
        }
        return "$contextHeader$historyBlock\n${promptCatalog.vqaFollowUpPrefix} $question"
    }

    fun askQuestion(questionText: String, evidenceContextVi: String? = null): Flow<TaskOutput> = flow {
        val question = questionText.trim()
        val anchor = frameVault.currentAnchorFrame
        when {
            question.isEmpty() -> emit(TaskOutput(isFinal = true, failureReason = TaskFailureReason.EMPTY_QUERY))
            anchor == null -> emit(TaskOutput(isFinal = true, failureReason = TaskFailureReason.MISSING_ANCHOR))
            else -> {
                val snapshot = turns
                val retained = snapshot.takeLast(limit - 1)
                val reduced = retained.size < snapshot.size
                val catalog = modelStore.loadCatalog()
                val descriptor = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
                val genConfig = VlmGenerationConfig.forMode(FeatureMode.VQA)
                if (!vlmEngine.load(descriptor, genConfig)) {
                    emit(TaskOutput(isFinal = true, isOfflineModelMissing = descriptor.artifactRootPath.isBlank(),
                        failureReason = TaskFailureReason.VLM_UNAVAILABLE))
                    return@flow
                }
                val tokens = genConfig.maxPredictTokens
                val stream = if (reduced || retained.isEmpty() || !vlmEngine.isKvCacheClean) {
                    vlmEngine.generateStream(
                        frame = anchor,
                        systemPromptVi = catalog.systemSafetyPromptVi,
                        userPromptVi = prompt(retained, question, evidenceContextVi),
                        resetKvCache = true,
                        maxTokensOverride = tokens,
                    )
                } else {
                    vlmEngine.continueMultiTurn(question, maxTokensOverride = tokens)
                }
                var committed = false
                try {
                    val streamed = collectClauseStreamedVlm(stream) {
                        anchor === frameVault.currentAnchorFrame && turns === snapshot
                    }
                    if (streamed.abortedExternally) return@flow
                    val answer = streamed.text
                    val cut = vlmEngine.lastGenerationTruncated
                    if (answer.isEmpty()) {
                        emit(TaskOutput(streamText = answer, isFinal = true, isPartialTruncated = cut,
                            failureReason = TaskFailureReason.NO_OUTPUT))
                        return@flow
                    }
                    turns = retained + ConversationTurn(nextIndex++, question, answer)
                    wasHistoryCompacted = wasHistoryCompacted || reduced
                    committed = !cut
                    emit(TaskOutput(streamText = answer, isFinal = true, isPartialTruncated = cut, historyCompacted = reduced))
                } finally {
                    if (!committed) vlmEngine.markKvCacheDirty()
                }
            }
        }
    }

    fun onCancelledMidDecode() {
        vlmEngine.abortGeneration()
        vlmEngine.markKvCacheDirty()
    }

    private fun resetContext() {
        nextIndex = 1
        turns = emptyList()
        wasHistoryCompacted = false
        vlmEngine.markKvCacheDirty()
    }

    fun clearSession() {
        resetContext()
        frameVault.wipeAll()
    }
}
