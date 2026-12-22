package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Tone
import com.visionassistant.application.workspace.session.transition.PlaybackTransitions
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.task.FeatureMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Coordinates incremental speech and interruptions from the device audio route. */
internal class AudioStreamCoordinator(
    private val scope: CoroutineScope,
    private val ui: PlaybackTransitions,
    private val speech: SpeechController,
    private val guides: GuidePlayback,
    private val onAudioFocusLostWhileRecording: () -> Unit,
) {
    private val state: AssistantState get() = ui.current
    private var streamChannel: Channel<String>? = null

    init {
        scope.launch {
            speech.isSpeaking.collect { speaking ->
                ui.observed(speaking)
            }
        }
        scope.launch {
            speech.audioAlerts.collect { alert ->
                // A user losing the private audio route must not hear a scheduled prompt on the speaker.
                guides.cancelPause()
                when (alert) {
                    SpeechAudioAlert.MUTED_VOLUME ->
                        announceAudioInterruption("Âm lượng thiết bị đang tắt. Hãy tăng âm lượng để nghe kết quả.")
                    SpeechAudioAlert.AUDIO_BECOMING_NOISY -> {
                        cancelStream(stopAudio = false)
                        speech.stopPlayback()
                        announceAudioInterruption("Đã ngắt tai nghe, đã dừng phát tiếng.")
                    }
                    SpeechAudioAlert.AUDIO_FOCUS_LOST -> {
                        if (state.recording) {
                            onAudioFocusLostWhileRecording()
                        } else {
                            cancelStream(stopAudio = false)
                            speech.stopPlayback()
                            announceAudioInterruption("Không thể phát tiếng vì ứng dụng khác đang dùng âm thanh.")
                        }
                    }
                }
            }
        }
        scope.launch {
            speech.ttsUnavailableEvents.collect {
                guides.cancelPause()
                if (state.prompt != null) return@collect
                if (!state.foreground || speech.shouldYieldToTalkBack()) return@collect
                if (state.page == Page.SETTINGS) ui.message("Chưa phát được giọng đọc. Hãy kiểm tra âm thanh rồi thử lại.")
                if (state.page == Page.HOME) ui.message("Chưa phát được hướng dẫn. Kiểm tra âm thanh của máy.")
                if (state.page == Page.SETUP) ui.message("Chưa phát được thông báo. Hãy kiểm tra âm thanh của máy.")
                if (state.page == Page.FEATURE && state.foreground && ui.session != null) {
                    ui.silenceLiveResult()
                    ui.note("Chưa phát được âm thanh. Kiểm tra loa hoặc dùng trình đọc màn hình.", Tone.ERROR)
                }
            }
        }
    }

    private fun announceAudioInterruption(cue: String) {
        if (state.page == Page.FEATURE && ui.session != null) {
            ui.stopStream()
            ui.note(cue, Tone.WARNING)
        } else {
            ui.interruption(cue)
        }
        ui.reader(cue)
    }

    fun cancelStream(stopAudio: Boolean = true) {
        streamChannel?.cancel()
        streamChannel = null
        if (stopAudio) speech.stopPlayback()
    }

    private fun canStreamIncrementally(): Boolean {
        if (!state.foreground || state.recording || state.prompt != null || ui.session?.zoomed == true) return false
        if (speech.shouldYieldToTalkBack() || !state.settings.preferences.autoReadResult) return false
        return guides.resultGuide(state) == null
    }

    fun streamChunk(chunk: String) {
        if (chunk.isBlank()) return
        val existing = streamChannel
        if (existing != null) {
            existing.trySend(chunk)
            return
        }
        if (!canStreamIncrementally()) return
        val channel = Channel<String>(Channel.UNLIMITED)
        streamChannel = channel
        ui.clearOwnership()
        speech.speakStream(
            scope,
            channel.receiveAsFlow(),
            preSplitClauses = true,
        )
        channel.trySend(chunk)
    }

    /** Return false when the final text must replace (or start) incremental playback. */
    fun finishStream(
        text: String,
        announce: Boolean,
        exactMatchWithStream: Boolean,
        trailingStreamCue: String?,
        onGuideReady: (FirstUse.Guide) -> Unit,
    ): Boolean {
        val active = streamChannel ?: return false
        streamChannel = null
        val keepStreamAudio = announce && exactMatchWithStream &&
            state.foreground && !state.recording && state.prompt == null &&
            ui.session?.zoomed != true && !speech.shouldYieldToTalkBack() &&
            state.settings.preferences.autoReadResult
        if (!keepStreamAudio) {
            active.cancel()
            return false
        }
        if (!trailingStreamCue.isNullOrBlank()) active.trySend(trailingStreamCue)
        active.close()
        ui.finishStream(text)
        guides.resultGuide(state)?.let { guides.afterStream(it, onGuideReady) }
        return true
    }
}
