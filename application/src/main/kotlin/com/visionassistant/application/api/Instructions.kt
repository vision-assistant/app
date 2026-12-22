package com.visionassistant.application.api

import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.vision.IqaIssue

/** Visual and spoken steps share a source. Speech adds control positions and tactile cues. */
object Instructions {
    class Step(val line: String, val detail: String = "", val shortLine: String = line) {
        val speech = if (detail.isBlank()) "$line." else "$line. $detail"
        fun numbered(index: Int) = "Bước ${index + 1}. $speech"
    }

    private fun card(session: Workspace, mic: Access, tones: Boolean) =
        GuideCardText.forMode(session.mode, session.chatVisible, mic.prefersTyping, tones)

    fun guide(session: Workspace, mic: Access = Access.GRANTED, tones: Boolean = true): List<Step> =
        card(session, mic, tones).steps

    fun spokenGuide(session: Workspace, mic: Access = Access.GRANTED, tones: Boolean = true): String =
        card(session, mic, tones).spokenSteps

    fun entry(session: Workspace, mic: Access, tones: Boolean = true): String =
        card(session, mic, tones).entry

    /** The live meter can suggest more light, never claim that a finger is the cause. */
    fun lightAdvice(state: AssistantState): String? {
        val session = state.session ?: return null
        if (!state.dimPreview || !state.previewWanted || state.recording || state.prompt != null ||
            state.currentGuide != null || !state.settings.preferences.showGuides || session.feed != Feed.READY ||
            session.busy || session.hasDraft || session.lightBusy || session.notice.isNotEmpty() || session.replacement ||
            state.light == com.visionassistant.domain.vision.CameraLight.ON) return null
        return if (state.canChangeLight && session.autoLight) DailyText.findingDark else DailyText.findingDarkNoLed
    }

    /** Never offers a missing flash, a disabled mic, or a shutter on live object tracking. */
    fun help(state: AssistantState, session: Workspace): String {
        val mic = state.settings.access.mic
        val typeOnly = mic.prefersTyping
        val camera = cameraDirections(session, state.settings.access.camera)
        val tones = state.settings.preferences.hapticFeedback
        val lamp = if (state.canChangeLight) " ${DailyText.light}" else ""
        return when {
            camera.isNotBlank() -> camera
            session.replacement -> DailyText.keepStill + lamp
            session.following && session.search.trackingExpired -> DailyText.stale
            session.following && session.search.sonarTargetVi != null -> (if (tones) DailyText.scanWithTones else DailyText.scan) + lamp
            session.following -> (if (tones) DailyText.tracking else DailyText.trackingWithoutTones) + lamp
            session.finder && session.hasDraft -> DailyText.findDraft
            session.chatVisible && session.hasDraft -> DailyText.askDraft
            session.chatVisible && session.collapsed -> DailyText.folded
            session.chatVisible && session.conversation.transcript.isNotEmpty() -> DailyText.afterReply + " " +
                if (typeOnly) DailyText.moreType else DailyText.afterReplyMore
            session.resultPhotoVisible -> DailyText.afterShot
            else -> spokenGuide(session, mic, tones) + lamp
        }
    }

    fun quality(issue: IqaIssue): String = when (issue) {
        IqaIssue.OK_VALID -> ""
        IqaIssue.LENS_OCCLUDED_CHECK_FINGER -> DailyText.covered
        IqaIssue.TOO_DARK_ENABLE_TORCH -> DailyText.dark
        IqaIssue.TOO_DARK_NO_TORCH -> DailyText.darkNoLed
        IqaIssue.TOO_DARK_AFTER_LIGHT -> DailyText.darkAfter
        IqaIssue.LIGHT_FAILED -> DailyText.darkFail
        IqaIssue.OVEREXPOSED_BACKLIGHT -> DailyText.exposure
        IqaIssue.LOW_DETAIL -> DailyText.blur
        IqaIssue.CAMERA_MOVING -> DailyText.motion
        IqaIssue.MEASUREMENT_UNAVAILABLE -> DailyText.iqaUnknown
        IqaIssue.SPECULAR_GLARE_TILT_SLIGHTLY -> DailyText.glare
        IqaIssue.EXTREME_PITCH_ANGLE -> DailyText.angle
    }

    fun visibility(issue: IqaIssue) = when (issue) {
        IqaIssue.LENS_OCCLUDED_CHECK_FINGER -> DailyText.findingCovered
        IqaIssue.TOO_DARK_ENABLE_TORCH -> DailyText.findingDark
        IqaIssue.TOO_DARK_AFTER_LIGHT -> DailyText.findingDarkOn
        IqaIssue.TOO_DARK_NO_TORCH -> DailyText.findingDarkNoLed
        else -> ""
    }

    fun failure(reason: TaskFailureReason) = when (reason) {
        TaskFailureReason.EMPTY_QUERY -> "Hãy nhập câu hỏi."
        TaskFailureReason.RECOVERING -> "Máy đang dừng tác vụ cũ. Vui lòng thử lại sau."
        TaskFailureReason.BUSY_REJECTED -> "Đang xử lý. Vui lòng chờ."
        TaskFailureReason.CAMERA_UNAVAILABLE -> "Chưa nhận được ảnh. Hãy thử lại."
        TaskFailureReason.MODEL_NOT_INSTALLED -> "Ứng dụng chưa sẵn sàng. Trở về trang chủ để tải lại."
        TaskFailureReason.VLM_UNAVAILABLE, TaskFailureReason.ENGINE_UNAVAILABLE,
        TaskFailureReason.INCOMPATIBLE_OUTPUT -> "Chức năng này tạm thời không khả dụng."
        TaskFailureReason.MISSING_ANCHOR -> "Hãy chụp ảnh trước khi hỏi."
        TaskFailureReason.TIMEOUT_SAFE -> "Đã quá thời gian xử lý. Hãy thử lại."
        TaskFailureReason.EXECUTION_CANCELLED -> "Đã dừng xử lý."
        TaskFailureReason.IQA_FAILED -> "Ảnh chưa rõ. Hãy chụp lại."
        TaskFailureReason.NO_OUTPUT -> "Chưa nhận được kết quả. Hãy thử lại."
        TaskFailureReason.RESOURCE_LIMIT -> "Máy chưa đủ bộ nhớ. Hãy đóng ứng dụng khác rồi thử lại."
    }

    fun heard(text: String, finding: Boolean, guided: Boolean): String {
        val heard = text.trim().trimEnd('.', '!', '?', '…')
        val prefix = "Đã nghe $heard."
        if (!guided) return prefix
        return if (finding) "$prefix Sửa nếu cần. Chọn Tìm ở giữa hàng dưới."
        else "$prefix Sửa nếu cần. Chọn Gửi bên phải ô nhập."
    }

    fun dictation(status: SttStatus) = when (status) {
        SttStatus.SUCCESS -> "Kiểm tra lại nội dung vừa nói."
        SttStatus.CANCELLED -> "Đã hủy thu âm."
        SttStatus.EMPTY_SPEECH -> "Chưa nghe rõ. Hãy nói lại hoặc gõ."
        SttStatus.MIC_HARDWARE_UNAVAILABLE -> "Không dùng được micrô. Bạn vẫn có thể gõ."
        SttStatus.OFFLINE_MODEL_MISSING, SttStatus.ENGINE_UNAVAILABLE ->
            "Nhập bằng giọng nói tạm thời không khả dụng. Bạn vẫn có thể gõ."
    }

    fun cameraStatus(session: Workspace, access: Access): String = when {
        session.frozen -> ""
        access == Access.BLOCKED -> "Hãy bật quyền camera trong Cài đặt."
        access == Access.REQUEST -> "Cần quyền camera."
        access == Access.UNAVAILABLE -> "Máy không có camera sau khả dụng."
        session.search.finderStopped -> session.notice.ifBlank { DailyText.stopFind }
        session.feed == Feed.FAILED -> "Chưa mở được camera."
        session.feed == Feed.OPENING -> "Đang mở camera…"
        else -> ""
    }

    fun cameraHelp(session: Workspace, access: Access): String = when {
        session.frozen -> ""
        access == Access.UNAVAILABLE -> if (session.replacement)
            "Chọn Quay lại ở giữa hàng dưới để giữ ảnh cũ." else "Chọn Trang chủ ở giữa hàng dưới."
        access == Access.REQUEST -> "Chọn Cấp quyền ở giữa bên dưới."
        access == Access.BLOCKED -> "Chọn Cài đặt và cho phép dùng camera."
        session.search.finderStopped -> DailyText.reopen
        session.feed == Feed.FAILED -> "Chọn Thử lại để mở camera."
        else -> ""
    }

    /** Replay the viewfinder status together with the recovery action shown in the panel. */
    internal fun cameraDirections(session: Workspace, access: Access): String {
        val status = cameraStatus(session, access)
        val help = cameraHelp(session, access)
        return if (help.isBlank()) status else "$status $help"
    }

    fun status(session: Workspace, voice: Voice): String = when {
        voice == Voice.FINISHING -> "Đang chuyển lời nói thành chữ…"
        voice == Voice.LISTENING -> if (session.finder) "Đang nghe tên vật…" else "Đang nghe câu hỏi…"
        session.notice.isNotEmpty() -> session.notice
        session.operation == Operation.CAPTURING -> "Đang chụp…"
        session.operation == Operation.INFERRING -> "Đang xử lý ảnh…"
        session.operation == Operation.ASKING -> "Đang trả lời…"
        session.following && session.output.isBlank() -> session.search.finderIntroLine.ifBlank {
            "Đang tìm ${session.search.target?.canonicalVi ?: session.search.sonarTargetVi.orEmpty()}."
        }
        else -> ""
    }
}

/** A blocked microphone can still be unlocked from Settings, but typing works immediately. */
internal val Access.prefersTyping get() = this == Access.UNAVAILABLE || this == Access.BLOCKED
