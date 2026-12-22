package com.visionassistant.infrastructure.android.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class PauseDetectorPolicy(
    val ambientAdaptWindowMs: Int = 600,
    val ambientMaxMinRatio: Double = 2.2,
)

/** Detect a pause for hands-free input. Only the recognizer decides whether the buffer contains speech. */
internal class PauseDetector(
    private val sampleRate: Int,
    private val policy: SpeechAudioPolicy = SpeechAudioPolicy(),
    private val detectorPolicy: PauseDetectorPolicy = PauseDetectorPolicy(),
) {
    private var speechSamples = 0
    private var quietSamples = 0
    private var calibratedSamples = 0
    private var calibrationWeightedRms = 0.0
    private val calibrationTargetSamples = sampleRate * policy.calibrationWindowMs / 1000
    private val minVoiceSamples = sampleRate * policy.minVoiceSamplesMs / 1000
    private val hangoverSamples = sampleRate * policy.hangoverMs / 1000
    private val ambientAdaptSamples = sampleRate * detectorPolicy.ambientAdaptWindowMs / 1000
    private var lowBandWindowSamples = 0
    private var lowBandWeightedRms = 0.0
    private var lowBandCandidateSpeechSamples = 0
    private var lowBandMinRms = Double.MAX_VALUE
    private var lowBandMaxRms = 0.0
    var noiseFloor = policy.initialNoiseFloor
        private set

    private fun resetLowBandWindow() {
        lowBandWindowSamples = 0
        lowBandWeightedRms = 0.0
        lowBandCandidateSpeechSamples = 0
        lowBandMinRms = Double.MAX_VALUE
        lowBandMaxRms = 0.0
    }

    fun append(rms: Double, n: Int): Boolean {
        if (n <= 0 || !rms.isFinite()) return false
        val onset = (noiseFloor * policy.onsetMultiplier).coerceIn(policy.onsetMin, policy.onsetMax)
        if (rms >= onset) {
            speechSamples += n
            quietSamples = 0
            if (rms <= policy.noiseMax) {
                lowBandWindowSamples += n
                lowBandWeightedRms += rms * n
                lowBandCandidateSpeechSamples += n
                if (rms < lowBandMinRms) lowBandMinRms = rms
                if (rms > lowBandMaxRms) lowBandMaxRms = rms
                if (lowBandWindowSamples >= ambientAdaptSamples &&
                    lowBandMinRms > 0.0 &&
                    lowBandMaxRms <= lowBandMinRms * detectorPolicy.ambientMaxMinRatio
                ) {
                    noiseFloor = (lowBandWeightedRms / lowBandWindowSamples).coerceIn(policy.noiseMin, policy.noiseMax)
                    speechSamples = (speechSamples - lowBandCandidateSpeechSamples).coerceAtLeast(0)
                    calibratedSamples = maxOf(calibratedSamples, calibrationTargetSamples)
                    if (speechSamples >= minVoiceSamples) {
                        quietSamples += lowBandWindowSamples
                    }
                    resetLowBandWindow()
                    return calibratedSamples >= calibrationTargetSamples &&
                        speechSamples >= minVoiceSamples &&
                        quietSamples >= hangoverSamples
                }
            } else {
                resetLowBandWindow()
            }
            return false
        }
        resetLowBandWindow()
        if (calibratedSamples < calibrationTargetSamples) {
            calibrationWeightedRms += rms * n
            calibratedSamples += n
            noiseFloor = (calibrationWeightedRms / calibratedSamples).coerceIn(policy.noiseMin, policy.noiseMax)
        } else {
            noiseFloor = (noiseFloor * (1.0 - policy.noiseEmaAlpha) + rms * policy.noiseEmaAlpha)
                .coerceIn(policy.noiseMin, policy.noiseMax)
        }
        quietSamples += n
        return calibratedSamples >= calibrationTargetSamples &&
            speechSamples >= minVoiceSamples &&
            quietSamples >= hangoverSamples
    }
}

internal class Microphone(
    private val feedback: AndroidHapticFeedback,
    private val policy: SpeechAudioPolicy = SpeechAudioPolicy(),
    private val timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
    private val context: Context? = null,
    private val isTouchExploration: () -> Boolean = { false },
) {
    private val recording = Mutex()
    private val finished = AtomicBoolean(false)
    @Volatile private var haptics = true

    /** Reset before dispatch to a worker so a quick tap on Finish is not lost. */
    fun arm(hapticEnabled: Boolean) {
        haptics = hapticEnabled
        finished.set(false)
    }
    fun finish() { finished.set(true) }

    @SuppressLint("MissingPermission")
    suspend fun capture(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
        hangoverMs: Int = policy.hangoverMs,
        onSpeechCaptured: () -> Unit = {},
        recognize: suspend (FloatArray) -> SttResult,
    ): SttResult = recording.withLock {
        if (!shouldContinue()) return@withLock SttResult(SttStatus.CANCELLED)
        val rate = policy.sampleRateHz
        val maxInputMs = timingPolicy.voiceInputLimitMs + policy.maxInputMarginMs
        val duration = maxDurationMs.coerceIn(1L, maxInputMs)
        val samples = FloatArray((duration * rate / 1_000L).toInt())
        try {
            val count = record(samples, duration, hangoverMs, shouldContinue)
                ?: return@withLock SttResult(SttStatus.MIC_HARDWARE_UNAVAILABLE)
            if (!shouldContinue()) return@withLock SttResult(SttStatus.CANCELLED)
            if (haptics) feedback.microphonePulse(open = false)
            if (count < rate * policy.minVoiceSamplesMs / 1_000) return@withLock SttResult(SttStatus.EMPTY_SPEECH)
            onSpeechCaptured()
            val trimmed = samples.copyOf(count)
            try { recognize(trimmed) } finally { trimmed.fill(0f) }
        } finally {
            samples.fill(0f)
        }
    }

    /** Release the recording route before recognition, including after permission loss. */
    @SuppressLint("MissingPermission")
    private suspend fun record(
        samples: FloatArray, duration: Long, hangoverMs: Int, shouldContinue: () -> Boolean,
    ): Int? {
        val rate = policy.sampleRateHz
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        val bufferBytes = maxOf(minimum * 2, policy.blockSamples * Short.SIZE_BYTES * 2)
        val block = ShortArray(policy.blockSamples)
        val manager = context?.getSystemService(AudioManager::class.java)
        val recorder = openAudioRecorder(rate, bufferBytes) ?: return null
        var focus: AudioFocusRequest? = null
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return null
            feedback.setRecording(true)
            focus = manager?.let(::requestFocus)
            if (isTouchExploration()) delay(maxOf(policy.touchExplorationMicSettleMs, 650L))
            currentCoroutineContext().ensureActive()
            if (!shouldContinue() || finished.get()) return 0
            // Emit the 38 ms tactile pulse before starting recording so vibration does not bias the noise floor.
            if (haptics && shouldContinue()) {
                feedback.microphonePulse(open = true)
                delay(50L)
            }
            currentCoroutineContext().ensureActive()
            if (!shouldContinue() || finished.get()) return 0
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null
            val detector = PauseDetector(rate, policy.copy(hangoverMs = hangoverMs))
            return readSamples(recorder, samples, block, detector, SystemClock.elapsedRealtime() + duration, shouldContinue)
        } catch (_: SecurityException) {
            return null
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            return null
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            if (focus != null) runCatching { manager?.abandonAudioFocusRequest(focus) }
            block.fill(0)
            feedback.setRecording(false)
        }
    }

    private fun requestFocus(manager: AudioManager): AudioFocusRequest? {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        return request.takeIf {
            runCatching { manager.requestAudioFocus(it) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private suspend fun readSamples(
        recorder: AudioRecord, samples: FloatArray, block: ShortArray, pauses: PauseDetector,
        end: Long, shouldContinue: () -> Boolean,
    ): Int? {
        var position = 0
        while (position < samples.size && shouldContinue() && !finished.get() && SystemClock.elapsedRealtime() < end) {
            currentCoroutineContext().ensureActive()
            val count = recorder.read(block, 0, minOf(block.size, samples.size - position), AudioRecord.READ_NON_BLOCKING)
            if (count < 0) return null
            if (count == 0) {
                delay(policy.readPollMs)
                continue
            }
            var energy = 0.0
            for (i in 0 until count) {
                val value = block[i] / 32768f
                samples[position++] = value
                energy += value * value
            }
            if (pauses.append(sqrt(energy / count), count)) break
        }
        return position
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecorder(rate: Int, bufferBytes: Int): AudioRecord? {
        if (context?.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_DENIED
        ) {
            return null
        }
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            val candidate = try {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (_: SecurityException) {
                return null
            } catch (_: Throwable) {
                null
            } ?: continue
            if (candidate.state == AudioRecord.STATE_INITIALIZED) return candidate
            runCatching { candidate.release() }
        }
        return null
    }
}
