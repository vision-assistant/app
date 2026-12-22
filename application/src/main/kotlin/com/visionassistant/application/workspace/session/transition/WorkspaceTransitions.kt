package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.WorkspaceNotice

internal class WorkspaceTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun dialog(prompt: Prompt?) = ui.dialog(prompt)

    fun zoom() = ui.edit { copy(zoomed = !zoomed) }

    fun resize(action: Action.ResizePanel) = ui.edit { copy(panelPosition = action.fraction.coerceIn(0f, 1f)) }

    fun collapse(collapsed: Boolean) = ui.edit { copy(collapsed = collapsed) }

    fun type(action: Action.Edit) = ui.edit(editing = true) {
        if (following || operation == Operation.CAPTURING || !finder && !chatVisible) this else copy(
            draft = action.value,
            editRevision = editRevision + 1,
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
        )
    }

    fun camera(action: Action.CameraState) = ui.edit {
        val clearOld = notification is WorkspaceNotice.CameraAvailability
        copy(
            feed = action.feed,
            notification = if (clearOld) WorkspaceNotice.None else notification,
            noticeTone = if (clearOld) Tone.NORMAL else noticeTone,
        )
    }
}
