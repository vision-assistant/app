package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.modeGuideAction
import com.visionassistant.application.settings.PreferenceActions
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.GuideTransitions

/** Coordinates first-use walkthrough state, step transitions, and progress persistence. */
internal class GuideWalkActions(
    private val ui: GuideTransitions,
    private val preferenceActions: PreferenceActions,
    private val sound: () -> AudioActions?,
    private val confirmSkipGuide: () -> Unit,
) {
    private val view get() = ui.current
    private val prefs get() = view.settings.preferences
    private var introDoneHere = false

    fun firstVisit(): FirstUse.Walk {
        val show = prefs.showGuides && !prefs.hasSeenIntro && !introDoneHere
        return FirstUse.Walk(
            enabled = show,
            overview = 0.takeIf { show && prefs.guidedModes.isEmpty() },
            pass = view.walk.pass,
            completed = if (show) prefs.guidedModes else emptySet(),
        ).home()
    }

    fun recordProgress(previous: Workspace): FirstUse.Walk {
        val walk = view.walk
        if (walk.local) return FirstUse.Walk(pass = walk.pass + 1)
        if (!walk.earned(previous)) return walk
        if (!walk.replay) preferenceActions.write { rememberGuidedMode(previous.mode.name) }
        return walk.copy(completed = walk.completed + previous.mode.name)
    }

    fun restartGuide() {
        sound()?.interrupt(resetVisit = true)
        ui.restart()
    }

    fun finishGuide(disable: Boolean = false) {
        sound()?.interrupt(resetVisit = true)
        if (view.walk.local) {
            ui.finish()
            sound()?.suppressCurrentGuide()
            return
        }
        introDoneHere = true
        ui.finish()
        val remember = !prefs.hasSeenIntro
        if (remember || disable) {
            preferenceActions.write {
                if (remember) completeIntro()
                if (disable) updateGuides(false)
            }
        }
        sound()?.suppressCurrentGuide()
    }

    private fun browseHome(action: Action.BrowseHome) {
        val hint = view.currentGuide ?: return
        val index = hint.overview ?: return
        if (action.address != hint.address || action.previous && index == 0 || view.prompt != null) return
        sound()?.interrupt()
        ui.advanceOverview(if (action.previous) index - 1 else index + 1)
    }

    private fun moveTip(action: Action.NextHint) {
        val hint = view.currentGuide ?: return
        if (hint.address != action.address || hint.overview != null) return
        if (view.walk.modeIntro && hint.last && !action.previous) {
            sound()?.interrupt()
            ui.beginPractice()
            return
        }
        val next = when {
            action.previous && hint.canPrevious -> hint.address.index - 1
            action.previous -> return
            hint.canNext -> hint.address.index + 1
            else -> return
        }
        sound()?.interrupt()
        val session = view.session
        val dismissed = if (hint.tip.target == FirstUse.Target.LAMP && session?.lightingAlert == LightingAlert.SWITCH) {
            session.copy(lightingAlert = LightingAlert.NONE, notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL)
        } else {
            session
        }
        ui.move(next, dismissed)
    }

    fun handle(action: Action.Guidance) {
        when (action) {
            is Action.GuideLayout -> {
                ui.layout(action)
            }
            is Action.OpenModeGuide -> if (action == view.modeGuideAction) {
                sound()?.interrupt(resetVisit = true)
                ui.startMode(action)
            }
            is Action.BrowseHome -> browseHome(action)
            is Action.PresentHint -> sound()?.presentHint(action) { browseHome(Action.BrowseHome(action.address)) }
            is Action.CloseHints -> if (view.currentGuide?.address == action.address) {
                if (view.currentGuide?.finishesHere == true) finishGuide() else confirmSkipGuide()
            }
            is Action.NextHint -> moveTip(action)
            is Action.ReplayHint -> if (view.currentGuide?.address == action.address) sound()?.repeatHint()
            is Action.PlayHintSignal -> sound()?.playSignal(action)
            is Action.StopHint -> if (view.currentGuide?.address == action.address &&
                (view.readingHint || view.playback.readerCue?.viaCoach == true || view.walk.overview != null)
            ) {
                sound()?.interrupt()
            }
            is Action.GuideVisible -> sound()?.featureVisible(action.key)
        }
    }
}
