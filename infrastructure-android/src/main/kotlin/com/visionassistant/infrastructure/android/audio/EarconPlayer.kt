package com.visionassistant.infrastructure.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.visionassistant.domain.speech.HapticAudioPolicy
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A single, interruptible audio owner. Static buffers are prepared before playback. */
internal class EarconPlayer(
    private val policy: HapticAudioPolicy,
    private val isAccessibilityActive: () -> Boolean = { false },
) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "va-earcon").apply { isDaemon = true }
    }
    private val generation = AtomicLong()
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var microphoneActive = false
    private var playing: AudioTrack? = null
    private var pendingCount = 0

    /** The recorder owns this gate from before startRecording through stop().
     * Invalidate pending writes and synchronously stop a note that has started. */
    fun setRecording(active: Boolean) = lock.withLock {
        microphoneActive = active
        if (active) {
            invalidateLocked()
            stopCurrent()
        }
    }

    private fun stopCurrent() {
        val track = playing ?: return
        playing = null
        changed.signalAll()
        runCatching { track.stop() }
    }

    private fun invalidateLocked(): Long {
        val ticket = generation.incrementAndGet()
        changed.signalAll()
        return ticket
    }

    fun play(pcm: ShortArray) {
        if (pcm.isEmpty() || executor.isShutdown) return
        val ticket = lock.withLock {
            if (microphoneActive) return
            pendingCount++
            invalidateLocked()
        }
        try {
            executor.execute {
                try {
                    if (!isCurrent(ticket)) return@execute
                    try {
                        playOnce(ticket, pcm)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (_: RuntimeException) {
                        // Audio routes can disappear while switching devices. Vibration is independent.
                    }
                } finally {
                    lock.withLock {
                        if (pendingCount > 0) pendingCount--
                        changed.signalAll()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // close() won the race with submission.
            lock.withLock {
                if (pendingCount > 0) pendingCount--
                changed.signalAll()
            }
        }
    }

    fun awaitIdle(maxWaitMs: Long = 320L) {
        if (maxWaitMs <= 0L || executor.isShutdown) return
        var remainingNs = TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
        lock.withLock {
            while ((playing != null || pendingCount > 0) && remainingNs > 0L && !executor.isShutdown) {
                try {
                    remainingNs = changed.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun isCurrent(ticket: Long) = !executor.isShutdown && generation.get() == ticket

    private fun playOnce(ticket: Long, pcm: ShortArray) {
        val track = staticTrack(policy.earconSampleRateHz, pcm.size, isAccessibilityActive())
        try {
            if (!isCurrent(ticket) || !load(track, pcm) || !isCurrent(ticket)) return
            val durationMs = pcm.size * 1_000L / policy.earconSampleRateHz
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(durationMs + policy.earconSleepBufferMs)
            lock.withLock {
                if (!isCurrent(ticket) || microphoneActive) return
                track.play()
                playing = track
                try {
                    while (isCurrent(ticket) && remainingNs > 0L) remainingNs = changed.awaitNanos(remainingNs)
                } finally {
                    stopCurrent()
                }
            }
        } finally {
            track.release()
        }
    }

    override fun close() {
        lock.withLock {
            invalidateLocked()
            stopCurrent()
        }
        executor.shutdownNow()
    }

    companion object {
        fun staticTrack(sampleRate: Int, samples: Int, accessibilityActive: Boolean = false): AudioTrack =
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(
                        if (accessibilityActive) AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(samples * Short.SIZE_BYTES)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

        fun load(track: AudioTrack, pcm: ShortArray): Boolean {
            // MODE_STATIC starts in STATE_NO_STATIC_DATA until the first successful write.
            if (track.state == AudioTrack.STATE_UNINITIALIZED || pcm.isEmpty()) return false
            return track.write(pcm, 0, pcm.size) == pcm.size && track.state == AudioTrack.STATE_INITIALIZED
        }
    }
}
