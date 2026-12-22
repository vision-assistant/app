package com.visionassistant.infrastructure.android.audio

import android.content.Context
import android.media.AudioManager
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Ownership stays with one playback coroutine until the last frame drains or focus/output route is lost. */
internal class SpeechOutput internal constructor(
    private val host: AudioOutputHost,
    private val haptics: HapticFeedback? = null,
    private val timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
    private val hapticEnabled: () -> Boolean = { true },
    private val onAlert: (SpeechAudioAlert) -> Unit = {},
) {
    constructor(
        context: Context,
        haptics: HapticFeedback? = null,
        timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
        hapticEnabled: () -> Boolean = { true },
        onAlert: (SpeechAudioAlert) -> Unit = {},
    ) : this(AndroidAudioOutputHost(context), haptics, timingPolicy, hapticEnabled, onAlert)

    private val writer = Mutex()
    private val active = AtomicReference<Utterance?>(null)

    /** A late focus/noisy callback must never stop a subsequent utterance. */
    private class Utterance {
        var track: PlaybackTrack? = null
            @Synchronized set

        @Synchronized fun pause() {
            track?.pauseAndFlush()
            track = null
        }
    }

    fun stop() {
        active.getAndSet(null)?.pause()
    }

    private fun interrupt(owner: Utterance, alert: SpeechAudioAlert) {
        if (!active.compareAndSet(owner, null)) return
        owner.pause()
        if (alert == SpeechAudioAlert.AUDIO_BECOMING_NOISY) {
            haptics?.emit(HapticSignal.WARNING_DOUBLE_PULSE, hapticEnabled())
        }
        onAlert(alert)
    }

    suspend fun play(
        pcm: ShortArray,
        speedScale: Float = 1f,
        current: () -> Boolean,
        firstProgress: (() -> Unit)? = null,
    ): Boolean = writer.withLock {
        if (pcm.isEmpty() || !current()) return@withLock false
        if (host.isOutputMuted()) {
            // Keep muted-device tactile warning discoverable even when audio/earcons cannot be heard.
            haptics?.emit(HapticSignal.AUDIO_MUTED_ALERT, true)
            onAlert(SpeechAudioAlert.MUTED_VOLUME)
            return@withLock false
        }
        val minimum = host.minBufferBytes()
        if (minimum <= 0) return@withLock false
        val owner = Utterance()
        active.set(owner)
        try {
            withFocus(owner) {
                if (!current() || active.get() !== owner) return@withFocus false
                // Prepared PCM already has its target duration. There is only one speed clock.
                val track = host.createTrack(SpeechTiming.bufferBytes(minimum, 1f), 1f) ?: return@withFocus false
                try {
                    if (!track.isInitialized) return@withFocus false
                    owner.track = track
                    val playback = PcmPlayback(track, host::elapsedMs, timingPolicy.ttsAudioPollMs)
                    playback.writeAndDrain(pcm, { active.get() === owner && current() }, firstProgress)
                } finally {
                    active.compareAndSet(owner, null)
                    owner.pause()
                    track.release()
                }
            }
        } finally {
            active.compareAndSet(owner, null)
        }
    }

    private suspend fun withFocus(owner: Utterance, play: suspend () -> Boolean): Boolean {
        val token = host.requestTransientFocus { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    interrupt(owner, SpeechAudioAlert.AUDIO_FOCUS_LOST)
            }
        }
        if (token == null) {
            interrupt(owner, SpeechAudioAlert.AUDIO_FOCUS_LOST)
            return false
        }
        try {
            val noisy = host.registerBecomingNoisy { interrupt(owner, SpeechAudioAlert.AUDIO_BECOMING_NOISY) }
            return try {
                play()
            } finally {
                runCatching { noisy.close() }
            }
        } finally {
            host.abandonFocus(token)
        }
    }
}
