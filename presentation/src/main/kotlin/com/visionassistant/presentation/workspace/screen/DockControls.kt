package com.visionassistant.presentation.workspace.screen

import androidx.compose.ui.semantics.CustomAccessibilityAction
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.api.modeGuideAction
import com.visionassistant.application.api.needsCameraRecovery
import com.visionassistant.application.api.permitsInput
import com.visionassistant.presentation.R

internal data class DockButton(
    val label: String, val icon: Int, val action: Action, val enabled: Boolean = true,
    val primary: Boolean = false,
    val description: String = label,
    val disabledReason: String? = null,
)

/** Named positions are shared by touch controls and TalkBack actions. */
internal data class DockControls(val listen: DockButton, val center: DockButton, val right: DockButton)

/** TalkBack can perform frequent actions on the heading without leaving the title landmark. */
internal fun headingActions(state: AssistantState, group: DockControls, send: (Action) -> Unit): List<CustomAccessibilityAction> {
    val session = state.session ?: return emptyList()
    if (state.prompt != null || !state.foreground || session.zoomed) return emptyList()
    return buildList {
        fun offer(name: String, action: Action) {
            if (!state.permitsInput(action)) return
            add(CustomAccessibilityAction(name) { send(action); true })
        }
        fun include(control: DockButton) {
            if (control.enabled) offer(control.description, control.action)
        }
        when {
            state.recording -> { include(group.right); include(group.center) }
            session.busy && !session.following -> include(group.center)
            else -> {
                if (session.chatVisible && session.hasDraft) offer("Gửi câu hỏi", Action.Submit)
                else if ((session.finder || session.chatVisible) && !session.hasDraft && !session.following && !session.search.finderStopped) include(group.right)
                if (!session.chatVisible && (session.busy || session.hasDraft || !session.finder || session.search.finderStopped ||
                        state.settings.access.camera != Access.GRANTED || session.feed == Feed.FAILED)) include(group.center)
                include(group.listen)
                offer("Nghe hướng dẫn đầy đủ", Action.HearInstructions)
                state.modeGuideAction?.let { offer("Xem hướng dẫn chức năng này", it) }
                if (state.canOpenPreferences && state.permitsInput(Action.Settings)) offer("Cài đặt", Action.Settings)
            }
        }
    }
}

internal fun dockControls(state: AssistantState, session: Workspace): DockControls {
    val unavailable = state.needsCameraRecovery
    val center = centerButton(state, session, unavailable)
    val right = rightButton(state, session, unavailable, center.primary)
    val listen = listenButton(state, session, unavailable)
    fun available(button: DockButton): DockButton {
        if (!session.lightBusy) return button
        return when (button.action) {
            Action.Capture, Action.Record, Action.Submit ->
                button.copy(enabled = false, disabledReason = "Đang điều chỉnh đèn")
            else -> button
        }
    }
    return DockControls(available(listen), available(center), available(right))
}

private fun centerButton(state: AssistantState, session: Workspace, unavailable: Boolean): DockButton =
    when {
        state.recording -> DockButton("Hủy", R.drawable.ic_close, Action.CancelVoice, primary = true, description = "Hủy thu âm")
        session.following -> DockButton("Dừng tìm", R.drawable.ic_stop, Action.StopFinding, primary = true)
        session.busy -> DockButton("Dừng", R.drawable.ic_stop, Action.StopOperation(session.operationId),
            primary = true, description = when (session.operation) {
                Operation.CAPTURING -> "Dừng chụp"
                Operation.ASKING -> "Dừng trả lời"
                else -> "Dừng xử lý"
            })
        session.search.finderStopped && state.settings.access.camera == Access.GRANTED -> DockButton("Mở lại", R.drawable.ic_cam, Action.RestartCamera, primary = true, description = "Mở lại camera")
        session.chatVisible -> DockButton("Chụp lại", R.drawable.ic_cam, Action.Capture, !session.busy)
        unavailable -> when {
            state.settings.access.camera == Access.UNAVAILABLE ->
                DockButton(if (session.replacement) "Quay lại" else "Trang chủ", R.drawable.ic_back, Action.Back, primary = true)
            state.settings.access.camera == Access.BLOCKED ->
                DockButton("Cài đặt", R.drawable.ic_settings, Action.Permission(Sensor.CAMERA), primary = true,
                    description = "Mở cài đặt quyền camera")
            state.settings.access.camera == Access.REQUEST ->
                DockButton("Cấp quyền", R.drawable.ic_cam, Action.Permission(Sensor.CAMERA), primary = true, description = "Cấp quyền camera")
            else -> DockButton("Thử lại", R.drawable.ic_retry, Action.RestartCamera, primary = true)
        }
        session.finder -> DockButton(
            "Tìm", R.drawable.ic_focus, Action.Submit, session.draft.isNotBlank(), session.draft.isNotBlank(),
            description = session.search.exactTargetName?.let { "Tìm $it" } ?: "Tìm",
            disabledReason = "Cần nhập tên vật trước",
        )
        else -> DockButton(
            if (session.replacement || session.output.isBlank()) "Chụp" else "Chụp lại", R.drawable.ic_cam,
            Action.Capture, !session.busy, true,
            disabledReason = "Đang xử lý",
        )
    }

private fun rightButton(
    state: AssistantState, session: Workspace, unavailable: Boolean, centerPrimary: Boolean,
): DockButton {
    val canDictate = session.acceptsVoice && state.settings.access.mic != Access.UNAVAILABLE && (!session.finder || !unavailable && !session.search.finderStopped)
    return when {
        state.recording -> DockButton(
            "Xong", R.drawable.ic_done, Action.FinishVoice,
            state.playback.voice == Voice.LISTENING, description = "Kết thúc thu âm",
            disabledReason = "Đang xử lý",
        )
        session.asking || session.finder -> DockButton("Nói", R.drawable.ic_mic, Action.Record, canDictate,
            !centerPrimary && canDictate, when {
                 state.settings.access.mic == Access.UNAVAILABLE -> "Micrô không khả dụng. Hãy gõ."
                 session.asking -> "Nói câu hỏi"
                 else -> "Nói tên vật"
             },
            disabledReason = when {
                state.settings.access.mic == Access.UNAVAILABLE -> "Micrô không khả dụng"
                session.busy -> "Đang xử lý"
                else -> null
            })
        else -> DockButton("Hỏi ảnh này", R.drawable.ic_chat, Action.AskThisImage,
            session.resultPhotoVisible && session.canReadResult && state.setup.ready,
            description = if (session.previousResult) "Hỏi trên ảnh trước" else "Hỏi ảnh này",
            disabledReason = if (!session.resultPhotoVisible) "Cần chụp ảnh trước" else "Chưa sẵn sàng")
    }
}

private fun listenButton(state: AssistantState, session: Workspace, unavailable: Boolean): DockButton {
    val offersGuide = session.notice.isBlank() && !unavailable
    return when {
        state.searchPausedForReader -> DockButton("Tiếp tục", R.drawable.ic_next, Action.ToggleSpeech,
            description = "Tiếp tục tìm")
        state.playback.speakerStopsSpeech() -> DockButton("Dừng đọc", R.drawable.ic_stop, Action.ToggleSpeech)
        session.hasDraft && (session.chatVisible || !unavailable) -> DockButton("Nghe", R.drawable.ic_audio,
            Action.ToggleSpeech, !state.recording, description = if (session.chatVisible) "Nghe câu hỏi đang soạn" else "Nghe tên vật đã nhập",
            disabledReason = "Đang thu âm")
        session.following && !session.canReadResult -> DockButton("Nghe", R.drawable.ic_audio, Action.ToggleSpeech,
            description = "Nghe trạng thái tìm vật")
        session.canReadResult -> DockButton("Nghe lại", R.drawable.ic_audio, Action.ToggleSpeech, !state.recording,
            description = when {
                session.previousResult -> "Nghe lại kết quả ảnh trước"
                session.chatVisible -> "Nghe lại câu trả lời mới nhất"
                session.following -> "Nghe lại vị trí vật"
                else -> "Nghe lại kết quả"
            },
            disabledReason = "Đang thu âm")
        state.guideKey != null -> DockButton("Nghe lại", R.drawable.ic_audio,
            Action.ToggleSpeech, description = "Nghe lại hướng dẫn")
        else -> DockButton("Nghe", R.drawable.ic_audio, Action.ToggleSpeech,
            !state.recording && !session.busy, description = if (offersGuide) "Nghe hướng dẫn" else "Nghe thông báo",
            disabledReason = if (state.recording) "Đang thu âm" else "Đang xử lý")
    }
}
