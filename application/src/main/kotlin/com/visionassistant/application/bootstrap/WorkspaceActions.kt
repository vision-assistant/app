package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.capture.control.CameraLightActions
import com.visionassistant.application.workspace.capture.control.CaptureActions
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.WorkspaceTransitions
import com.visionassistant.domain.speech.HapticSignal

/** Handles active camera workspace controls, panel zoom/collapse, and draft edits. */
internal class WorkspaceActions(
    private val ui: WorkspaceTransitions,
    private val capture: () -> CaptureActions?,
    private val light: () -> CameraLightActions?,
    private val sound: () -> AudioActions?,
    private val haptics: () -> HapticFeedback?,
    private val onTransferImage: () -> Unit,
) {
    private val view get() = ui.current
    private val prefs get() = view.settings.preferences

    fun togglePhoto() {
        val session = view.session ?: return
        if (!session.frozen || view.recording || session.busy || session.saving == Saving.WRITING) return
        sound()?.cancel()
        ui.zoom()
        if (view.currentGuide == null) {
            sound()?.feedback(
                if (view.session?.zoomed == true) "Đang xem ảnh. Lưu ảnh ở trên bên phải, Đóng ảnh ở trên bên trái."
                else "Đã đóng ảnh.",
            )
        }
    }

    fun handle(action: Action.WorkspaceCommand) {
        when (action) {
            Action.SavePhoto -> {
                val session = view.session ?: return
                if (session.zoomed && session.frozen && session.saving != Saving.WRITING && session.saving != Saving.SAVED) {
                    ui.dialog(Prompt.SavePhoto)
                }
            }
            Action.RetryFailedQuestion -> capture()?.retryQuestion()
            is Action.ResizePanel -> if (action.fraction.isFinite()) ui.resize(action)
            Action.RestartCamera -> capture()?.restartPreview()
            Action.Capture -> capture()?.capture()
            is Action.StopOperation -> capture()?.stopOperation(action.id)
            Action.Submit -> capture()?.submit()
            Action.StopFinding -> {
                if (ui.session?.following == true) light()?.stop()
                capture()?.endFinder(userStopped = true)
            }
            Action.AskThisImage -> onTransferImage()
            Action.ToggleChat -> {
                val session = view.session
                if (session != null && session.chatVisible && !session.busy && !view.recording) {
                    val collapsed = !session.collapsed
                    ui.collapse(collapsed)
                    if (!view.settings.access.touchExploration) {
                        sound()?.feedback(if (collapsed) "Đã thu gọn hội thoại." else "Đã mở hội thoại.")
                    }
                }
            }
            Action.TogglePhoto -> togglePhoto()
            is Action.Edit -> {
                if (view.prompt is Prompt.ConfirmTarget || view.prompt == Prompt.ReplaceDraft) ui.dialog(null)
                ui.type(action)
            }
            is Action.ChangeLight -> light()?.change(action)
            is Action.CameraState -> handleCameraState(action)
        }
    }

    private fun handleCameraState(action: Action.CameraState) {
        if (ui.session?.bindGeneration != action.generation || !view.previewWanted) return
        if (action.feed == Feed.FAILED) {
            light()?.stop()
            capture()?.lostPreview("Camera đã ngừng cung cấp hình ảnh.")
        } else {
            val previousFeed = ui.session?.feed
            ui.camera(action)
            if (previousFeed == Feed.OPENING && action.feed == Feed.READY &&
                !prefs.showGuides && !view.settings.access.touchExploration && view.currentGuide == null
            ) {
                haptics()?.emit(HapticSignal.CAPTURE_CONFIRM, prefs.hapticFeedback)
            }
        }
    }
}
