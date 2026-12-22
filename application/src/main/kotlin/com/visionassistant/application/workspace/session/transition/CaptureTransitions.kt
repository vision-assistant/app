package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.task.result.PhotoEvidence

internal class CaptureTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun dialog(prompt: Prompt?) = ui.dialog(prompt)
    fun nextOperation() = ui.nextOperation()
    fun note(body: String, tone: Tone = Tone.NORMAL) = ui.note(body, tone)
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null) = ui.reader(words, viaCoach, turn)

    fun cameraNotice(status: WorkspaceNotice.CameraAvailability) = ui.note(status, status.tone)
    fun retry(cue: WorkspaceNotice.CaptureRetry) = ui.note(cue, Tone.WARNING)

    fun lostPreview(idleFailure: Boolean) = ui.edit {
        copy(
            feed = Feed.FAILED,
            notification = if (idleFailure) WorkspaceNotice.CameraAvailability.FAILED else notification,
            noticeTone = if (idleFailure) Tone.ERROR else noticeTone,
        )
    }

    fun reopen() =
        ui.edit { copy(
            feed = Feed.OPENING,
            search = search.copy(stopTone = null),
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
            bindGeneration = ui.nextFeed(),
        ) }

    fun begin(opId: Long) =
        ui.edit { copy(operation = Operation.CAPTURING, lightingAlert = LightingAlert.NONE, operationId = opId, notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL) }

    fun anchor(photoId: PhotoId) = ui.edit {
        Workspace(mode = mode, photoId = photoId, feed = Feed.READY, bindGeneration = ui.nextFeed(),
            notification = WorkspaceNotice.PhotoReady, panelPosition = panelPosition)
    }

    fun accepted(previewPhotoId: PhotoId? = null) = ui.edit { copy(
        output = "",
        photoId = previewPhotoId,
        bindGeneration = if (previewPhotoId != null) ui.nextFeed() else bindGeneration,
        replacement = false,
        operation = Operation.INFERRING,
        notification = WorkspaceNotice.None,
        previousResult = false,
        saving = Saving.NONE,
        saveRequestId = null,
        evidence = null,
    ) }

    fun retain(photoId: PhotoId, evidence: PhotoEvidence?) =
        ui.edit { copy(photoId = photoId, bindGeneration = ui.nextFeed(), evidence = evidence) }

    fun idle() = ui.edit { copy(operation = Operation.IDLE) }

    fun stop() = ui.edit {
        val inferring = operation == Operation.INFERRING
        val retained = replacement && hasPhoto
        val message = when {
            operation == Operation.ASKING -> "Đã dừng trả lời."
            inferring -> "Đã dừng xử lý."
            retained -> "Đã dừng chụp. Vẫn giữ ảnh trước."
            else -> "Đã dừng chụp."
        }
        // The previous photo is already erased at onAccepted for single-shot results.
        // A partial OCR stream or cancelled inference preview is never treated as a complete, replayable result.
        copy(
            operation = Operation.IDLE,
            photoId = if (inferring) null else photoId,
            evidence = if (inferring) null else evidence,
            replacement = false,
            bindGeneration = if (retained || inferring) ui.nextFeed() else bindGeneration,
            output = if (inferring) "" else output,
            draft = restoreDraft(),
            conversation = conversation.copy(
                pending = null,
                failedQuestion = conversation.pending?.takeIf { it.inputRevision != editRevision }?.question ?: conversation.failedQuestion,
            ),
            notification = WorkspaceNotice.Message(message),
            noticeTone = Tone.NORMAL,
        )
    }

    fun poorLight() = ui.edit { copy(lightingAlert = LightingAlert.IMAGE) }

    fun reject(reason: String) = ui.edit {
        val kept = replacement && hasPhoto
        val message = if (kept) "$reason Vẫn giữ ảnh trước." else reason
        copy(operation = Operation.IDLE, notification = WorkspaceNotice.CaptureRejected(message), noticeTone = Tone.WARNING,
            previousResult = kept, replacement = false,
            bindGeneration = if (kept) ui.nextFeed() else bindGeneration)
    }

    fun busy(message: String) = ui.edit {
        val displaced = conversation.pending?.takeIf { it.inputRevision != editRevision }?.question
        copy(
            operation = Operation.IDLE,
            draft = restoreDraft(),
            conversation = conversation.copy(
                pending = null,
                failedQuestion = displaced ?: conversation.failedQuestion,
            ),
            notification = WorkspaceNotice.Message(message),
            noticeTone = Tone.WARNING,
        )
    }

    fun silenceLiveResult() = ui.set(current.copy(playback = current.playback.copy(resultLive = false)))

    fun failed(message: String) = ui.edit {
        val inferring = operation == Operation.INFERRING
        val displaced = conversation.pending?.takeIf { it.inputRevision != editRevision }?.question
        copy(
            operation = Operation.IDLE,
            photoId = if (inferring) null else photoId,
            evidence = if (inferring) null else evidence,
            bindGeneration = if (inferring) ui.nextFeed() else bindGeneration,
            draft = restoreDraft(),
            conversation = conversation.copy(pending = null, failedQuestion = displaced),
            notification = WorkspaceNotice.Message(message),
            noticeTone = Tone.ERROR,
            output = "",
        )
    }

    fun partial(text: String) = ui.edit { copy(output = text, notification = WorkspaceNotice.None) }

    fun append(text: String) = ui.edit { copy(output = text) }

    fun clearNotice() = ui.edit { copy(notification = WorkspaceNotice.None) }

    fun complete(secondaryEmptyCue: String?, markCurrencyDisclaimer: Boolean, caution: Boolean) = ui.edit {
        copy(
            notification = WorkspaceNotice.Message(secondaryEmptyCue.orEmpty()),
            operation = Operation.IDLE,
            previousResult = false,
            currencyDisclaimerShown = currencyDisclaimerShown || markCurrencyDisclaimer,
            noticeTone = if (caution) Tone.WARNING else Tone.NORMAL,
        )
    }

    fun replace() = ui.edit {
        copy(replacement = true, zoomed = false, collapsed = false, feed = Feed.OPENING, bindGeneration = ui.nextFeed(),
            autoLight = true, lightBusy = false, lightingAlert = LightingAlert.NONE,
            noticeTone = Tone.NORMAL, notification = WorkspaceNotice.Message("Hướng máy vào ảnh mới rồi chọn Chụp."))
    }

    fun undoReplacement() =
        ui.edit { copy(replacement = false, operation = Operation.IDLE, notification = WorkspaceNotice.None, bindGeneration = ui.nextFeed()) }

    fun suspendCapture() = ui.edit {
        val inferring = operation == Operation.INFERRING
        val invalid = inferring || operation == Operation.ASKING
        copy(
            operation = Operation.IDLE,
            photoId = if (inferring) null else photoId,
            evidence = if (inferring) null else evidence,
            draft = restoreDraft(),
            conversation = conversation.copy(
                pending = null,
                failedQuestion = conversation.pending?.takeIf { it.inputRevision != editRevision }?.question ?: conversation.failedQuestion,
            ),
            output = if (invalid) "" else output,
            replacement = false,
            feed = Feed.OPENING,
            bindGeneration = ui.nextFeed(),
            notification = if (busy) WorkspaceNotice.Message("Đã dừng xử lý.") else notification,
            previousResult = previousResult || (operation == Operation.CAPTURING && !asking && output.isNotEmpty()),
        )
    }
}
