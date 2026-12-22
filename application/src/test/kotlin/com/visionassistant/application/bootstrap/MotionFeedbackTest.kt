package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Real controller, tracker and feedback with a virtual sensor, timed frames, and delayed detections. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MotionFeedbackTest {
    private fun Scenario.start() {
        open(FeatureMode.OBJECT_FINDER)
        send(Action.Edit("cốc"), Action.Submit)
        assertEquals(1, camera.rotation.subscriptionCount.value)
    }
    private fun Scenario.frame(seq: Long, captured: Long = clock.currentTime): FrameBuffer {
        val b = FrameBuffer(4, 4, ByteArray(48) { 21 }, captured, seq)
        test.backgroundScope.launch { camera.frames.emit(b) }
        clock.runCurrent()
        return b
    }
    private fun Scenario.gyro(speed: Float, at: Long = clock.currentTime) {
        test.backgroundScope.launch { camera.rotation.emit(RotationSample(at, speed)) }
        clock.runCurrent()
    }

    @Test fun invalidatesPositionBetweenFramesWithoutRunningTheDetectorAgain() = runTest {
        with(Scenario(this)) {
            start()
            frame(1); pass(1000); frame(2)
            assertTrue(session.output.contains("ở giữa"))
            val calls = detectors.requested.size
            pass(30); gyro(2.2f)
            assertFalse(session.output.contains("ở giữa"))
            assertNull(session.search.guidance)
            pass(80); gyro(2.1f)
            assertFalse(session.output.contains("chậm hơn"))
            pass(90); gyro(2.1f)
            assertTrue(session.output.contains("chậm hơn"))
            pass(50); gyro(1.3f)
            val b = frame(3)
            assertFalse(b.isUsable)
            assertTrue(session.output.contains("chậm hơn"))
            assertEquals(calls, detectors.requested.size)
            pass(100); gyro(.4f)
            assertFalse(session.output.contains("chậm hơn"))
            pass(10); frame(4)
            assertNull(session.search.guidance?.bestBoxNorm)
            pass(1000); frame(5)
            assertTrue(session.output.contains("ở giữa"))
            send(Action.StopFinding)
            assertEquals(0, camera.rotation.subscriptionCount.value)
        }
    }

    @Test fun neverPublishesLateCenterAfterACompleteTurnInsideOneInference() = runTest {
        with(Scenario(this)) {
            start()
            frame(1); pass(1000)
            detectors.detectDelayMs = 530L
            val processing = frame(2)
            pass(20); gyro(2.2f)
            pass(200); gyro(2f)
            pass(80); gyro(.1f)
            pass(260)
            assertFalse(processing.isUsable)
            assertNull(session.search.guidance?.bestBoxNorm)
            assertFalse(session.output.contains("ở giữa"))
            assertFalse(signals.contains(HapticSignal.TARGET_CENTERED_PULSE))
            detectors.detectDelayMs = 0L
            frame(3); pass(500)
            assertFalse(session.output.contains("ở giữa"))
            frame(4)
            assertTrue(session.output.contains("ở giữa"))
            assertEquals(1, signals.count { it == HapticSignal.TARGET_CENTERED_PULSE })
            send(Action.StopFinding)
        }
    }

    @Test fun staleInvalidAndOutOfOrderSamplesCannotCreateWarningsOrFreezeTheFinder() = runTest {
        with(Scenario(this)) {
            start()
            frame(1); pass(1000); frame(2)
            gyro(2f, 400); gyro(2f, 1200); gyro(Float.NaN)
            assertTrue(session.output.contains("ở giữa"))
            pass(10); gyro(2f)
            pass(200); gyro(2f, 1009)
            assertFalse(session.output.contains("chậm hơn"))
            pass(260); frame(3)
            pass(1000); frame(4)
            assertTrue(session.output.contains("ở giữa"))
            // A working gyroscope never extends the lifetime of a stale camera result.
            repeat(21) { pass(100); gyro(.1f) }
            assertNull(session.search.guidance)
            assertTrue(session.output.contains("đủ mới"))
            send(Action.StopFinding)
        }
    }
}
