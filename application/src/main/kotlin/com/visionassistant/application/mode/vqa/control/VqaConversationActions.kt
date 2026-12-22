package com.visionassistant.application.mode.vqa.control

import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.generation.EvidencePromptFormatter
import com.visionassistant.application.workspace.session.ConversationRuntime
import com.visionassistant.application.workspace.session.transition.ConversationTransitions
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CoroutineScope

/** Coordinates VQA photo handoff, multi-turn submission and retries. */
internal class VqaConversationActions(
    private val scope: CoroutineScope,
    private val ui: ConversationTransitions,
    private val runtime: ConversationRuntime,
    private val audio: AudioActions,
    private val timing: () -> SessionTimingPolicy,
    private val scheduleProcessingCue: (Long) -> Unit,
    private val cancelProcessingCue: () -> Unit,
    private val onFail: (TaskFailureReason) -> Unit,
) {
    private val state get() = ui.current
    private val sessions get() = runtime.sessions
    private val vibrate get() = state.settings.preferences.hapticFeedback
    private val conversation get() = runtime.conversation

    fun askThisImage(previousApproved: Boolean = false) {
        val source = ui.session ?: return
        val photoId = source.photoId ?: return
        if (!source.resultPhotoVisible || !source.canReadResult || !runtime.owns(photoId) ||
            !state.setup.ready || state.recording || sessions.isBusy || sessions.recovering) return
        if (source.previousResult && !previousApproved) {
            runtime.speech.stopPlayback()
            return ui.dialog(Prompt.AskPrevious)
        }
        // This is a transfer inside one photo session.
        cancelProcessingCue()
        sessions.cancelAndBumpEpoch()
        audio.cancel()
        ui.transfer(source, photoId)
        sessions.prewarmVlmInBackground(scope, runtime.models, FeatureMode.VQA)
        if (state.currentGuide == null && !state.settings.preferences.showGuides) {
            audio.feedback(
                if (source.previousResult) "Bạn đang hỏi trên ảnh trước."
                else "Ảnh đã sẵn sàng. Hãy nói hoặc gõ câu hỏi.",
            )
        }
    }

    /** A lock or Android stop closes a result which was not handed to VQA. The F2 lifetime remains unchanged. */
    fun expireUnclaimedResult(): Boolean {
        val session = ui.session ?: return false
        if (session.asking || session.finder || session.photoId == null) return false
        conversation.clearSession()
        ui.discard()
        return true
    }

    private fun explainInput(message: String) {
        ui.note(message, Tone.WARNING)
        audio.feedback(message)
    }

    fun ask(session: Workspace, draft: String) {
        if (!session.chatVisible) return explainInput("Hãy chụp ảnh trước khi hỏi.")
        if (draft.isEmpty()) return explainInput(Instructions.failure(TaskFailureReason.EMPTY_QUERY))
        startQuestion(session, draft, keepDraft = false)
    }

    fun retryQuestion() {
        val session = ui.session ?: return
        val question = session.conversation.failedQuestion ?: return
        if (!session.chatVisible || session.busy || state.recording || sessions.isBusy || sessions.recovering) return
        startQuestion(session, question, keepDraft = true)
    }

    private fun startQuestion(session: Workspace, draft: String, keepDraft: Boolean) {
        audio.cancel()
        val opId = ui.nextOperation()
        ui.begin(opId, draft, keepDraft)
        val evidenceContext = session.evidence?.let(EvidencePromptFormatter::format)
        scheduleProcessingCue(opId)
        val vqaJob = sessions.askVqaTurn(
            scope,
            conversation,
            draft,
            vibrate,
            onPartialUpdate = { result ->
                if (result.isFinal) {
                    finishAnswer(draft, result)
                } else {
                    if (!result.latestClauseForTts.isNullOrBlank()) cancelProcessingCue()
                    // Non-OCR VQA partial text stays off ui.output/transcript until completion, while clauses stream to TTS.
                    result.latestClauseForTts?.takeIf { it.isNotBlank() }?.let { chunk ->
                        audio.streamChunk(chunk)
                    }
                }
            },
            onFailure = onFail,
            contextVi = evidenceContext,
        )
        if (vqaJob == null) {
            cancelProcessingCue()
            if (ui.session?.operationId == opId && ui.session?.busy == true && !sessions.isBusy) {
                ui.stopped()
            }
        }
    }

    private fun finishAnswer(question: String, result: TaskOutput) {
        cancelProcessingCue()
        if (result.failureReason != null) {
            audio.cancelStream()
            return onFail(requireNotNull(result.failureReason))
        }
        if (result.isOfflineModelMissing) {
            audio.cancelStream()
            return onFail(TaskFailureReason.MODEL_NOT_INSTALLED)
        }
        val text = ResultText.final(FeatureMode.VQA, result)
        // Alerts belong to the answer, independently of the current draft and UI notices.
        val warning = result.needsCaution
        ui.answer(question, text, warning, conversation.willCompact)
        val streamTrimmed = result.streamText.trim()
        val onlyPartialTruncated = result.isPartialTruncated && streamTrimmed.isNotBlank() &&
            text == "Kết quả chưa đầy đủ.\n$streamTrimmed"
        val matchesStream = (!warning && text == streamTrimmed && text.isNotBlank()) ||
            onlyPartialTruncated
        audio.finishStreamAndPresent(
            text,
            exactMatchWithStream = matchesStream,
            trailingStreamCue = if (onlyPartialTruncated) "Kết quả chưa đầy đủ." else null,
        )
        audio.warnSevereThermalIfNeeded(
            isSevere = runtime.thermalSevere(),
            nowMs = runtime.nowMs(),
            cooldownMs = timing().severeThermalAlertCooldownMs,
            updateNotice = ui.session?.notice.isNullOrBlank(),
        )
    }
}
