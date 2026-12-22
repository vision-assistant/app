package com.visionassistant.infrastructure.android.audio

import android.media.AudioManager
import android.os.Build
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechOutputUxTest {
    private class FakePlaybackTrack(
        private val totalSamples: Int,
        private val onWriteStep: (FakePlaybackTrack, Int) -> Unit = { _, _ -> },
    ) : PlaybackTrack {
        override val isInitialized: Boolean = true
        override val configuredSpeed: Float = 1f
        override var playbackHeadPosition: Long = 0L
        override val startThresholdFrames = SpeechTiming.CHUNK
        var pausedAndFlushed = false
        var released = false
        var writtenTotal = 0

        override fun play() = Unit

        override fun writeNonBlocking(pcm: ShortArray, offset: Int, count: Int): Int {
            writtenTotal += count
            onWriteStep(this, writtenTotal)
            if (writtenTotal >= totalSamples) {
                playbackHeadPosition = writtenTotal.toLong()
            }
            return count
        }

        override fun pauseAndFlush() {
            pausedAndFlushed = true
        }

        override fun release() {
            released = true
        }
    }

    private class FakeAudioOutputHost(
        var muted: Boolean = false,
        var trackFactory: (Int) -> FakePlaybackTrack = { FakePlaybackTrack(it) },
    ) : AudioOutputHost {
        var focusListener: ((Int) -> Unit)? = null
        var noisyCallback: (() -> Unit)? = null
        var abandonedCount = 0
        var noisyUnregisteredCount = 0
        var activeTrack: FakePlaybackTrack? = null
        var clockMs = 0L

        override fun isOutputMuted(): Boolean = muted
        override fun minBufferBytes(): Int = 4096
        override fun requestTransientFocus(onFocusChange: (Int) -> Unit): AudioFocusToken {
            focusListener = onFocusChange
            return object : AudioFocusToken {}
        }

        override fun abandonFocus(token: AudioFocusToken) {
            abandonedCount++
        }

        override fun registerBecomingNoisy(onNoisy: () -> Unit): AutoCloseable {
            noisyCallback = onNoisy
            return AutoCloseable {
                noisyUnregisteredCount++
                noisyCallback = null
            }
        }

        override fun createTrack(bufferBytes: Int, speed: Float): PlaybackTrack {
            return trackFactory(SpeechTiming.CHUNK * 3).also { activeTrack = it }
        }

        override fun elapsedMs(): Long = clockMs
    }

    @Test
    fun lateCallbacksCannotFlushTheNextClause() = runTest {
        val host = FakeAudioOutputHost()
        val alerts = mutableListOf<SpeechAudioAlert>()
        val output = SpeechOutput(host = host, onAlert = { alerts += it })
        val pcm = ShortArray(SpeechTiming.CHUNK * 3) { 250 }
        var lateLoss: ((Int) -> Unit)? = null
        var lateNoisy: (() -> Unit)? = null
        host.trackFactory = { size ->
            lateLoss = host.focusListener
            lateNoisy = host.noisyCallback
            FakePlaybackTrack(size)
        }
        assertTrue(output.play(pcm, current = { true }))
        host.trackFactory = { size ->
            FakePlaybackTrack(size) { _, _ ->
                checkNotNull(lateLoss)(AudioManager.AUDIOFOCUS_LOSS)
                checkNotNull(lateNoisy)()
            }
        }
        assertTrue(output.play(pcm, current = { true }))
        assertEquals(pcm.size, host.activeTrack?.writtenTotal)
        assertTrue(alerts.isEmpty())
        assertEquals(2, host.abandonedCount)
        assertEquals(2, host.noisyUnregisteredCount)
    }

    @Test
    fun mutedVolumeTriggersDistinctHapticAndMutedAlertWithoutPlaying() = runTest {
        val haptics = mutableListOf<Pair<HapticSignal, Boolean>>()
        val alerts = mutableListOf<SpeechAudioAlert>()
        val host = FakeAudioOutputHost(muted = true)
        val output = SpeechOutput(
            host = host,
            haptics = { sig, en -> haptics += sig to en },
            timingPolicy = SessionTimingPolicy(ttsAudioPollMs = 1L),
            onAlert = { alerts += it },
        )

        val pcm = ShortArray(SpeechTiming.CHUNK * 2) { 100 }
        val ok = output.play(pcm, 1.0f, current = { true })

        assertFalse(ok)
        assertEquals(listOf(HapticSignal.AUDIO_MUTED_ALERT to true), haptics)
        assertEquals(listOf(SpeechAudioAlert.MUTED_VOLUME), alerts)
        assertEquals(0, host.abandonedCount)
    }

    @Test
    fun becomingNoisyStopsPlaybackEmitsHapticAndUnregistersReceiver() = runTest {
        val haptics = mutableListOf<HapticSignal>()
        val alerts = mutableListOf<SpeechAudioAlert>()
        lateinit var host: FakeAudioOutputHost
        host = FakeAudioOutputHost(muted = false) { total ->
            FakePlaybackTrack(total) { _, written ->
                if (written >= SpeechTiming.CHUNK) {
                    host.noisyCallback?.invoke()
                }
            }
        }
        val output = SpeechOutput(
            host = host,
            haptics = { sig, _ -> haptics += sig },
            timingPolicy = SessionTimingPolicy(ttsAudioPollMs = 1L),
            onAlert = { alerts += it },
        )

        val pcm = ShortArray(SpeechTiming.CHUNK * 3) { 200 }
        val ok = output.play(pcm, 1.0f, current = { true })

        assertFalse(ok)
        assertTrue(host.activeTrack?.pausedAndFlushed == true)
        assertTrue(host.activeTrack?.released == true)
        assertEquals(1, host.noisyUnregisteredCount)
        assertEquals(1, host.abandonedCount)
        assertEquals(listOf(HapticSignal.WARNING_DOUBLE_PULSE), haptics)
        assertEquals(listOf(SpeechAudioAlert.AUDIO_BECOMING_NOISY), alerts)
    }

    @Test
    fun audioFocusLossTransientAndDuckStopSpeechWithoutOrphanAudio() = runTest {
        val focusEvents = listOf(
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
        )
        for (focus in focusEvents) {
            val alerts = mutableListOf<SpeechAudioAlert>()
            lateinit var host: FakeAudioOutputHost
            host = FakeAudioOutputHost(muted = false) { total ->
                FakePlaybackTrack(total) { _, written ->
                    if (written >= SpeechTiming.CHUNK) {
                        host.focusListener?.invoke(focus)
                    }
                }
            }
            val output = SpeechOutput(
                host = host,
                timingPolicy = SessionTimingPolicy(ttsAudioPollMs = 1L),
                onAlert = { alerts += it },
            )

            val pcm = ShortArray(SpeechTiming.CHUNK * 3) { 150 }
            val ok = output.play(pcm, 1.0f, current = { true })

            assertFalse("Focus $focus must stop playback", ok)
            assertTrue(host.activeTrack?.pausedAndFlushed == true)
            assertTrue(host.activeTrack?.released == true)
            assertEquals(1, host.abandonedCount)
            assertEquals(1, host.noisyUnregisteredCount)
            assertEquals(listOf(SpeechAudioAlert.AUDIO_FOCUS_LOST), alerts)
        }
    }

    @Test
    fun accessibilityStreamTakesPrecedenceWithoutFalseMuteWhenMediaIsZero() {
        // API 26+ with STREAM_ACCESSIBILITY exposed: STREAM_MUSIC == 0 must NOT block Piper if accessibility > 0.
        assertFalse(
            isPlaybackStreamMuted(
                sdkInt = Build.VERSION_CODES.O,
                accessibilityMaxVolume = 15,
                accessibilityVolume = 6,
                accessibilityMuted = false,
                musicVolume = 0,
                musicMuted = true,
            ),
        )
        // Muting STREAM_ACCESSIBILITY while STREAM_MUSIC > 0 MUST be detected as muted.
        assertTrue(
            isPlaybackStreamMuted(
                sdkInt = Build.VERSION_CODES.O,
                accessibilityMaxVolume = 15,
                accessibilityVolume = 0,
                accessibilityMuted = false,
                musicVolume = 10,
                musicMuted = false,
            ),
        )
        assertTrue(
            isPlaybackStreamMuted(
                sdkInt = Build.VERSION_CODES.O,
                accessibilityMaxVolume = 15,
                accessibilityVolume = 5,
                accessibilityMuted = true,
                musicVolume = 10,
                musicMuted = false,
            ),
        )
        // Device without independent accessibility stream (max == 0) falls back to STREAM_MUSIC.
        assertTrue(
            isPlaybackStreamMuted(
                sdkInt = Build.VERSION_CODES.O,
                accessibilityMaxVolume = 0,
                accessibilityVolume = 0,
                accessibilityMuted = false,
                musicVolume = 0,
                musicMuted = false,
            ),
        )
        assertFalse(
            isPlaybackStreamMuted(
                sdkInt = Build.VERSION_CODES.O,
                accessibilityMaxVolume = 0,
                accessibilityVolume = 0,
                accessibilityMuted = true,
                musicVolume = 7,
                musicMuted = false,
            ),
        )
    }

    @Test
    fun speechOutputAlwaysRequestsNativeOneXTrackRateWithoutTimeStretching() = runTest {
        val requestedSpeeds = mutableListOf<Float>()
        val host = object : AudioOutputHost {
            override fun isOutputMuted(): Boolean = false
            override fun minBufferBytes(): Int = 4096
            override fun requestTransientFocus(onFocusChange: (Int) -> Unit): AudioFocusToken =
                object : AudioFocusToken {}
            override fun abandonFocus(token: AudioFocusToken) = Unit
            override fun registerBecomingNoisy(onNoisy: () -> Unit): AutoCloseable = AutoCloseable {}
            override fun createTrack(bufferBytes: Int, speed: Float): PlaybackTrack {
                requestedSpeeds += speed
                return FakePlaybackTrack(SpeechTiming.CHUNK)
            }
            override fun elapsedMs(): Long = 0L
        }
        val output = SpeechOutput(host = host, timingPolicy = SessionTimingPolicy(ttsAudioPollMs = 1L))
        val ok = output.play(ShortArray(SpeechTiming.CHUNK) { 100 }, speedScale = 1.8f, current = { true })

        assertTrue(ok)
        assertEquals(listOf(1.0f), requestedSpeeds)
    }

    @Test
    fun deniedAudioFocusEmitsAudioFocusLostAlertInsteadOfFailingSilently() = runTest {
        val alerts = mutableListOf<SpeechAudioAlert>()
        val host = object : AudioOutputHost {
            override fun isOutputMuted(): Boolean = false
            override fun minBufferBytes(): Int = 4096
            override fun requestTransientFocus(onFocusChange: (Int) -> Unit): AudioFocusToken? = null
            override fun abandonFocus(token: AudioFocusToken) = Unit
            override fun registerBecomingNoisy(onNoisy: () -> Unit): AutoCloseable = AutoCloseable {}
            override fun createTrack(bufferBytes: Int, speed: Float): PlaybackTrack = FakePlaybackTrack(SpeechTiming.CHUNK)
            override fun elapsedMs(): Long = 0L
        }
        val output = SpeechOutput(
            host = host,
            timingPolicy = SessionTimingPolicy(ttsAudioPollMs = 1L),
            onAlert = { alerts += it },
        )
        val ok = output.play(ShortArray(SpeechTiming.CHUNK) { 100 }, speedScale = 1.0f, current = { true })

        assertFalse(ok)
        assertEquals(listOf(SpeechAudioAlert.AUDIO_FOCUS_LOST), alerts)
    }
}
