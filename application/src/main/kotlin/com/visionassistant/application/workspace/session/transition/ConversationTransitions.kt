package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.TurnInFlight
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode

internal class ConversationTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun dialog(prompt: Prompt?) = ui.dialog(prompt)
    fun nextOperation() = ui.nextOperation()
    fun note(body: String, tone: Tone = Tone.NORMAL) = ui.note(body, tone)

    fun transfer(source: Workspace, photoId: PhotoId) = ui.set(
        current.copy(
            playback = current.playback.copy(resultLive = false),
            prompt = null,
            session = Workspace(
                mode = FeatureMode.VQA,
                photoId = photoId,
                feed = Feed.READY,
                bindGeneration = ui.nextFeed(),
                notification = when {
                    source.previousResult -> WorkspaceNotice.PreviousPhotoReady
                    current.settings.preferences.showGuides -> WorkspaceNotice.None
                    else -> WorkspaceNotice.PhotoReady
                },
                saving = source.saving,
                saveRequestId = source.saveRequestId,
                previousResult = source.previousResult,
                evidence = source.evidence,
                noticeTone = if (source.previousResult) Tone.WARNING else Tone.NORMAL,
            ),
        ),
    )

    fun discard() = ui.edit {
        copy(
            photoId = null,
            evidence = null,
            saving = Saving.NONE,
            saveRequestId = null,
            replacement = false,
            zoomed = false,
            output = "",
            previousResult = false,
            notification = WorkspaceNotice.PhotoExpired,
            bindGeneration = ui.nextFeed(),
        )
    }

    fun begin(opId: Long, draft: String, keepDraft: Boolean) = ui.edit {
        copy(
            operation = Operation.ASKING,
            operationId = opId,
            conversation = conversation.copy(
                pending = TurnInFlight(draft, if (keepDraft) -1L else editRevision),
                failedQuestion = null,
            ),
            draft = if (keepDraft) this.draft else "",
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
            output = "",
            collapsed = false,
        )
    }

    fun stopped() = ui.edit { copy(
        operation = Operation.IDLE,
        draft = restoreDraft(),
        conversation = conversation.copy(pending = null),
    ) }

    fun answer(question: String, text: String, warning: Boolean, compacted: Boolean) = ui.edit {
        copy(
            operation = Operation.IDLE,
            conversation = conversation.copy(
                pending = null,
                transcript = conversation.transcript + ConversationTurn(conversation.transcript.size + 1, question, text),
                reducedContext = compacted,
                warningTurns = if (warning) conversation.warningTurns + (conversation.transcript.size + 1) else conversation.warningTurns,
            ),
            notification = WorkspaceNotice.None,
            previousResult = false,
            collapsed = false,
            noticeTone = if (warning) Tone.WARNING else Tone.NORMAL,
        )
    }
}
