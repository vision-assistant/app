package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.ChatLesson
import com.visionassistant.application.api.FirstUse.FoldLocation
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.application.api.FirstUse.Viewer
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.finder.FinderRequest
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.TallyOutcome

/** One ordered path per screen. Only offer an action that is present on this device. */
internal object GuidePlan {
    private val home = FeatureMenu.items.map(GuideText::open) + GuideText.settingsHome
    private val settings = listOf(
        GuideText.settingsGuide, GuideText.settingsReplay, GuideText.settingsRead,
        GuideText.settingsSpeed, GuideText.settingsVibrate, GuideText.settingsKeys,
        GuideText.settingsSize, GuideText.settingsContrast, GuideText.settingsTheme, GuideText.settingsPermissions,
        GuideText.settingsWifi, GuideText.settingsUpdate, GuideText.finishSettings,
    )
    private val permissionSteps = listOf(GuideText.permCamera, GuideText.permMic, GuideText.permReturn)
    val afterPermissions = settings.indexOf(GuideText.settingsWifi)
    val resultRoutes = setOf(Route.RESULT, Route.DOCUMENT, Route.AMOUNT, Route.SIGNRESULT, Route.CHAT, Route.TRACK)

    fun route(state: AssistantState): Route? {
        val walk = state.walk
        if (!walk.enabled || !state.foreground || !state.settings.preferences.showGuides && !walk.replay) return null
        if (state.page == Page.HOME && walk.greeting && state.setup.ready) return Route.WELCOME
        if (state.page == Page.SETTINGS && state.session == null) return Route.SETTINGS
        if (state.page == Page.PERMISSIONS && state.session == null) return Route.PERMISSIONS
        val session = state.session ?: return null
        if (state.page != Page.FEATURE || session.mode != walk.chapter) return null
        if (walk.local && walk.modeIntro) return Route.MODE_INTRO

        if (state.waitingForVision) return null
        if (state.recording) return Route.RECORD.takeIf { state.playback.voice == Voice.LISTENING }
        if (session.following) return when {
            state.searchPausedForReader -> Route.SEARCH
            session.search.trackingExpired -> Route.TRACK
            else -> Route.SEARCH
        }
        if (session.busy) return null
        if (session.zoomed) return Route.ZOOM.takeIf { session.frozen && session.saving != Saving.WRITING }
        if (state.needsCameraRecovery) return Route.CAMERA
        if (session.search.finderStopped) return Route.STOPPED
        if (session.requiresPreview && session.feed != Feed.READY) return null
        if (session.replacement) return Route.REPLACE
        if (session.chatVisible && session.conversation.failedQuestion != null) return Route.RETRY_QUESTION
        if (session.previousResult && (session.resultPhotoVisible ||
                session.chatVisible && session.notification is WorkspaceNotice.CaptureRejected)) return Route.PRESERVED
        val initial = if (session.finder) Route.FIND else if (session.mode == FeatureMode.SCENE || walk.local)
            Route.FIRSTSHOT else Route.SHOT
        if (session.interruptsGuidance) {
            val teachingLight = session.lightingAlert == LightingAlert.SWITCH && state.lightAvailable &&
                cameraSteps(state, initial).getOrNull(walk.index) == GuideText.lamp
            if (teachingLight) return initial
            return Route.RETRY_CAPTURE.takeIf {
                !session.finder && session.requiresPreview && session.notification is WorkspaceNotice.CaptureRejected
            }
        }
        return when {
            session.hasDraft && session.chatVisible -> Route.ASKDRAFT
            session.hasDraft && session.finder -> Route.FINDDRAFT
            session.chatVisible && session.conversation.transcript.isNotEmpty() -> if (session.collapsed) Route.COLLAPSED else Route.CHAT
            session.chatVisible -> Route.ASKING
            session.resultPhotoVisible -> when (session.mode) {
                FeatureMode.OCR -> Route.DOCUMENT
                FeatureMode.CURRENCY -> Route.AMOUNT
                FeatureMode.TRAFFIC_SIGN -> Route.SIGNRESULT
                else -> Route.RESULT
            }
            session.finder || session.output.isEmpty() -> initial
            else -> null
        }
    }

    private val AssistantState.keys get() = this.settings.guideInput == GuideInput.VOLUME
    private val AssistantState.tones get() = this.settings.preferences.hapticFeedback
    private val AssistantState.canTalk get() = !this.settings.access.mic.prefersTyping

    private fun cameraSteps(state: AssistantState, route: Route) = buildList {
        val session = requireNotNull(state.session)
        if (!session.finder) {
            add(GuideCardText.captureTip(session.mode, state.settings.guideInput))
        }
        add(GuideText.book)
        val first = route == Route.FIRSTSHOT || state.walk.local
        if (first) {
            add(if (state.settings.access.touchExploration) GuideText.readerControls else GuideText.speakHelp)
            if (!session.finder) add(GuideText.auto)
            if (state.lightAvailable) add(GuideText.lamp)
            val layout = state.walk.layout
            if (layout.focus || layout.zoom) add(GuideText.optics)
        }
        if (session.finder) {
            if (state.canTalk) add(GuideText.finder)
            add(GuideText.fieldFind)
        } else {
            if (first && state.tones) add(GuideText.shotTone)
            if (first && state.keys) add(GuideText.keys)
        }
    }

    private fun finderDraft(state: AssistantState) = buildList {
        val request = state.session?.search?.request
        when {
            request is FinderRequest.Scan -> add(if (state.tones) GuideText.scanTip else GuideText.scanQuiet)
            request is FinderRequest.Track && state.tones -> {
                add(GuideText.centerTone)
                add(GuideText.slowTone)
            }
        }
        add(GuideText.startFind)
    }

    private fun questionSteps(state: AssistantState): List<Tip> =
        if (state.canTalk) listOf(GuideText.ask, GuideText.askField) else listOf(GuideText.askField)

    private fun resultSteps(state: AssistantState, route: Route) = buildList {
        val layout = state.walk.layout
        val chat = route == Route.CHAT
        if (chat && state.walk.chatLesson == ChatLesson.FOLLOWED_UP) {
            add(GuideText.answeredAgain)
        } else {
            when (route) {
                Route.CHAT -> if (layout.history) add(GuideText.chat)
                Route.DOCUMENT -> add(GuideText.docInfo)
                Route.AMOUNT -> {
                    val result = state.session?.evidence as? CurrencyResult
                    val complete = result != null && result.outcome == TallyOutcome.VALID_VND_SUM &&
                        !result.isOfflineModelMissing && result.confirmedNotes.isNotEmpty() && result.denominationCounts.isNotEmpty()
                    add(if (complete) GuideText.moneyInfo else GuideText.incompleteMoney)
                }
                Route.SIGNRESULT -> add(GuideText.signInfo)
                else -> add(GuideText.info)
            }
            val first = state.walk.local || route == Route.RESULT
            if (first && state.tones && !chat) add(GuideText.resultTone)
            if (chat) add(GuideText.last) else add(GuideText.hearResult)
            if (state.keys && (first || chat)) add(GuideText.readKeys)
            if (chat && layout.history) add(GuideText.turn)
            if (layout.resize) add(GuideText.resize)
            if (layout.photo) add(GuideText.photo)
            if (chat) {
                if (layout.fold != FoldLocation.NONE) add(GuideText.fold)
                if (state.canTalk) add(GuideText.follow)
                add(GuideText.askField)
            } else if (state.setup.ready) add(GuideText.qa)
        }
        add(if (chat) GuideText.retakeChat else GuideText.retake)
        add(if (chat) GuideText.exitChat else GuideText.exitInfo)
    }

    private fun viewerSteps(state: AssistantState): List<Tip> = when {
        state.walk.layout.viewer == Viewer.UNAVAILABLE || state.session?.saving == Saving.SAVED -> listOf(GuideText.photoClose)
        state.session?.saving == Saving.CANCELLED -> listOf(GuideText.cancelledSave)
        state.session?.saving == Saving.FAILED -> listOf(GuideText.save, GuideText.photoClose)
        state.walk.layout.viewer == Viewer.MAGNIFIED -> listOf(GuideText.dragPhoto, GuideText.save, GuideText.photoClose)
        else -> listOf(GuideText.zoomPhoto, GuideText.save, GuideText.photoClose)
    }

    fun steps(state: AssistantState, route: Route): List<Tip> = when (route) {
        Route.WELCOME -> home
        Route.MODE_INTRO -> emptyList() // ModeOrientation owns this review of an existing workspace.
        Route.SHOT, Route.FIRSTSHOT, Route.FIND -> cameraSteps(state, route)
        Route.ASKING -> when (state.walk.chatLesson) {
            ChatLesson.REPLACED -> listOf(GuideText.changedPhoto)
            ChatLesson.LINKED -> listOf(GuideText.book) + questionSteps(state)
            else -> questionSteps(state)
        }
        Route.ASKDRAFT -> listOf(GuideText.draft)
        Route.FINDDRAFT -> finderDraft(state)
        Route.TRACK -> listOf(GuideText.tracking)
        Route.STOPPED -> SessionHints.stopped(requireNotNull(state.session))
        Route.CAMERA -> listOf(SessionHints.camera(state))
        Route.RECORD -> listOf(SessionHints.record)
        Route.SEARCH -> listOf(SessionHints.search(state))
        Route.REPLACE -> listOf(SessionHints.replace)
        Route.RETRY_CAPTURE -> listOf(SessionHints.retryCapture)
        Route.RETRY_QUESTION -> listOf(SessionHints.retryQuestion)
        Route.PRESERVED -> buildList {
            val chat = state.session?.chatVisible == true
            add(SessionHints.keep)
            if (state.walk.layout.photo) add(GuideText.photo)
            if (chat) addAll(questionSteps(state)) else add(GuideText.qa)
            add(if (chat) GuideText.exitChat else GuideText.exitInfo)
        }
        Route.COLLAPSED -> if (state.walk.layout.fold != FoldLocation.NONE) listOf(GuideText.openChat)
            else listOf(GuideText.last, GuideText.askField, GuideText.exitChat)
        Route.RESULT, Route.DOCUMENT, Route.AMOUNT, Route.SIGNRESULT, Route.CHAT -> resultSteps(state, route)
        Route.ZOOM -> viewerSteps(state)
        Route.SETTINGS -> settings.filter { state.setup.ready || it != GuideText.settingsReplay }
        Route.PERMISSIONS -> permissionSteps
    }

    fun fieldIndex(state: AssistantState): Int? {
        val route = route(state) ?: return null
        if (route !in inputRoutes) return null
        return steps(state, route).indexOfFirst { it.target == FirstUse.Target.FIELD }.takeIf { it >= 0 }
    }

    private val inputRoutes = setOf(Route.FIND, Route.ASKING, Route.CHAT, Route.COLLAPSED)
}
