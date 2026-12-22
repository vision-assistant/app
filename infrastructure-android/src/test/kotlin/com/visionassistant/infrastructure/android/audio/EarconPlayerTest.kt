package com.visionassistant.infrastructure.android.audio

import android.media.AudioTrack
import com.visionassistant.domain.speech.HapticAudioPolicy
import com.visionassistant.domain.speech.HapticSignal
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [Pcm16Track::class])
class EarconPlayerTest {
    @Test fun staticTrackAcceptsItsFirstWriteBeforeItCanPlay() {
        val policy = HapticAudioPolicy()
        val pcm = AndroidHapticFeedback.synthesizeEarconPcm(policy.centered.tones)
        val track = EarconPlayer.staticTrack(policy.earconSampleRateHz, pcm.size)
        try {
            assertEquals(AudioTrack.STATE_NO_STATIC_DATA, track.state)
            assertFalse(EarconPlayer.load(track, shortArrayOf()))
            assertTrue(EarconPlayer.load(track, pcm))
            assertEquals(AudioTrack.STATE_INITIALIZED, track.state)
            track.play()
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
            track.stop()
        } finally {
            track.release()
        }
        assertFalse(EarconPlayer.load(track, pcm))
    }

    @Test fun openingTheMicrophoneStopsCurrentAudioDiscardsPendingNotesAndRestoresOutput() {
        val tracks = LinkedBlockingQueue<Pair<AudioTrack, Int>>()
        val observer = ShadowAudioTrack.OnAudioDataWrittenListener { track, bytes, _ ->
            tracks.offer(track to bytes.size)
        }
        ShadowAudioTrack.addAudioDataListener(observer)
        try {
            val policy = HapticAudioPolicy()
            EarconPlayer(policy).use { player ->
                player.play(ShortArray(policy.earconSampleRateHz * 2))
                val first = requireNotNull(tracks.poll(5, TimeUnit.SECONDS)).first
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (first.playState != AudioTrack.PLAYSTATE_PLAYING && System.nanoTime() < end) {
                    Thread.sleep(4)
                }
                assertEquals(AudioTrack.PLAYSTATE_PLAYING, first.playState)
                player.setRecording(true)
                assertNotEquals(AudioTrack.PLAYSTATE_PLAYING, first.playState)
                player.play(ShortArray(2_400))
                player.setRecording(false)
                player.play(ShortArray(4_800))
                val next = requireNotNull(tracks.poll(5, TimeUnit.SECONDS))
                assertEquals(4_800 * Short.SIZE_BYTES, next.second)
                assertNotSame(first, next.first)
            }
        } finally {
            ShadowAudioTrack.removeAudioDataListener(observer)
        }
    }

    @Test fun theThreeDoubleCuesHaveDistinctMelodiesAndSilenceBetweenNotes() {
        val policy = HapticAudioPolicy()
        val signals = mapOf(HapticSignal.RESULT_READY to 1, HapticSignal.TARGET_CENTERED_PULSE to 0,
            HapticSignal.WARNING_DOUBLE_PULSE to -1)
        for ((signal, direction) in signals) {
            val (a,b) = policy.pattern(signal).tones
            assertEquals(direction, b.freqHz.compareTo(a.freqHz))
            val audio = AndroidHapticFeedback.synthesizeEarconPcm(listOf(a,b))
            fun at(ms: Int) = ms * policy.earconSampleRateHz / 1000
            val gap = at(a.durationMs) until at(a.durationMs + a.gapAfterMs)
            assertTrue(gap.count() > 0)
            assertTrue(gap.all { audio[it].toInt() == 0 })
            assertTrue((0 until gap.first).any { audio[it] > 1000 })
            assertTrue((gap.last + 1 until audio.size).any { audio[it] > 1000 })
            assertEquals(at(a.durationMs + a.gapAfterMs + b.durationMs), audio.size)
        }
        assertEquals(3, policy.centered.pulsesMs.size)
        assertTrue(policy.thinking.pulsesMs.isEmpty())
        assertTrue(policy.mutedAlert.tones.isEmpty())
    }
}

/** Robolectric 4.18 implements the native byte write only. Keep Android's real Java
 * state machine, including the short count, while delegating its missing PCM16 primitive. */
@Implements(AudioTrack::class)
class Pcm16Track : ShadowAudioTrack() {
    @Implementation
    protected fun native_write_short(
        samples: ShortArray, offset: Int, count: Int, format: Int, blocking: Boolean,
    ): Int {
        val bytes = ByteBuffer.allocate(count * Short.SIZE_BYTES).order(ByteOrder.nativeOrder())
        bytes.asShortBuffer().put(samples, offset, count)
        val written = native_write_byte(bytes.array(), 0, bytes.capacity(), format, blocking)
        return if (written > 0) written / Short.SIZE_BYTES else written
    }
}
