package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.domain.vision.CameraLight

internal class LightTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null) = ui.reader(words, viaCoach, turn)
    val state get() = ui.state

    fun torch(actual: CameraLight) = ui.set(ui.current.copy(light = actual))

    fun ambient(dim: Boolean) = ui.set(ui.current.copy(dimPreview = dim))

    fun request() = ui.edit { copy(lightBusy = true, autoLight = false) }

    fun resolve(ok: Boolean, message: String) = ui.edit {
        copy(lightBusy = false, lightingAlert = if (ok) LightingAlert.NONE else LightingAlert.SWITCH,
            notification = when {
                !ok -> WorkspaceNotice.Message(message)
                lightingAlert != LightingAlert.NONE -> WorkspaceNotice.None
                else -> notification
            },
            noticeTone = when {
                !ok -> Tone.WARNING
                lightingAlert != LightingAlert.NONE -> Tone.NORMAL
                else -> noticeTone
            })
    }

    fun finish() = ui.edit { copy(lightBusy = false) }
}
