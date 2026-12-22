package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.GuidePlan
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.storage.Saving

internal class DialogTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun dialog(prompt: Prompt?) = ui.dialog(prompt)
    fun message(body: String) = ui.message(body)
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null) = ui.reader(words, viaCoach, turn)

    fun save(result: Saving) = ui.edit { copy(saving = result, saveRequestId = null) }

    /** A declined request returns the guide to a usable control before the dialog disappears. */
    fun dismiss() {
        when (current.currentGuide?.tip?.target) {
            FirstUse.Target.TALK -> if (current.prompt == Prompt.Permission(Sensor.MIC)) {
                GuidePlan.fieldIndex(current)?.let { index ->
                    ui.set(current.copy(walk = current.walk.copy(index = index)))
                }
            }
            FirstUse.Target.SAVE -> if (current.prompt == Prompt.SavePhoto) save(Saving.CANCELLED)
            else -> Unit
        }
        ui.dialog(null)
    }

    fun clearDeferred() = ui.set(current.copy(playback = current.playback.copy(deferResult = false)))

    fun announceDeferred(enabled: Boolean) =
        ui.set(current.copy(
            playback = current.playback.copy(
                resultLive = enabled && current.settings.access.touchExploration,
                deferResult = false,
            ),
        ))

    fun writing(requestId: Long) = ui.edit { copy(saving = Saving.WRITING, saveRequestId = requestId) }
}
