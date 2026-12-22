package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.workspace.input.FieldSnapshotToken
import com.visionassistant.application.workspace.session.transition.DictationTransitions
import com.visionassistant.domain.speech.SttStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Manages speech-to-text microphone dictation, draft conflict handling, and cancellation. */
internal class VoiceInputActions(
    private val scope: CoroutineScope,
    private val ui: DictationTransitions,
    private val speech: SpeechController,
    private val onPlayCue: (text: String, viaCoach: Boolean) -> Unit,
    private val onFeedback: (String) -> Unit,
    private val onResetAudioForCancel: () -> Unit,
) {
    private val state get() = ui.current
    private var inputId = 0L

    fun record(confirmed: Boolean = false) {
        val session = ui.session ?: return
        when {
            state.recording || !state.foreground -> return
            session.finder && (state.settings.access.camera != Access.GRANTED || session.feed == Feed.FAILED || session.search.finderStopped) -> {
                val msg = Instructions.cameraDirections(session, state.settings.access.camera)
                // The viewfinder already explains the interruption. Preserve its original cause.
                if (!session.search.finderStopped) ui.note(msg, Tone.WARNING)
                if (!session.following) onFeedback(msg)
                return
            }
            !session.acceptsVoice -> {
                val msg = "Không thể dùng micrô khi đang xử lý."
                ui.note(msg, Tone.WARNING)
                onFeedback(msg)
                return
            }
            state.settings.access.mic == Access.UNAVAILABLE -> {
                val msg = Instructions.dictation(SttStatus.MIC_HARDWARE_UNAVAILABLE)
                ui.note(msg, Tone.ERROR)
                onFeedback(msg)
                return
            }
            state.settings.access.mic != Access.GRANTED -> return ui.dialog(Prompt.Permission(Sensor.MIC))
            session.draft.isNotBlank() && !confirmed -> return ui.dialog(Prompt.ReplaceDraft)
        }
        val id = ++inputId
        val token = FieldSnapshotToken(session.mode.routeKey, id, session.draft)
        ui.listen(session)
        speech.startVoiceInput(
            scope,
            token,
            { inputId },
            { ui.session?.draft.orEmpty() },
            onTranscriptCommitted = { text ->
                if (session.editRevision != ui.session?.editRevision) finishConflict()
                else {
                    ui.quiet()
                    if (text.isBlank()) dictationFailure(SttStatus.EMPTY_SPEECH)
                    else acceptDictation(text.trim())
                }
            },
            onCaptureFailed = {
                ui.quiet()
                dictationFailure(it)
            },
            onSpeechCaptured = {
                if (id == inputId && state.playback.voice == Voice.LISTENING) {
                    ui.finishing()
                }
            },
            onConflictKeptUserEdit = ::finishConflict,
        ).invokeOnCompletion {
            scope.launch {
                if (id == inputId && state.recording) {
                    ui.quiet()
                    ui.cancelled()
                }
            }
        }
    }

    /** A transcript is editable input. It never triggers Submit or advances the current lesson. */
    private fun acceptDictation(text: String) {
        ui.transcribe(text)
        val session = ui.session ?: return
        val hint = state.currentGuide
        // The draft route suppresses auto-narration on ordinary keystrokes. A voice commit is different.
        val line = Instructions.heard(text, session.finder, hint != null || state.settings.preferences.showGuides)
        if (hint != null || state.settings.preferences.autoReadResult || speech.shouldYieldToTalkBack()) {
            onPlayCue(line, hint != null)
        }
    }

    private fun dictationFailure(reason: SttStatus) {
        if (reason == SttStatus.CANCELLED) return ui.cancelled()
        val line = Instructions.dictation(reason)
        ui.note(line, Tone.ERROR)
        onFeedback(line)
    }

    private fun finishConflict() {
        val msg = "Đã giữ nội dung bạn vừa sửa."
        ui.quiet()
        ui.note(msg)
        onFeedback(msg)
    }

    fun finish() {
        if (state.playback.voice != Voice.LISTENING) return
        ui.finishing()
        speech.finishVoiceInput()
    }

    fun cancel(notify: Boolean = false) {
        val announceCancellation = notify && state.recording
        inputId++
        onResetAudioForCancel()
        ui.cancel()
        if (announceCancellation) {
            ui.cancelled()
            onFeedback(Instructions.dictation(SttStatus.CANCELLED))
        }
    }
}
