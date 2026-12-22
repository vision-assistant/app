package com.visionassistant.application.workspace.session.transition

import com.visionassistant.domain.task.AppPreferences

internal class PreferenceTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun message(body: String) = ui.message(body)

    fun settings(new: AppPreferences) = ui.set(current.copy(settings = current.settings.copy(preferences = new)))
}
