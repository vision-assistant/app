package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice

internal class DictationTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun dialog(prompt: Prompt?) = ui.dialog(prompt)
    fun note(body: String, tone: Tone = Tone.NORMAL) = ui.note(body, tone)

    fun listen(session: Workspace) = ui.set(
        current.copy(
            playback = current.playback.copy(voice = Voice.LISTENING, resultLive = false),
            session = session.copy(notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL, collapsed = false),
        ),
    )

    fun transcribe(text: String) =
        ui.edit { copy(draft = text, editRevision = editRevision + 1, notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL) }

    fun quiet() = ui.set(current.copy(playback = current.playback.copy(voice = Voice.QUIET)))

    fun finishing() = ui.set(current.copy(playback = current.playback.copy(voice = Voice.FINISHING)))

    fun cancelled() = ui.edit {
        copy(notification = WorkspaceNotice.DictationCancelled, noticeTone = Tone.NORMAL)
    }

    fun cancel() = ui.set(
        current.copy(
            playback = current.playback.copy(
                voice = Voice.QUIET,
                speaking = false,
                playingTurn = null,
                resultLive = false,
                readerCue = null,
                speechPurpose = SpeechPurpose.NONE,
            ),
        ),
    )
}
