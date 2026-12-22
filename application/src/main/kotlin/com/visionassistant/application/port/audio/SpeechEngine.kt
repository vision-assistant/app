package com.visionassistant.application.port.audio

import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import kotlinx.coroutines.flow.Flow

/** A direct reader receives the clause's text. A PCM synthesizer receives its pronunciation input.
 * Both originate from one segmentation of the original text in the speech pipeline.
 */
interface SpeechEngine {
    val hasMicrophone: Boolean
    val isTtsReady: Boolean
    val isSttReady: Boolean
    suspend fun speakClause(
        clauseVi: String,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): Boolean
    suspend fun synthesizeClausePcm(
        clauseVi: String,
        shouldContinue: () -> Boolean,
    ): ShortArray? = null
    suspend fun synthesizeClausePcm(
        clauseVi: String,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): ShortArray? = synthesizeClausePcm(clauseVi, shouldContinue)
    suspend fun playPreparedPcm(
        pcmSamples: ShortArray,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): Boolean = false
    suspend fun releaseCaches() = Unit
    fun stopAudio()
    suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
    ): SttResult
    suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
        hangoverMs: Int,
        onSpeechCaptured: () -> Unit,
    ): SttResult = transcribeUtterance(maxDurationMs, shouldContinue).also { onSpeechCaptured() }
    fun armVoiceInput(hapticEnabled: Boolean) = Unit
    fun finishInput() = Unit
    suspend fun transcribePcm16k(pcm16k: FloatArray): SttResult = SttResult(status = SttStatus.EMPTY_SPEECH)
    val supportsPreparedSpeech: Boolean get() = false
    val audioAlerts: Flow<SpeechAudioAlert> get() = kotlinx.coroutines.flow.emptyFlow()
}
