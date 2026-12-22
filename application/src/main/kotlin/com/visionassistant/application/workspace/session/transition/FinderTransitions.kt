package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.TrackingHint

internal class FinderTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun note(body: String, tone: Tone) = ui.note(body, tone)
    fun dialog(prompt: Prompt) = ui.dialog(prompt)

    fun track(match: TargetLexiconMatch, introLine: String) = ui.edit {
        copy(
            operation = Operation.FINDING,
            search = search.copy(
                target = match,
                sonarTargetVi = null,
                finderIntroLine = introLine,
                finderDistanceNoteShown = true,
                trackingExpired = false,
                guidance = null,
            ),
            output = "",
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
        )
    }

    fun guidance(update: GuidanceUpdate) = ui.edit {
        copy(
            search = search.copy(guidance = update, trackingExpired = false),
            notification = WorkspaceNotice.None,
            noticeTone = if (update.hint == TrackingHint.MOVE_SLOWER) Tone.WARNING else Tone.NORMAL,
        )
    }

    fun position(text: String) = ui.set(current.copy(
        playback = current.playback.copy(resultLive = false),
        session = ui.session?.copy(output = text),
    ))

    fun reframe(status: String) = ui.edit {
        copy(
            search = search.copy(guidance = null, trackingExpired = false),
            notification = WorkspaceNotice.None,
            output = status,
            noticeTone = Tone.NORMAL,
        )
    }

    fun tracking(warning: Boolean) =
        ui.edit { copy(
            search = search.copy(guidance = null, trackingExpired = false),
            notification = WorkspaceNotice.None,
            noticeTone = if (warning) Tone.WARNING else Tone.NORMAL,
        ) }

    fun warning() = ui.edit { copy(
        search = search.copy(guidance = null, trackingExpired = false),
        notification = WorkspaceNotice.None,
        noticeTone = Tone.WARNING,
    ) }

    fun expired() = ui.edit { copy(
        search = search.copy(guidance = null, trackingExpired = true),
        notification = WorkspaceNotice.None,
        noticeTone = Tone.WARNING,
    ) }

    fun resume() = ui.edit { copy(search = search.copy(trackingExpired = false), notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL) }

    fun scan(trimmed: String, introLine: String) = ui.edit {
        copy(
            operation = Operation.FINDING,
            search = search.copy(
                target = null,
                sonarTargetVi = trimmed,
                finderIntroLine = introLine,
                trackingExpired = false,
                guidance = null,
            ),
            output = "",
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
        )
    }

    fun end(message: String, tone: Tone) = ui.edit {
        copy(
            operation = Operation.IDLE,
            output = "",
            search = search.copy(
                guidance = null,
                target = null,
                sonarTargetVi = null,
                finderIntroLine = "",
                stopTone = tone,
                trackingExpired = false,
            ),
            notification = WorkspaceNotice.Message(message),
            noticeTone = tone,
            feed = Feed.OPENING,
            bindGeneration = ui.nextFeed(),
        )
    }
}
