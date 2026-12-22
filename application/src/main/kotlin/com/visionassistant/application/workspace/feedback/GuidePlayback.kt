package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.GuideKey
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.workspace.session.transition.PlaybackTransitions
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Owns the visit, layout and single cancellable pause between two pieces of guidance. */
internal class GuidePlayback(
    private val scope: CoroutineScope,
    private val ui: PlaybackTransitions,
    private val speech: SpeechController,
    private val timing: () -> SessionTimingPolicy,
) {
    private val state get() = ui.current
    private var pause: Job? = null
    private var lastTip: FirstUse.Address? = null
    private var lastGuide: GuideKey? = null
    private var linear = false
    private var left = false
    private var claimedChat: FirstUse.Address? = null

    fun cancelPause() {
        pause?.cancel()
        pause = null
    }

    fun resetVisit() {
        lastTip = null
        lastGuide = null
        claimedChat = null
    }

    fun resetTip() { lastTip = null }

    fun describe(hint: FirstUse.Guide): String =
        hint.narration(linear, left, state.settings.access.touchExploration)

    /** Keyboard echo and responses already claimed by the result reader are never spoken twice. */
    fun visible(event: Action.PresentHint): FirstUse.Guide? {
        val hint = state.currentGuide ?: return null
        if (!hint.automaticNarration || hint.address != event.address || state.prompt != null || !state.foreground || state.recording) return null
        val layoutChanged = hint.home && event.linear != linear || hint.tip.target == FirstUse.Target.PHOTO && event.left != left
        linear = event.linear
        left = event.left
        if (hint.address == lastTip && !layoutChanged) return null
        lastTip = hint.address
        if (hint.first && (hint.readsDraft || claimedChat == hint.address)) return null
        return hint
    }

    fun replay(): String? {
        val hint = state.currentGuide ?: return null
        // Read a draft only on request. Keyboard echo belongs to the system.
        if (hint.readsDraft) {
            state.session?.draft?.trim()?.takeIf(String::isNotBlank)?.let { return it }
        }
        return describe(hint)
    }

    fun suppressCurrentGuide() { lastGuide = state.guideKey }

    fun featureEntry(key: GuideKey): String? {
        if (state.currentGuide != null || key != state.guideKey || key == lastGuide ||
            !state.settings.preferences.showGuides) return null
        lastGuide = key
        val session = ui.session ?: return null
        return Instructions.entry(session, state.settings.access.mic, state.settings.preferences.hapticFeedback)
    }

    fun resultGuide(upcoming: AssistantState): FirstUse.Guide? = upcoming.currentGuide?.takeIf {
        it.first && it.presentsResult &&
            (it.address.route != FirstUse.Route.CHAT || claimedChat != it.address)
    }

    fun claim(hint: FirstUse.Guide) {
        lastTip = hint.address
        if (hint.address.route == FirstUse.Route.CHAT) claimedChat = hint.address
    }

    /** An explicit stop, a new utterance or an audio route change cancels the entire wait. */
    private fun followUp(
        hint: FirstUse.Guide,
        awaitEnd: suspend () -> Unit,
        ready: () -> Unit,
    ) {
        cancelPause()
        pause = scope.launch {
            awaitEnd()
            delay(timing().guideFollowUpBeatMs)
            pause = null
            if (state.foreground && !state.recording && state.prompt == null &&
                ui.session?.zoomed != true && !speech.shouldYieldToTalkBack() &&
                !speech.isSpeaking.value && state.currentGuide?.address == hint.address
            ) ready()
        }
    }

    // Only the success callback of Piper can schedule a timed transition on the home screen.
    fun afterOverview(hint: FirstUse.Guide, advance: () -> Unit) = followUp(hint, {}, advance)

    fun afterStream(hint: FirstUse.Guide, ready: (FirstUse.Guide) -> Unit) {
        claim(hint)
        followUp(hint, { speech.isSpeaking.first { !it } }) { ready(hint) }
    }

    fun afterResult(job: Job, hint: FirstUse.Guide, ready: (FirstUse.Guide) -> Unit) {
        followUp(hint, { job.join() }) { if (!job.isCancelled) ready(hint) }
    }
}
