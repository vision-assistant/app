package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.GuideKey
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.ListeningGuide
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.api.permitsInput
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.application.workspace.session.transition.DictationTransitions
import com.visionassistant.application.workspace.session.transition.PlaybackTransitions
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

internal class AudioActions(
    private val scope: CoroutineScope,
    private val ui: PlaybackTransitions,
    dictation: DictationTransitions,
    private val speech: SpeechController,
    private val setupCueSpeaker: SetupCueSpeaker = object : SetupCueSpeaker {},
    timing: () -> SessionTimingPolicy = { SessionTimingPolicy() },
    private val haptics: HapticFeedback,
    private val isPiperReady: () -> Boolean = { true },
) {
    private val state get() = ui.current
    private val guides = GuidePlayback(scope, ui, speech, timing)
    private var lastDialog: Long? = null

    private val voiceInput: VoiceInputActions = VoiceInputActions(
        scope = scope,
        ui = dictation,
        speech = speech,
        onPlayCue = ::readDraft,
        onFeedback = ::feedback,
        onResetAudioForCancel = {
            guides.resetTip()
            guides.cancelPause()
            streamCoordinator.cancelStream(stopAudio = false)
            speech.stopAudioImmediately()
            setupCueSpeaker.stop()
        },
    )

    private val streamCoordinator: AudioStreamCoordinator = AudioStreamCoordinator(
        scope = scope,
        ui = ui,
        speech = speech,
        guides = guides,
        onAudioFocusLostWhileRecording = { cancel(notify = false) },
    )

    /** Only the foreground dialog may speak while its window is open. */
    fun prompt(event: Action.PromptVisible) {
        val allowSetupPrompt = state.prompt == Prompt.MobileData || state.prompt is Prompt.PortableVision
        if (!state.foreground || state.recording || state.prompt == null || event.id != state.promptId ||
            event.words.isBlank() || (!state.setup.ready && !allowSetupPrompt) || speech.shouldYieldToTalkBack()) return
        if (!event.manual && event.id == lastDialog) return
        lastDialog = event.id
        if (!state.setup.ready && !isPiperReady()) {
            setupCueSpeaker.stop()
            setupCueSpeaker.speakSetupCue(event.words, state.settings.preferences.speechSpeedScale)
            return
        }
        val stop = event.manual && speech.isSpeaking.value
        interrupt()
        if (!stop) speech.speakSingle(scope, event.words, manualReplay = true)
    }

    private fun readDraft(text: String, coach: Boolean) {
        val guide = state.currentGuide?.takeIf { coach }
        if (guide == null) {
            play(text)
            return
        }
        // A voice commit and the first layout pass can arrive in either order.
        // Acknowledge the actual transcription before demonstrating the selected signal.
        guides.claim(guide)
        val words = if (guide.tip.signal == null) text else "$text ${guides.describe(guide)}"
        playInstruction(guide, words)
    }

    private fun playGuide(hint: FirstUse.Guide) = playInstruction(hint, guides.describe(hint))

    private fun playInstruction(hint: FirstUse.Guide, words: String) {
        play(words, SpeechPurpose.HINT, onPlayed = { demonstrate(hint) })
    }

    /** A signal belongs to a specific instruction. Never let it trail into a recording or live search. */
    private fun demonstrate(hint: FirstUse.Guide) {
        val signal = hint.tip.signal ?: return
        if (state.currentGuide?.address != hint.address || state.prompt != null || !state.foreground ||
            state.recording || state.session?.busy == true) return
        haptics.emit(signal, state.settings.preferences.hapticFeedback)
    }

    fun playSignal(event: Action.PlayHintSignal) {
        val hint = state.currentGuide ?: return
        if (hint.address != event.address || hint.tip.signal == null || !state.foreground ||
            state.prompt != null || state.recording || state.session?.busy == true ||
            !state.settings.preferences.hapticFeedback) return
        // A sample replaces its own narration. It must never cancel an unrelated result.
        if (state.readingHint) interrupt() else if (state.playback.speaking) return
        guides.claim(hint)
        demonstrate(hint)
    }

    fun presentHint(event: Action.PresentHint, afterOverview: () -> Unit = {}) {
        val hint = guides.visible(event) ?: return
        if (hint.overview == null) return playGuide(hint)
        play(guides.describe(hint), SpeechPurpose.HINT, onPlayed = {
            guides.afterOverview(hint, afterOverview)
        })
    }

    fun repeatHint() {
        if (state.recording || state.searchPausedForReader) return
        val hint = state.currentGuide ?: return
        // TalkBack has no completion callback. Its user starts the example explicitly.
        if (hint.tip.signal != null && speech.shouldYieldToTalkBack()) return demonstrate(hint)
        playInstruction(hint, guides.replay() ?: return)
    }

    fun suppressCurrentGuide() = guides.suppressCurrentGuide()

    fun featureVisible(key: GuideKey) {
        play(guides.featureEntry(key) ?: return, SpeechPurpose.FEATURE)
    }

    fun streamChunk(chunk: String) = streamCoordinator.streamChunk(chunk)

    fun finishStreamAndPresent(
        text: String,
        announce: Boolean = true,
        exactMatchWithStream: Boolean = true,
        trailingStreamCue: String? = null,
    ) {
        val delivered = streamCoordinator.finishStream(
            text, announce, exactMatchWithStream, trailingStreamCue, ::playGuide,
        )
        if (!delivered) present(text, announce)
    }

    fun cancelStream(stopAudio: Boolean = true) = streamCoordinator.cancelStream(stopAudio)

    fun interrupt(resetVisit: Boolean = false) {
        guides.cancelPause()
        streamCoordinator.cancelStream(stopAudio = false)
        speech.stopPlayback()
        setupCueSpeaker.stop()
        ui.interrupted()
        if (resetVisit) guides.resetVisit()
    }

    private fun play(
        text: String,
        purpose: SpeechPurpose = SpeechPurpose.NONE,
        turn: Int? = null,
        onPlayed: (() -> Unit)? = null,
    ): Job? {
        if (text.isBlank()) return null
        return startManual(purpose, turn, { text }) {
            speech.speakSingle(scope, text, manualReplay = true, onPlayed = onPlayed)
        }
    }

    /** Keep a single owner for speech, dock controls and accessibility focus.
     * Only the reader needs a whole article as one string. Piper streams its paragraphs. */
    private fun startManual(
        purpose: SpeechPurpose,
        turn: Int? = null,
        words: () -> String,
        start: () -> Job,
    ): Job? {
        if (!state.foreground || state.recording || state.prompt != null) return null
        guides.cancelPause()
        streamCoordinator.cancelStream(stopAudio = false)
        ui.clearOwnership()
        if (speech.shouldYieldToTalkBack()) {
            speech.stopPlayback()
            ui.reader(words(), purpose == SpeechPurpose.HINT, turn)
            return null
        }
        val job = start()
        val speaking = speech.isSpeaking.value
        ui.reading(speaking, if (speaking) purpose else SpeechPurpose.NONE, turn)
        return job
    }

    fun present(text: String, announce: Boolean = true) {
        guides.cancelPause()
        val foreground = state.foreground && !state.recording && state.prompt == null && ui.session?.zoomed != true
        val eligible = foreground && announce
        val reader = eligible && speech.shouldYieldToTalkBack()
        val live = reader && (state.settings.preferences.autoReadResult || ui.session?.following == true)
        ui.present(text, live, announce)
        if (state.prompt != null) return // Preserve the decision prompt until a choice is made.
        if (eligible) {
            val hint = guides.resultGuide(state)
            if (hint != null) return presentGuidedResult(text, hint, reader)
        }
        when {
            reader -> {
                speech.stopPlayback()
                if (!live) ui.reader("Đã có kết quả.")
            }
            eligible && state.settings.preferences.autoReadResult -> {
                speech.speakSingle(scope, text)
                ui.speaking(speech.isSpeaking.value)
            }
            eligible && state.settings.preferences.showGuides && ui.session?.following == false ->
                play(DailyText.received)
            announce -> speech.stopPlayback()
        }
    }

    private fun presentGuidedResult(text: String, hint: FirstUse.Guide, reader: Boolean) {
        guides.claim(hint)
        val autoRead = state.settings.preferences.autoReadResult
        val result = if (autoRead || hint.address.route == FirstUse.Route.TRACK) text else "Đã có kết quả."
        if (reader) {
            play(result + "\n" + guides.describe(hint), SpeechPurpose.HINT)
            return
        }
        val playback = play(result, if (autoRead) SpeechPurpose.NONE else SpeechPurpose.HINT) ?: return
        guides.afterResult(playback, hint, ::playGuide)
    }

    fun stopSetupFallback() = setupCueSpeaker.stop()

    fun shutdownSetupFallback() = setupCueSpeaker.shutdown()

    val isSpeakingNow: Boolean get() = speech.isSpeaking.value

    fun announceSetupCue(cue: String) {
        if (!state.foreground || state.prompt != null || state.recording || cue.isBlank() ||
            speech.shouldYieldToTalkBack() || state.setup.ready) return
        if (isPiperReady()) {
            setupCueSpeaker.shutdown()
            if (state.page == Page.SETUP || state.waitingForVision) {
                speech.speakSingle(scope, cue, manualReplay = true)
            }
            return
        }
        // SystemTtsFallback is strictly scoped to pre-Piper Page.SETUP when TalkBack is off.
        if (state.page == Page.SETUP) {
            setupCueSpeaker.speakSetupCue(cue, state.settings.preferences.speechSpeedScale)
        }
    }

    fun announceProcessingCue(cue: String) {
        if (!state.foreground || state.prompt != null || state.recording || cue.isBlank() ||
            !state.settings.preferences.autoReadResult || speech.isSpeaking.value) return
        if (speech.shouldYieldToTalkBack()) {
            ui.reader(cue)
        } else {
            speech.speakSingle(scope, cue)
        }
    }

    /** The visible warning or the switch owns TalkBack. Only speak with the app when it is the sole reader. */
    fun feedback(text: String): Job? {
        if (speech.shouldYieldToTalkBack() || state.currentGuide != null && state.readingHint) return null
        return play(text, SpeechPurpose.FEEDBACK)
    }

    /** Routes short F5 Visual Sonar status cues without clashing with TalkBack (`touchExploration`). */
    fun announceSonarCue(text: String, tone: Tone = Tone.NORMAL): Job? {
        if (!state.foreground || state.prompt != null || state.recording || text.isBlank()) return null
        ui.note(text, tone)
        return feedback(text)
    }

    /** Displays raw F5 Visual Sonar answer and awaits spoken completion so the follow-up earcon never overlaps speech. */
    suspend fun presentSonarScanAndAwait(displayOutput: String, spokenText: String) {
        if (!state.foreground || state.prompt != null || state.recording) return
        val reader = speech.shouldYieldToTalkBack()
        ui.sonar(displayOutput)
        if (reader) {
            speech.stopPlayback()
            if (spokenText.isNotBlank()) ui.reader(spokenText)
            return
        }
        guides.cancelPause()
        streamCoordinator.cancelStream(stopAudio = false)
        val job = speech.speakSingle(scope, spokenText, manualReplay = ui.session?.following == true)
        ui.speaking(speech.isSpeaking.value)
        job.join()
    }

    private var lastSevereThermalAlertAtMs: Long? = null

    /** Non-spammy Vietnamese voice/status warning throttled once per severe thermal episode (or cooldown). */
    fun warnSevereThermalIfNeeded(
        isSevere: Boolean,
        nowMs: Long,
        cooldownMs: Long,
        updateNotice: Boolean = true,
    ): Boolean {
        if (!isSevere) {
            lastSevereThermalAlertAtMs = null
            return false
        }
        val last = lastSevereThermalAlertAtMs
        if (last != null && nowMs - last < cooldownMs) return false
        lastSevereThermalAlertAtMs = nowMs
        val warning = "Thiết bị đang quá nóng, tốc độ xử lý có thể chậm lại. Hãy để máy nghỉ bớt nếu cần."
        if (updateNotice) ui.note(warning, Tone.WARNING)
        if (!speech.shouldYieldToTalkBack() && state.foreground && state.prompt == null &&
            !state.recording && !speech.isSpeaking.value
        ) {
            speech.speakSingle(scope, warning, manualReplay = true)
        }
        return true
    }

    fun playFeatureGuide() {
        val session = ui.session ?: return
        if (!state.permitsInput(Action.HearInstructions)) return
        val article = ListeningGuide.forSession(state, session)
        if (session.following && speech.shouldYieldToTalkBack()) {
            guides.cancelPause()
            streamCoordinator.cancelStream(stopAudio = false)
            ui.clearOwnership()
            speech.readerArticle(scope) { ui.readWhileSearchPaused(article.joinToString(" ")) }
            return
        }
        val playback = startManual(SpeechPurpose.FEATURE, words = { article.joinToString(" ") }) {
            speech.speakArticle(scope, article)
        }
        if (session.following && playback?.isActive == true) ui.clearFinderPosition()
    }

    fun sampleVoice() {
        if (state.page != Page.SETTINGS || !state.foreground || state.prompt != null ||
            state.recording || speech.shouldYieldToTalkBack() || !state.setup.ready) return
        if (speech.isSpeaking.value && state.playback.speechPurpose == SpeechPurpose.SAMPLE) {
            interrupt()
            return
        }
        interrupt()
        ui.message("")
        play(DailyText.sample, SpeechPurpose.SAMPLE)
    }

    fun readAnswer(turn: Int, includeQuestion: Boolean) {
        val session = ui.session ?: return
        if (!session.chatVisible || session.busy || state.recording || session.zoomed || state.prompt != null) return
        val answer = session.conversation.transcript.firstOrNull { it.turnIndex == turn } ?: return
        ui.silenceLiveResult()
        val prefix = if (session.previousResult) "Ảnh trước. " else ""
        if (!includeQuestion && speech.isSpeaking.value && state.playback.playingTurn == turn) {
            interrupt()
            return
        }
        val pair = if (includeQuestion) "Câu hỏi. ${answer.userQuestion.trimEnd('.', '?', '!', ' ')}. Câu trả lời. " else ""
        play(prefix + pair + answer.assistantAnswer, turn = turn)
    }

    fun manual() {
        val session = ui.session ?: return
        if (state.recording) return
        if (state.searchPausedForReader) {
            interrupt()
            return
        }
        if (state.playback.speakerStopsSpeech(speech.isSpeaking.value)) {
            interrupt()
            return
        }
        val camera = Instructions.cameraDirections(session, state.settings.access.camera)
        val advice = Instructions.lightAdvice(state)
        val text = when {
            session.hasDraft && (session.chatVisible || camera.isBlank()) -> session.draft.trim()
            advice != null -> {
                play(advice, SpeechPurpose.FEATURE)
                return
            }
            session.previousResult && session.canReadResult -> "Đây là kết quả ảnh trước. ${session.replayText}"
            session.canReadResult -> session.replayText
            camera.isNotBlank() -> camera
            session.notice.isNotEmpty() -> session.notice
            session.following -> Instructions.status(session, state.playback.voice)
            session.busy -> return
            else -> {
                play(Instructions.help(state, session), SpeechPurpose.FEATURE)
                return
            }
        }
        play(text, if (state.guideKey != null) SpeechPurpose.FEATURE else SpeechPurpose.NONE)
    }

    fun record(confirmed: Boolean = false): Unit = voiceInput.record(confirmed)

    fun finish(): Unit = voiceInput.finish()

    fun cancel(notify: Boolean = false): Unit = voiceInput.cancel(notify)
}
