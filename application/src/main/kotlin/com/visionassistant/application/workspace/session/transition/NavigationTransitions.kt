package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Workspace
import com.visionassistant.domain.task.FeatureMode

/** Only a full page change clears the workspace. Opening its settings keeps the same session. */
internal class NavigationTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun leave(page: Page, walk: FirstUse.Walk) {
        val next = when (page) {
            Page.HOME -> walk.home()
            Page.SETTINGS -> walk.settings(current.page == Page.PERMISSIONS)
            Page.PERMISSIONS -> walk.settings(false)
            else -> walk.copy(index = 0, greeting = false)
        }
        ui.set(current.copy(
            page = page,
            session = null,
            prompt = null,
            message = "",
            walk = next,
            playback = current.playback.copy(readerCue = null, resultLive = false, deferResult = false),
        ))
    }

    fun invalidatePreview() = ui.edit {
        copy(bindGeneration = ui.nextFeed(), feed = if (requiresPreview) Feed.OPENING else feed)
    }

    fun overlay(page: Page) = ui.set(current.copy(
        page = page,
        message = "",
        playback = current.playback.copy(resultLive = false, deferResult = false, readerCue = null),
        walk = current.walk.copy(pass = current.walk.pass + 1),
    ))

    fun enter(mode: FeatureMode) = ui.set(current.copy(
        session = Workspace(mode, bindGeneration = ui.nextFeed()),
        walk = current.walk.feature(mode),
    ))

    fun enterConversation(walk: FirstUse.Walk) {
        val next = walk.feature(FeatureMode.VQA)
        val linked = if (next.chapter == FeatureMode.VQA) next.copy(chatLesson = FirstUse.ChatLesson.LINKED) else next
        ui.set(current.copy(walk = linked))
    }
}
