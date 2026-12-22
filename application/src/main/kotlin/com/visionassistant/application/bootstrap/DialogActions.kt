package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.startup.Provisioning
import com.visionassistant.application.workspace.capture.control.CaptureActions
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.DialogTransitions
import kotlinx.coroutines.channels.Channel

/** Handles confirmation dialog resolution, permission dispatch, and saving confirmation. */
internal class DialogActions(
    private val ui: DialogTransitions,
    private val requests: Channel<SystemRequest>,
    private val setup: Provisioning,
    private val guideWalk: GuideWalkActions,
    private val sound: () -> AudioActions?,
    private val capture: () -> CaptureActions?,
    private val navigateHome: () -> Unit,
    private val transferPreviousImage: () -> Unit,
) {
    private val view get() = ui.current
    private val prefs get() = view.settings.preferences

    fun photoSaved(request: SystemRequest.SavePhoto, result: Saving) {
        val session = view.session ?: return
        if (!session.accepts(request)) return
        ui.save(result)
        val message = when (result) {
            Saving.SAVED -> "Đã lưu ảnh."
            Saving.FAILED -> "Chưa lưu được ảnh. Hãy thử lại."
            Saving.CANCELLED -> "Đã hủy lưu ảnh."
            else -> null
        }
        // The active photo guide already includes the save outcome and the next control.
        if (message != null && view.currentGuide == null) sound()?.feedback(message)
    }

    fun closeDialog() {
        if (view.prompt == null) return
        sound()?.interrupt()
        ui.dismiss()
        val session = view.session
        if (session?.canReadResult == true && !view.recording && !session.zoomed && view.playback.deferResult) {
            val enabled = prefs.autoReadResult || session.following
            if (!view.settings.access.touchExploration && enabled) {
                ui.clearDeferred()
                sound()?.present(session.replayText, announce = true)
            } else {
                ui.announceDeferred(enabled)
                if (!enabled) ui.reader("Đã có kết quả.")
            }
        }
    }

    fun confirm() {
        val previous = view.prompt ?: return
        sound()?.interrupt()
        ui.dialog(null)
        when (previous) {
            Prompt.LeaveConversation, Prompt.LeaveResult, Prompt.LeaveDraft -> navigateHome()
            Prompt.SkipGuide -> {
                val local = view.walk.local
                guideWalk.finishGuide()
                sound()?.feedback(if (local) "Đã đóng hướng dẫn. Bạn vẫn ở chức năng đang dùng."
                    else "Đã bỏ qua hướng dẫn. Bạn có thể xem lại bất cứ lúc nào trong Cài đặt.")
            }
            Prompt.DisableGuide -> {
                guideWalk.finishGuide(disable = true)
                sound()?.feedback("Đã tắt hướng dẫn từng bước.")
            }
            Prompt.RestartGuide -> guideWalk.restartGuide()
            Prompt.ReplacePhoto -> capture()?.replace()
            Prompt.AskPrevious -> transferPreviousImage()
            Prompt.SavePhoto -> {
                val session = view.session ?: return
                val photoId = session.photoId?.takeIf { it.isValid } ?: return
                if (!session.zoomed || session.saving == Saving.WRITING || session.saving == Saving.SAVED) return
                val request = SystemRequest.SavePhoto(view.promptId, photoId)
                ui.writing(request.requestId)
                if (!requests.trySend(request).isSuccess) photoSaved(request, Saving.FAILED)
            }
            Prompt.ReplaceDraft -> sound()?.record(confirmed = true)
            Prompt.MobileData -> setup.start(wifiOnly = false)
            is Prompt.PortableVision -> {
                sound()?.cancel()
                setup.switch(prefs.wifiOnlyModelDownload)
            }
            is Prompt.ConfirmTarget -> capture()?.startFinder(previous.target)
            is Prompt.Permission -> requestPermission(previous.sensor)
        }
    }

    fun requestPermission(sensor: Sensor) {
        when (view.settings.access[sensor]) {
            Access.GRANTED, Access.BLOCKED -> requests.trySend(SystemRequest.AppSettings)
            Access.REQUEST -> requests.trySend(SystemRequest.Request(sensor))
            Access.UNAVAILABLE -> {
                val text = if (sensor == Sensor.MIC) "Không có micrô." else "Không có camera sau."
                ui.message(text)
                sound()?.feedback(text)
            }
        }
    }
}
