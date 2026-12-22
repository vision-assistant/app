package com.visionassistant.infrastructure.android.audio

import com.visionassistant.domain.task.AppPreferences
import kotlin.math.ceil

/** A mono 16-bit stream. Model duration is not a linear playback clock. */
internal object SpeechTiming {
    const val RATE = 22_050
    const val CHUNK = RATE / 10
    private const val STALL_MS = 2_000L

    fun bufferBytes(minimum: Int, speed: Float): Int {
        require(minimum > 0)
        val rate = AppPreferences.speechStop(speed).toDouble().coerceAtLeast(1.0)
        // AudioTrack requires a buffer strictly larger than minimum * speed at speeds above 1.
        val minimumFrames = ceil(minimum * rate / Short.SIZE_BYTES).toLong() + 1
        val frames = maxOf(minimumFrames, CHUNK * 2L)
        require(frames <= Int.MAX_VALUE / Short.SIZE_BYTES)
        return (frames * Short.SIZE_BYTES).toInt()
    }

    fun timeoutMs(samples: Int, actualSpeed: Float): Long {
        require(samples >= 0 && actualSpeed.isFinite() && actualSpeed > 0)
        return STALL_MS + ceil(1000.0 * samples / RATE / actualSpeed.toDouble()).toLong()
    }
}
