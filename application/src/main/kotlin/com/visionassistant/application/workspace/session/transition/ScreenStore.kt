package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.GuidePlan
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ReaderCue
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.api.currentGuide
import com.visionassistant.domain.finder.FinderRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Mutated on the UI dispatcher only. No SavedStateHandle, persistence or analytics for camera data. */
internal interface ScreenSnapshot {
    val current: AssistantState
    val session: Workspace? get() = current.session
}

/** Serial owner of the UI state. Actions receive only the transitions for their capability. */
internal class ScreenStore(private val resolveTarget: (String) -> FinderRequest?) : ScreenSnapshot {
    private val mutable = MutableStateFlow(AssistantState())
    val state = mutable.asStateFlow()
    override val current get() = state.value
    private var generation = 0L
    fun nextFeed() = ++generation
    private var operationSerial = 0L
    fun nextOperation() = ++operationSerial
    private var readerSerial = 0L
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null, holdsSearch: Boolean = false) {
        if (!current.settings.access.touchExploration || !current.foreground || current.prompt != null ||
            current.recording || words.isBlank()) return
        set(current.copy(
            playback = current.playback.copy(
                readerCue = ReaderCue(++readerSerial, words, viaCoach, turn, holdsSearch),
            ),
        ))
    }
    // All writes are confined to the controller scope (Main.immediate in the Android host).
    fun set(value: AssistantState) {
        val old = current
        val next = value.withCurrentRequest(old.session).continueGuideFrom(old)
        mutable.value = if (next.playback.readerCue != null && shouldDropCue(old, next)) {
            next.copy(playback = next.playback.copy(readerCue = null))
        } else next
    }

    private fun shouldDropCue(old: AssistantState, next: AssistantState): Boolean {
        if (!next.foreground || !next.settings.access.touchExploration || next.recording || next.prompt != null) return true
        if (next.playback.readerCue?.holdsSearch == true && next.session?.following != true) return true
        if (next.page != old.page || next.session?.bindGeneration != old.session?.bindGeneration ||
            next.session?.zoomed != old.session?.zoomed || next.session?.draft != old.session?.draft) return true
        if (next.walk != old.walk && (next.walk.copy(layout = old.walk.layout) != old.walk ||
                next.currentGuide?.tip?.id != old.currentGuide?.tip?.id)) return true
        return next.session?.busy == true && !next.session.following && next.playback.readerCue === old.playback.readerCue
    }

    // Run lexical analysis only when the draft changes. Dictation and keyboard edits
    // enter the same path before any observer, guide or submit command sees the value.
    private fun AssistantState.withCurrentRequest(previous: Workspace?): AssistantState {
        val active = session ?: return this
        if (!active.finder) return this
        if (previous?.finder == true && previous.draft == active.draft &&
            previous.search.request == active.search.request) return this
        val request = if (active.draft.isBlank()) FinderRequest.Empty
            else resolveTarget(active.draft) ?: FinderRequest.Empty
        return copy(session = active.copy(search = active.search.copy(request = request)))
    }

    fun edit(editing: Boolean = false, transform: Workspace.() -> Workspace) {
        val old = session ?: return
        val updated = old.transform()
        val nextState = current.copy(session = updated)
        if (editing && old.hasDraft && !updated.hasDraft && current.walk.enabled) {
            // Erasing the last character must keep the edit target, even after a reply or a spoken draft.
            val field = GuidePlan.fieldIndex(nextState)
            if (field != null) return set(nextState.copy(walk = nextState.walk.copy(index = field)))
        }
        set(nextState)
    }
    fun message(body: String) = set(current.copy(message = body))
    fun dialog(prompt: Prompt?) {
        if (current.prompt != null && prompt != null) return
        set(current.copy(prompt = prompt, promptId = current.promptId + 1))
    }
    fun note(body: String, tone: Tone = Tone.NORMAL) = note(WorkspaceNotice.Message(body), tone)
    fun note(cue: WorkspaceNotice, tone: Tone) = edit {
        copy(notification = cue, noticeTone = tone, lightingAlert = LightingAlert.NONE)
    }
}
