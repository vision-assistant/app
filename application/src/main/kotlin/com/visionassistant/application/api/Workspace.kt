package com.visionassistant.application.api

import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.PhotoEvidence

data class TurnInFlight(val question: String, val inputRevision: Long)

/** A lifecycle event must never be inferred from its Vietnamese wording. */
sealed interface WorkspaceNotice {
    val text: String

    data object None : WorkspaceNotice { override val text = "" }
    data object PhotoReady : WorkspaceNotice { override val text = DailyText.anchor }
    data object PreviousPhotoReady : WorkspaceNotice { override val text = "Bạn đang hỏi trên ảnh trước." }
    data object DictationCancelled : WorkspaceNotice {
        override val text get() = Instructions.dictation(SttStatus.CANCELLED)
    }
    data object PhotoExpired : WorkspaceNotice {
        override val text = "Ảnh trước đã được xóa. Chọn Chụp để chụp ảnh mới."
    }
    /** A new camera event clears availability messages, never a separate capture warning. */
    enum class CameraAvailability(override val text: String, val tone: Tone) : WorkspaceNotice {
        WAITING(DailyText.waitReady, Tone.WARNING),
        UNAVAILABLE(DailyText.camAbsence, Tone.ERROR),
        FAILED(DailyText.camFailure, Tone.ERROR),
    }
    enum class CaptureRetry(override val text: String) : WorkspaceNotice {
        REFOCUS("Đang lấy nét lại. Giữ máy yên."),
        WITH_LIGHT("Đang thử lại với đèn trợ sáng."),
    }
    data class CaptureRejected(override val text: String) : WorkspaceNotice
    data class Message(override val text: String) : WorkspaceNotice
}

data class Workspace(
    val mode: FeatureMode,
    val feed: Feed = Feed.OPENING,
    val operation: Operation = Operation.IDLE,
    val draft: String = "",
    val editRevision: Long = 0,
    val notification: WorkspaceNotice = WorkspaceNotice.None,
    val output: String = "",
    val photoId: PhotoId? = null,
    val replacement: Boolean = false,
    val conversation: ConversationState = ConversationState(),
    val search: FinderState = FinderState(),
    val collapsed: Boolean = false,
    val zoomed: Boolean = false,
    val currencyDisclaimerShown: Boolean = false,
    val lightBusy: Boolean = false,
    val autoLight: Boolean = true,
    val lightingAlert: LightingAlert = LightingAlert.NONE,
    val previousResult: Boolean = false,
    val bindGeneration: Long = 0,
    val noticeTone: Tone = Tone.NORMAL,
    val saving: Saving = Saving.NONE,
    val saveRequestId: Long? = null,
    val evidence: PhotoEvidence? = null,
    // Fraction of the available expansion range. Null keeps the measured initial size.
    val panelPosition: Float? = null,
    // Stable for the capture → inference handoff, never reused for another request.
    val operationId: Long = 0L,
) {
    fun accepts(request: SystemRequest.SavePhoto): Boolean =
        photoId === request.photoId && hasPhoto && saving == Saving.WRITING && saveRequestId == request.requestId

    val notice: String get() = notification.text
    val interruptsGuidance get() = when (notification) {
        WorkspaceNotice.None, WorkspaceNotice.PhotoReady, WorkspaceNotice.PreviousPhotoReady,
        WorkspaceNotice.DictationCancelled -> false
        is WorkspaceNotice.CameraAvailability, is WorkspaceNotice.CaptureRetry,
        is WorkspaceNotice.CaptureRejected -> true
        WorkspaceNotice.PhotoExpired, is WorkspaceNotice.Message -> notice.isNotBlank()
    }

    val finder get() = mode == FeatureMode.OBJECT_FINDER
    val asking get() = mode == FeatureMode.VQA
    val hasPhoto get() = photoId?.isValid == true
    val resultPhotoVisible get() = !asking && !finder && hasPhoto && !replacement &&
        (output.isNotBlank() || operation == Operation.INFERRING)
    val frozen get() = chatVisible || resultPhotoVisible
    val chatVisible get() = asking && hasPhoto && !replacement
    val busy get() = operation != Operation.IDLE
    val following get() = operation == Operation.FINDING
    val requiresPreview get() = !frozen && !search.finderStopped
    val acceptsVoice get() = (finder || chatVisible) && !busy && !zoomed
    fun restoreDraft(): String = conversation.pending?.takeIf { it.inputRevision == editRevision }?.question ?: draft
    val hasDraft get() = (chatVisible || finder && !following && !search.finderStopped) && draft.isNotBlank()
    val replayText get() = if (chatVisible) conversation.transcript.lastOrNull()?.assistantAnswer ?: output else output
    val canReadResult get() = !replacement && replayText.isNotBlank() && (!busy || following)
}
