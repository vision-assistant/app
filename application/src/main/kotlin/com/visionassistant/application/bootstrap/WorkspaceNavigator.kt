package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.FeatureMenu
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.workspace.session.transition.NavigationTransitions
import com.visionassistant.domain.task.FeatureMode

/** Coordinates navigation and resource lifetime. Workspace transitions remain the only writer. */
internal class WorkspaceNavigator(
    private val ui: NavigationTransitions,
    private val guides: GuideWalkActions,
    private val bindings: () -> WorkspaceBindings?,
    private val checkForUpdates: () -> Unit,
) {
    private val view get() = ui.current
    private val sound get() = bindings()?.audio
    private var pendingExpiredResultNotice = false

    fun onBackground(changingConfiguration: Boolean, choosingDocument: Boolean) {
        pendingExpiredResultNotice = !changingConfiguration && !choosingDocument &&
            bindings()?.capture?.expireUnclaimedResult() == true
    }

    fun maybeAnnounceExpiredResult(micBlockedNow: Boolean = view.settings.access.mic == Access.BLOCKED) {
        if (!pendingExpiredResultNotice) return
        val session = view.session
        if (session == null || view.page !in setOf(Page.FEATURE, Page.SETTINGS, Page.PERMISSIONS)) {
            pendingExpiredResultNotice = false
            return
        }
        if (view.page != Page.FEATURE) return
        pendingExpiredResultNotice = false
        if (!view.settings.access.touchExploration &&
            session.notification == WorkspaceNotice.PhotoExpired &&
            view.settings.access.camera == Access.GRANTED && !micBlockedNow
        ) {
            sound?.feedback(session.notice)
        }
    }

    private fun announceSubpageIfQuiet(page: Page) {
        if (view.settings.access.touchExploration || view.currentGuide != null) return
        when (page) {
            Page.SETTINGS -> sound?.feedback("Cài đặt.")
            Page.PERMISSIONS -> sound?.feedback("Quyền ứng dụng.")
            else -> Unit
        }
    }

    fun navigate(page: Page, announceHome: Boolean = true) {
        pendingExpiredResultNotice = false
        val previousPage = view.page
        val previous = view.session
        val walk = if (page == Page.HOME && previous != null) guides.recordProgress(previous) else view.walk
        if (previous == null) sound?.interrupt(resetVisit = true) else bindings()?.leaveMode()
        ui.leave(page, walk)
        if (page != Page.HOME) return announceSubpageIfQuiet(page)
        if (announceHome && previousPage != Page.HOME && previousPage != Page.SETUP &&
            !view.settings.access.touchExploration && view.currentGuide == null && !view.walk.enabled
        ) {
            sound?.feedback("Trang chủ.")
        }
        if (view.setup.ready) checkForUpdates()
    }

    fun workspacePage(page: Page) {
        val session = view.session ?: return
        if (view.page == Page.FEATURE) {
            if (!view.canOpenPreferences) return
            bindings()?.light?.stop()
            if (session.following) bindings()?.capture?.endFinder()
            ui.invalidatePreview()
        }
        sound?.interrupt(resetVisit = true)
        ui.overlay(page)
        announceSubpageIfQuiet(page)
        if (page == Page.FEATURE) maybeAnnounceExpiredResult()
    }

    fun open(mode: FeatureMode) {
        if (view.page != Page.HOME || !view.setup.ready) return
        navigate(Page.FEATURE)
        ui.enter(mode)
        val features = bindings() ?: return
        features.prepareMode(mode)
        if (!features.warnIfOverheating() && !view.settings.preferences.showGuides &&
            !view.settings.access.touchExploration && view.currentGuide == null
        ) {
            features.audio.feedback("${FeatureMenu[mode].title}.")
        }
    }

    fun transferImage(previousApproved: Boolean = false) {
        val source = view.session ?: return
        if (source.asking) return
        bindings()?.capture?.askThisImage(previousApproved)
        if (view.session?.chatVisible == true) ui.enterConversation(guides.recordProgress(source))
    }
}
