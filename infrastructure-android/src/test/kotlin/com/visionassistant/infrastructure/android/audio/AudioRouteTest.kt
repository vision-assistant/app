package com.visionassistant.infrastructure.android.audio

import com.visionassistant.domain.task.model.PortabilityTier
import org.junit.Assert.*
import org.junit.Test

class AudioRouteTest {
    @Test fun oneSpeedClockAndBufferForAllUserStops() {
        val seconds = 10
        var previous = Long.MAX_VALUE
        for (speed in com.visionassistant.domain.task.AppPreferences.SPEECH_SPEED_STOPS) {
            for (minimum in listOf(256,4096,8192,22051,44100)) {
                val capacity = SpeechTiming.bufferBytes(minimum,speed)
                assertTrue(capacity > minimum * speed)
                assertEquals(0,capacity % Short.SIZE_BYTES)
            }
            val timeout = SpeechTiming.timeoutMs(SpeechTiming.RATE * seconds,speed)
            assertTrue(timeout < previous)
            assertEquals(1000.0 * seconds / speed + 2000, timeout.toDouble(), 1.0)
            previous = timeout
        }
        assertEquals(SpeechTiming.bufferBytes(20000,1f),SpeechTiming.bufferBytes(20000,Float.NaN))
    }

    @Test fun htpContextNeedsHtpEvenForSpeechFrontend() {
        val routes = SpeechRoute.resolve(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
        assertEquals(listOf(SpeechRoute.HTP, SpeechRoute.ORT), routes)
        assertEquals("libQnnHtp.so", routes.first().frontend)
    }

    @Test fun dlcIsMixedThenCpuThenPortable() {
        val routes = SpeechRoute.resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE)
        assertEquals(listOf(SpeechRoute.MIXED_DLC, SpeechRoute.CPU_DLC, SpeechRoute.ORT), routes)
        assertEquals("libQnnCpu.so", routes.first().frontend)
        assertEquals("libQnnGpu.so", routes.first().main)
        assertTrue(SpeechRoute.resolve(null).isEmpty())
    }

    @Test fun startsWithSpeechAndStopsAtTrailingPause() {
        val gate = PauseDetector(16000)
        repeat(15) { assertFalse(gate.append(0.08, 320)) }
        repeat(44) { assertFalse(gate.append(0.003, 320)) }
        assertTrue(gate.append(0.003, 320))
    }

    @Test fun shortTransientCannotEndRecordingBeforeQuestion() {
        val gate = PauseDetector(16000)
        repeat(4) { assertFalse(gate.append(0.28, 320)) }
        repeat(60) { assertFalse(gate.append(0.001, 320)) }
    }

    @Test fun immediateSpeechAtZeroNeverPoisonsNoiseFloorCalibration() {
        val gate = PauseDetector(16_000)
        // 200ms of immediate speech right at t=0 must NOT raise noiseFloor or prevent pause detection.
        repeat(10) { assertFalse(gate.append(0.08, 320)) }
        assertEquals(0.008, gate.noiseFloor, 1e-6)
        // Subsequent quiet frames calibrate noiseFloor cleanly and trigger trailing pause at 900ms.
        repeat(44) { assertFalse(gate.append(0.004, 320)) }
        assertTrue(gate.append(0.004, 320))
        assertEquals(0.004, gate.noiseFloor, 1e-4)
    }

    @Test fun noisyRoomAmbientCalibratesHigherNoiseFloorWithoutFalseSpeech() {
        val gate = PauseDetector(16_000)
        // 160ms of loud ambient noise (< initial onset 0.0208) calibrates noiseFloor upward cleanly.
        repeat(8) { assertFalse(gate.append(0.018, 320)) }
        assertEquals(0.018, gate.noiseFloor, 1e-4)
        // Fluctuating ambient noise (0.032 < 0.018 * 2.6 = 0.0468) stays classified as quiet, not speech.
        repeat(20) { assertFalse(gate.append(0.032, 320)) }
        // Actual speech (>= 0.0468) followed by 900ms ambient noise completes cleanly.
        repeat(10) { assertFalse(gate.append(0.09, 320)) }
        repeat(44) { assertFalse(gate.append(0.018, 320)) }
        assertTrue(gate.append(0.018, 320))
    }

    @Test fun fanNoiseAboveInitialOnsetAdaptsNoiseFloorAndStopsAfterSpeech() {
        val gate = PauseDetector(16_000)
        // 1.2s of steady fan noise (0.028 > initial onset 0.0208, <= noiseMax 0.04) adapts floor without ending on empty noise.
        repeat(60) { assertFalse(gate.append(0.028, 320)) }
        assertEquals(0.028, gate.noiseFloor, 1e-4)
        // User speaks clearly above adapted onset (0.028 * 2.6 = 0.0728), then stops with steady fan background.
        repeat(20) { assertFalse(gate.append(0.14, 320)) }
        repeat(44) { assertFalse(gate.append(0.028, 320)) }
        assertTrue(gate.append(0.028, 320))
    }

    @Test fun preSpeechPauseBeforeSpeakingAndShortMidSpeechPauseDoNotCutOff() {
        val gate = PauseDetector(16_000)
        // 1.2s pre-speech silence must not trigger pause before speech starts.
        repeat(60) { assertFalse(gate.append(0.004, 320)) }
        // 300ms first phrase -> 400ms brief breath pause (< 900ms hangover) -> 300ms second phrase.
        repeat(15) { assertFalse(gate.append(0.09, 320)) }
        repeat(20) { assertFalse(gate.append(0.004, 320)) }
        repeat(15) { assertFalse(gate.append(0.09, 320)) }
        // 900ms trailing silence ends capture cleanly.
        repeat(44) { assertFalse(gate.append(0.004, 320)) }
        assertTrue(gate.append(0.004, 320))
    }

    @Test fun audio4_vqaHangover1400msAllowsLongerMidQuestionPauseThan900ms() {
        val policy = com.visionassistant.domain.speech.SpeechAudioPolicy()
        assertEquals(900, policy.hangoverMs)
        assertEquals(1_400, policy.vqaHangoverMs)
        val vqaGate = PauseDetector(16_000, policy.copy(hangoverMs = policy.vqaHangoverMs))
        repeat(15) { assertFalse(vqaGate.append(0.09, 320)) }
        // 900ms pause (45 blocks * 20ms) must NOT cut off a reflective VQA question.
        repeat(45) { assertFalse(vqaGate.append(0.004, 320)) }
        // Reaches hangover only at 1,400ms (70 blocks * 20ms = 25 more blocks).
        repeat(24) { assertFalse(vqaGate.append(0.004, 320)) }
        assertTrue(vqaGate.append(0.004, 320))
    }
}
