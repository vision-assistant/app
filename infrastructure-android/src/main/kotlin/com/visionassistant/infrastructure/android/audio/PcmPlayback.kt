package com.visionassistant.infrastructure.android.audio

import com.visionassistant.infrastructure.android.audio.SpeechTiming.CHUNK
import kotlinx.coroutines.delay

/** Prime a non-blocking mono track before play, then wait until the last voice frame has passed.
 * A short utterance on a deep route may need silence AFTER the PCM to cross the startup threshold.
 * That padding is never included in the drain target, the user's PCM, or the first-frame metric.
 */
internal class PcmPlayback(
    private val track: PlaybackTrack,
    private val elapsedMs: () -> Long,
    private val pollMs: Long,
) {
    suspend fun writeAndDrain(
        pcm: ShortArray,
        current: () -> Boolean,
        firstProgress: (() -> Unit)?,
    ): Boolean {
        val threshold = track.startThresholdFrames.coerceAtLeast(1)
        val frames = maxOf(pcm.size, threshold)
        val silence = if (frames > pcm.size) ShortArray(minOf(CHUNK, frames - pcm.size)) else null
        val deadline = elapsedMs() + SpeechTiming.timeoutMs(frames, track.configuredSpeed)
        var written = 0
        var playing = false
        var notify = firstProgress
        fun head(): Long {
            val position = track.playbackHeadPosition
            if (position > 0 && current()) {
                notify?.invoke()
                notify = null
            }
            return position
        }

        while (written < frames) {
            if (!current() || elapsedMs() > deadline) return false
            val padding = written >= pcm.size
            val source = if (padding) requireNotNull(silence) else pcm
            val offset = if (padding) 0 else written
            val count = minOf(CHUNK, source.size - offset, frames - written)
            val accepted = track.writeNonBlocking(source, offset, count)
            if (accepted !in 0..count || !current()) return false
            written += accepted
            // A short write means the sink is full. Starting it lets the producer make progress.
            if (!playing && (written >= threshold || accepted < count)) {
                track.play()
                playing = true
            }
            if (playing && notify != null) head()
            if (accepted == 0) delay(pollMs)
        }
        while (current()) {
            if (head() >= pcm.size) return current()
            if (elapsedMs() > deadline) return false
            delay(pollMs)
        }
        return false
    }
}
