package com.visionassistant.infrastructure.android.audio

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PcmPlaybackTest {
    private class Output(
        override val startThresholdFrames: Int,
        var maxWrite: Int = Int.MAX_VALUE,
    ) : PlaybackTrack {
        override val isInitialized = true
        override val configuredSpeed = 1f
        val queued = mutableListOf<Short>()
        var startedAt: Int? = null
        var headLimit = Int.MAX_VALUE
        var onWrite: () -> Unit = {}
        override val playbackHeadPosition: Long
            get() = if (startedAt != null && queued.size >= startThresholdFrames) minOf(queued.size, headLimit).toLong() else 0
        override fun play() {
            check(startedAt == null)
            startedAt = queued.size
        }
        override fun writeNonBlocking(pcm: ShortArray, offset: Int, count: Int): Int {
            val wrote = minOf(maxWrite, count)
            if (wrote > 0) queued.addAll(pcm.slice(offset until offset + wrote))
            onWrite()
            return wrote
        }
        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }

    @Test fun deepBufferReceivesOnlyTrailingSilenceAndWaitsForTheOriginalFrames() = runTest {
        val voice = shortArrayOf(137, 521, -101, 100, 0)
        val original = voice.copyOf()
        val threshold = SpeechTiming.CHUNK * 3 + 1
        val sink = Output(threshold).apply { headLimit = voice.size }
        var progress = 0
        var now = 0L
        val writer = PcmPlayback(sink, { now += 100; now }, 1L)
        assertTrue(writer.writeAndDrain(voice, { true }) { progress++ })
        assertEquals(threshold, sink.startedAt)
        assertEquals(original.toList(), sink.queued.take(voice.size))
        assertTrue(sink.queued.drop(voice.size).all { it == 0.toShort() })
        assertArrayEquals(original, voice)
        assertEquals(1, progress)
    }

    @Test fun shortWritesKeepEverySampleAndDoNotRestartPlayback() = runTest {
        val voice = ShortArray(257) { (it - 100).toShort() }
        val sink = Output(43, maxWrite = 17)
        var progress = 0
        var now = 0L
        assertTrue(PcmPlayback(sink, { ++now }, 1L).writeAndDrain(voice, { true }) { progress++ })
        assertEquals(17, sink.startedAt)
        assertEquals(voice.toList(), sink.queued)
        assertEquals(1, progress)
    }

    @Test fun cancellationDuringPrimingCannotStartAnOrphanTrack() = runTest {
        var active = true
        val sink = Output(46).apply { onWrite = { active = false } }
        val writer = PcmPlayback(sink, { 0L }, 1L)
        assertFalse(writer.writeAndDrain(ShortArray(72), { active }) { fail("No audio was played") })
        assertNull(sink.startedAt)
    }

    @Test fun stalledAndBrokenOutputsFailWithoutReportingProgress() = runTest {
        for (maximum in listOf(0, -1)) {
            val sink = Output(8, maxWrite = maximum)
            var now = 0L
            val writer = PcmPlayback(sink, { now += 500; now }, 1L)
            assertFalse(writer.writeAndDrain(ShortArray(88), { true }) { fail("No audio was played") })
            assertTrue(sink.queued.isEmpty())
        }
    }
}
