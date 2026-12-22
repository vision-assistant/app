package com.visionassistant.infrastructure.android.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.accessibility.AccessibilityManager
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.domain.speech.HapticAudioPolicy
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.ToneSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal class AndroidHapticFeedback(
    context: Context? = null,
    private val policy: HapticAudioPolicy = HapticAudioPolicy(),
) : HapticFeedback, Closeable {
    private val player = context?.let { ctx ->
        val appContext = ctx.applicationContext
        val a11y = appContext.getSystemService(AccessibilityManager::class.java)
        EarconPlayer(policy) { a11y?.isTouchExplorationEnabled == true }
    }
    @Volatile private var closed = false
    private val vibrator: Vibrator? = when {
        context == null -> null
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else -> {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private val buffers by lazy {
        HapticSignal.entries.associateWith { signal ->
            policy.pattern(signal).tones.takeIf { it.isNotEmpty() }?.let {
                synthesizeEarconPcm(it, policy.earconSampleRateHz, policy.earconFadeMinDivisor)
            }
        }
    }

    internal fun cachedEarconPcm(signal: HapticSignal): ShortArray? = buffers[signal]

    override fun close() {
        closed = true
        player?.close()
    }

    override fun emit(signal: HapticSignal, enabled: Boolean) {
        if (!enabled || closed) return
        val pattern = policy.pattern(signal)
        val pulses = pattern.pulsesMs
        if (pulses.isNotEmpty()) vibrate(signal, pulses, pattern.fallbackMs)
        cachedEarconPcm(signal)?.let { player?.play(it) }
    }

    override suspend fun awaitAudioIdle(maxWaitMs: Long) {
        val current = player ?: return
        if (closed) return
        withContext(Dispatchers.IO) { current.awaitIdle(maxWaitMs) }
    }

    fun setRecording(active: Boolean) { player?.setRecording(active) }

    /** Never play a sound into the recording window. */
    fun microphonePulse(open: Boolean) {
        if (closed) return
        val duration = if (open) policy.microphoneStartMs else policy.microphoneEndMs
        val signal = if (open) HapticSignal.CAPTURE_CONFIRM else HapticSignal.RESULT_READY
        vibrate(signal, listOf(duration), duration)
    }

    private fun vibrate(signal: HapticSignal, pulses: List<Long>, fallbackMs: Long) {
        val device = vibrator?.takeIf { it.hasVibrator() } ?: return
        if (pulses.size > 1) {
            // Android's first element is a delay. Our first element is a pulse.
            val timings = LongArray(pulses.size + 1) { if (it == 0) 0L else pulses[it - 1] }
            if (runCatching { device.vibrate(VibrationEffect.createWaveform(timings, -1)) }.isSuccess) return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val preset = when (signal) {
                HapticSignal.CAPTURE_CONFIRM -> VibrationEffect.EFFECT_CLICK
                HapticSignal.RESULT_READY, HapticSignal.BUSY_REJECT, HapticSignal.THINKING_PULSE -> VibrationEffect.EFFECT_TICK
                HapticSignal.TARGET_CENTERED_PULSE -> VibrationEffect.EFFECT_DOUBLE_CLICK
                HapticSignal.WARNING_DOUBLE_PULSE, HapticSignal.AUDIO_MUTED_ALERT -> VibrationEffect.EFFECT_HEAVY_CLICK
            }
            if (runCatching { device.vibrate(VibrationEffect.createPredefined(preset)) }.isSuccess) return
        }
        runCatching { device.vibrate(VibrationEffect.createOneShot(fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    internal companion object {
        fun synthesizeEarconPcm(
            segments: List<ToneSegment>,
            sampleRateHz: Int = HapticAudioPolicy.SAMPLE_RATE_HZ,
            fadeMinDivisor: Int = HapticAudioPolicy.FADE_DIVISOR,
        ): ShortArray {
            fun samples(ms: Int) = (ms * sampleRateHz) / 1_000
            val out = ShortArray(segments.sumOf { samples(it.durationMs).coerceAtLeast(1) + samples(it.gapAfterMs) })
            var cursor = 0
            for (seg in segments) {
                val n = samples(seg.durationMs).coerceAtLeast(1)
                val fadeSamples = (n / fadeMinDivisor.coerceAtLeast(1)).coerceAtLeast(1)
                val omega = 2.0 * PI * seg.freqHz / sampleRateHz.toDouble()
                for (i in 0 until n) {
                    val env = when {
                        i < fadeSamples -> 0.5 * (1.0 - cos(PI * i / fadeSamples.toDouble()))
                        i >= n - fadeSamples -> 0.5 * (1.0 - cos(PI * (n - 1 - i) / fadeSamples.toDouble()))
                        else -> 1.0
                    }
                    val sample = sin(omega * i) * seg.amplitude * env * Short.MAX_VALUE
                    out[cursor++] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                cursor += samples(seg.gapAfterMs)
            }
            return out
        }
    }
}
