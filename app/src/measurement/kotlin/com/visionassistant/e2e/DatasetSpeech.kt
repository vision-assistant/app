package com.visionassistant.e2e

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.speech.VietnameseNormalizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

internal fun nanosToMs(nanos: Long) = nanos / 1_000_000.0

private data class LoadedWav16k(val samples: FloatArray, val rms: Double)

/** Reject an incompatible dataset rather than sampling a real microphone or reinterpreting its rate. */
private fun decodeMonoWav16k(bytes: ByteArray): LoadedWav16k? {
    fun tag(offset: Int) = String(bytes, offset, 4, Charsets.US_ASCII)
    if (bytes.size < 44 || tag(0) != "RIFF" || tag(8) != "WAVE") return null
    val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (input.getInt(4) != bytes.size - 8) return null
    var offset = 12
    var pcm16k = false
    while (offset <= bytes.size - 8) {
        val size = input.getInt(offset + 4)
        val start = offset + 8
        if (size !in 0..bytes.size - start) return null
        when (tag(offset)) {
            "fmt " -> {
                if (size < 16 || input.getShort(start).toInt() != 1 || input.getShort(start + 2).toInt() != 1 ||
                    input.getInt(start + 4) != 16_000 || input.getShort(start + 14).toInt() != 16
                ) return null
                pcm16k = true
            }
            "data" -> {
                if (!pcm16k || size < 2 || size % 2 != 0) return null
                input.position(start)
                var energy = 0.0
                val samples = FloatArray(size / 2) {
                    (input.short / 32768.0f).also { energy += it * it }
                }
                return LoadedWav16k(samples, sqrt(energy / samples.size))
            }
        }
        if (start + size == bytes.size) break
        offset = start + size + (size and 1)
    }
    return null
}

internal data class DatasetTranscript(
    val status: String,
    val text: String = "",
    val samples: Int = 0,
    val rms: Double = 0.0,
    val inferMs: Double = 0.0,
)

internal suspend fun transcribeDataset(speech: SpeechEngine, bytes: ByteArray?): DatasetTranscript {
    if (bytes == null) return DatasetTranscript("wav_missing")
    val wav = decodeMonoWav16k(bytes) ?: return DatasetTranscript("wav_invalid")
    if (!speech.isSttReady) return DatasetTranscript("stt_not_ready", samples = wav.samples.size, rms = wav.rms)
    val start = System.nanoTime()
    val result = speech.transcribePcm16k(wav.samples)
    val elapsed = nanosToMs(System.nanoTime() - start)
    val status = if (result.status == SttStatus.SUCCESS) "ok" else result.status.name.lowercase()
    return DatasetTranscript(status, result.transcriptVi, wav.samples.size, wav.rms, elapsed)
}

internal data class SpeechMeasure(
    val ttsReady: Boolean,
    val ttfaMs: Double = 0.0,
    val totalSynthesisMs: Double = 0.0,
    val totalSamples: Int = 0,
    val maxStep: Int = 0,
    val complete: Boolean = false,
)

/** Measure synthesized PCM only. This must never open an audio output. */
internal suspend fun measureClausesTts(
    speech: SpeechEngine,
    text: String,
    speed: Float,
    maxClauseChars: Int,
    now: () -> Long = System::nanoTime,
): SpeechMeasure {
    if (!speech.isTtsReady || text.isBlank()) return SpeechMeasure(speech.isTtsReady)
    val clauses = VietnameseNormalizer.prepareSpeech(text, maxClauseChars)
    if (clauses.isEmpty()) return SpeechMeasure(true, complete = false)
    val started = now()
    var first: Double? = null
    var samples = 0
    var maxStep = 0
    var complete = true
    for (clause in clauses) {
        val pcm = speech.synthesizeClausePcm(clause.piperInput, speed) { true }
        if (pcm == null || pcm.isEmpty()) {
            complete = false
            continue
        }
        if (first == null) first = nanosToMs(now() - started)
        samples += pcm.size
        for (i in 1 until pcm.size) {
            maxStep = maxOf(maxStep, abs(pcm[i].toInt() - pcm[i - 1].toInt()))
        }
    }
    return SpeechMeasure(true, first ?: 0.0, nanosToMs(now() - started), samples, maxStep, complete)
}
