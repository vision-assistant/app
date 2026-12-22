package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.workspace.input.FieldSnapshotToken
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SpeechController(
    private val speechEngine: SpeechEngine,
    private val preferencesProvider: () -> AppPreferences = { AppPreferences() },
    private val policy: SessionTimingPolicy = SessionTimingPolicy(),
    private val isTalkBackActiveProvider: () -> Boolean = { false },
    private val audioPolicy: SpeechAudioPolicy = SpeechAudioPolicy(),
    compute: CoroutineContext = EmptyCoroutineContext,
) {
    private val utteranceGeneration = AtomicLong(0L)
    private var activeSpeechJob: Job? = null
    private val articleOwner = MutableStateFlow<Long?>(null)
    internal val activeArticle: StateFlow<Long?> = articleOwner.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _ttsUnavailableEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val ttsUnavailableEvents: SharedFlow<Unit> = _ttsUnavailableEvents.asSharedFlow()

    private val pipeline = SpeechPipeline(
        speechEngine, compute, policy.ttsMaxClauseChars, audioPolicy.clauseLookaheadChars,
        speed = { AppPreferences.speechStop(preferencesProvider().speechSpeedScale) },
        onUnavailable = { _ttsUnavailableEvents.tryEmit(Unit) },
    )

    val audioAlerts: Flow<SpeechAudioAlert> get() = speechEngine.audioAlerts

    /** The app never starts a competing voice when the system is exploring by touch. */
    fun shouldYieldToTalkBack(): Boolean = isTalkBackActiveProvider()

    suspend fun awaitPlaybackIdle() {
        if (_isSpeaking.value) _isSpeaking.first { !it }
    }

    fun stopPlayback() {
        if (!_isListening.value) stopAudioImmediately()
    }

    fun stopAudioImmediately(): Long {
        val nextGen = utteranceGeneration.incrementAndGet()
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        articleOwner.value = null
        speechEngine.stopAudio()
        _isSpeaking.value = false
        _isListening.value = false
        return nextGen
    }

    fun speakSingle(
        scope: CoroutineScope,
        rawText: String,
        manualReplay: Boolean = false,
        onPlayed: (() -> Unit)? = null,
    ): Job {
        if (rawText.isBlank()) return scope.launch {}
        return startSpeech(scope, flowOf(rawText), segmented = true, manualReplay, onPlayed)
    }

    /** One cancellable playback for the whole lesson, even when the dock label changes. */
    internal fun speakArticle(scope: CoroutineScope, paragraphs: List<String>): Job =
        startSpeech(scope, paragraphs.asFlow(), segmented = true, manual = true, article = true)

    /** Hold the same finder gate used by Piper, without starting a second voice. */
    internal fun readerArticle(scope: CoroutineScope, untilDismissed: suspend () -> Unit) {
        if (!scope.isActive || !shouldYieldToTalkBack() || _isListening.value) return
        val generation = stopAudioImmediately()
        articleOwner.value = generation
        activeSpeechJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                untilDismissed()
            } finally {
                articleOwner.compareAndSet(generation, null)
            }
        }
    }

    internal suspend fun awaitArticleIdle() {
        articleOwner.first { it == null }
    }

    fun speakStream(
        scope: CoroutineScope,
        clauseFlow: Flow<String>,
        preSplitClauses: Boolean = false,
    ): Job = startSpeech(scope, clauseFlow, preSplitClauses)

    private fun startSpeech(
        scope: CoroutineScope,
        text: Flow<String>,
        segmented: Boolean,
        manual: Boolean = false,
        onPlayed: (() -> Unit)? = null,
        article: Boolean = false,
    ): Job {
        // A manual replay overrides automatic reading, never the reader or an active microphone.
        if (!scope.isActive || shouldYieldToTalkBack() || _isListening.value ||
            (!manual && !preferencesProvider().autoReadResult)
        ) return scope.launch {}
        val gen = stopAudioImmediately()
        if (!speechEngine.isTtsReady) {
            _ttsUnavailableEvents.tryEmit(Unit)
            return scope.launch {}
        }
        _isSpeaking.value = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val played = pipeline.play(text, segmented) {
                    utteranceGeneration.get() == gen && !_isListening.value && !shouldYieldToTalkBack()
                }
                if (played && utteranceGeneration.get() == gen) onPlayed?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (utteranceGeneration.get() == gen) _ttsUnavailableEvents.tryEmit(Unit)
            } finally {
                if (utteranceGeneration.get() == gen) _isSpeaking.value = false
            }
        }
        activeSpeechJob = job
        if (article) {
            articleOwner.value = gen
            job.invokeOnCompletion { articleOwner.compareAndSet(gen, null) }
        }
        if (!job.start() && utteranceGeneration.get() == gen) _isSpeaking.value = false
        return job
    }

    fun startVoiceInput(
        scope: CoroutineScope,
        token: FieldSnapshotToken,
        epochProvider: () -> Long,
        currentFieldTextProvider: () -> String,
        onTranscriptCommitted: (String) -> Unit,
        onCaptureFailed: (SttStatus) -> Unit,
        onConflictKeptUserEdit: () -> Unit = {},
        onSpeechCaptured: () -> Unit = {},
    ): Job {
        if (!scope.isActive) return scope.launch {}
        val gen = stopAudioImmediately()
        speechEngine.armVoiceInput(preferencesProvider().hapticFeedback)
        _isListening.value = true
        val hangoverMs = if (token.fieldId == com.visionassistant.domain.task.FeatureMode.VQA.routeKey) {
            audioPolicy.vqaHangoverMs
        } else {
            audioPolicy.hangoverMs
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                speechEngine.transcribeUtterance(
                    maxDurationMs = policy.voiceInputLimitMs,
                    shouldContinue = { utteranceGeneration.get() == gen },
                    hangoverMs = hangoverMs,
                    onSpeechCaptured = {
                        if (utteranceGeneration.get() == gen) onSpeechCaptured()
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SttResult(SttStatus.ENGINE_UNAVAILABLE)
            } finally {
                if (utteranceGeneration.get() == gen) {
                    _isListening.value = false
                }
            }

            if (utteranceGeneration.get() != gen || result.status == SttStatus.CANCELLED) {
                return@launch
            }
            if (epochProvider() != token.epochAtStart) {
                return@launch
            }
            if (!token.canCommitTranscript(epochProvider(), currentFieldTextProvider())) {
                onConflictKeptUserEdit()
                return@launch
            }

            if (result.status == SttStatus.SUCCESS) {
                onTranscriptCommitted(result.transcriptVi)
            } else {
                onCaptureFailed(result.status)
            }
        }
        activeSpeechJob = job
        if (!job.start() && utteranceGeneration.get() == gen) stopAudioImmediately()
        return job
    }

    fun finishVoiceInput() {
        if (_isListening.value) speechEngine.finishInput()
    }
}
