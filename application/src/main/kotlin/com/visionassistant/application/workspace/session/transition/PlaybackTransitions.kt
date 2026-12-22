package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.WorkspaceNotice
import kotlinx.coroutines.flow.first

internal class PlaybackTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun message(body: String) = ui.message(body)
    fun note(body: String, tone: Tone = Tone.NORMAL) = ui.note(body, tone)
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null) = ui.reader(words, viaCoach, turn)

    /** The accessibility service owns the voice. The user, not a duration estimate,
     * releases this cue. Navigation, a new cue or a lost camera also releases it. */
    suspend fun readWhileSearchPaused(words: String) {
        clearFinderPosition()
        ui.reader(words, holdsSearch = true)
        val cue = current.playback.readerCue ?: return
        ui.state.first { it.playback.readerCue !== cue || !it.searchPausedForReader }
    }

    fun observed(speaking: Boolean) = ui.set(
        current.copy(
            playback = current.playback.copy(
                speaking = speaking,
                playingTurn = current.playback.playingTurn.takeIf { speaking },
                speechPurpose = if (speaking) current.playback.speechPurpose else SpeechPurpose.NONE,
            ),
        ),
    )

    fun stopStream() =
        ui.set(current.copy(
            playback = current.playback.copy(
                speaking = false,
                playingTurn = null,
                speechPurpose = SpeechPurpose.NONE,
                resultLive = false,
            ),
        ))

    fun interruption(cue: String) =
        ui.set(current.copy(
            playback = current.playback.copy(
                speaking = false,
                playingTurn = null,
                speechPurpose = SpeechPurpose.NONE,
            ),
            message = cue,
        ))

    fun finishStream(text: String) = ui.set(
        current.copy(
            playback = current.playback.copy(
                resultLive = false,
                speechPurpose = SpeechPurpose.NONE,
                readerCue = null,
                deferResult = false,
            ),
            session = ui.session?.copy(output = text),
        ),
    )

    fun interrupted() =
        ui.set(current.copy(
            playback = current.playback.copy(
                readerCue = null,
                speaking = false,
                playingTurn = null,
                speechPurpose = SpeechPurpose.NONE,
                resultLive = false,
            ),
        ))

    fun clearOwnership() =
        ui.set(current.copy(
            playback = current.playback.copy(
                resultLive = false,
                readerCue = null,
                playingTurn = null,
                speechPurpose = SpeechPurpose.NONE,
            ),
        ))

    fun reading(speaking: Boolean, owner: SpeechPurpose, turn: Int?) = ui.set(current.copy(
        playback = current.playback.copy(
            speaking = speaking,
            speechPurpose = owner,
            playingTurn = turn.takeIf { speaking },
        ),
    ))

    fun present(text: String, live: Boolean, announce: Boolean) = ui.set(current.copy(
        playback = current.playback.copy(
            resultLive = live,
            speechPurpose = SpeechPurpose.NONE,
            readerCue = null,
            deferResult = announce && current.prompt != null,
        ),
        session = ui.session?.copy(output = text),
    ))

    fun sonar(displayOutput: String) = ui.set(
        current.copy(
            playback = current.playback.copy(
                resultLive = false,
                speechPurpose = SpeechPurpose.NONE,
                readerCue = null,
                deferResult = false,
            ),
            session = ui.session?.copy(output = displayOutput, notification = WorkspaceNotice.None, noticeTone = Tone.NORMAL),
        ),
    )

    fun speaking(value: Boolean) = ui.set(current.copy(playback = current.playback.copy(speaking = value)))

    fun clearFinderPosition() = ui.edit {
        copy(
            search = search.copy(guidance = null, trackingExpired = false),
            output = "",
            notification = WorkspaceNotice.None,
            noticeTone = Tone.NORMAL,
        )
    }

    fun silenceLiveResult() = ui.set(current.copy(playback = current.playback.copy(resultLive = false)))
}
