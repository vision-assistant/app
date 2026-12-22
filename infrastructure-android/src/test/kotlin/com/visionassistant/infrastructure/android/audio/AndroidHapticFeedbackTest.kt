package com.visionassistant.infrastructure.android.audio

import com.visionassistant.domain.speech.HapticAudioPolicy
import com.visionassistant.domain.speech.HapticSignal
import java.io.Closeable
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidHapticFeedbackTest {
    @Test
    fun emitsAllSignalsSafelyAndCloseIsIdempotentWithoutQueueRejections() {
        val haptics = AndroidHapticFeedback(
            context = null,
            policy = HapticAudioPolicy(earconSleepBufferMs = 2_000L),
        )
        for (signal in HapticSignal.entries) {
            haptics.emit(signal, enabled = false)
            haptics.emit(signal, enabled = true)
        }
        val t0Ns = System.nanoTime()
        haptics.close()
        haptics.close()
        val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
        assertTrue("close() should be immediate and idempotent, took ${elapsedMs}ms", elapsedMs < 250L)

        // Emitting after close() must remain a safe no-op with zero RejectedExecutionException.
        for (signal in HapticSignal.entries) {
            haptics.emit(signal, enabled = true)
        }
    }

    @Test
    fun closeableUseBlockShutsDownEarconThreadCleanly() {
        val before = Thread.getAllStackTraces().keys.filter { it.name == "va-earcon" && it.isAlive }.toSet()
        AndroidHapticFeedback(context = null).use { haptics ->
            val closeable: Closeable = haptics
            assertTrue(Closeable::class.java.isInstance(closeable))
            haptics.emit(HapticSignal.CAPTURE_CONFIRM, enabled = true)
        }
        val deadline = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            val leaked = Thread.getAllStackTraces().keys.any { it.name == "va-earcon" && it.isAlive && it !in before }
            if (!leaked) break
            Thread.sleep(10L)
        }
        val stillAlive = Thread.getAllStackTraces().keys.any { it.name == "va-earcon" && it.isAlive && it !in before }
        assertFalse("va-earcon executor thread leaked after Closeable.use", stillAlive)
    }
}
