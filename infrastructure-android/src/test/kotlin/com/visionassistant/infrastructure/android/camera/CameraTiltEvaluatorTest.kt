package com.visionassistant.infrastructure.android.camera

import android.hardware.camera2.CaptureResult
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraTiltEvaluatorTest {
    @Test
    fun gimbalLockZeroesRollPastThresholdAndBypassesRollCheck() {
        val policy = VisionGatePolicy(requireUpright = true, minPitchDeg = -55f, maxPitchDeg = 92f, maxRollDeg = 30f)
        assertEquals(0f, CameraTiltEvaluator.computeRollDeg(3f, 4f, CameraTiltEvaluator.ROLL_GIMBAL_LOCK_PITCH_DEG), 0f)
        assertTrue(CameraTiltEvaluator.isUpright(60f, 80f, policy))
        assertFalse(CameraTiltEvaluator.isUpright(20f, 45f, policy))
        assertTrue(CameraTiltEvaluator.isUpright(20f, 20f, policy))
    }

    @Test
    fun sensorTimestampRejectsSkewPastTwoSeconds() {
        val nowMs = 20_000L
        assertEquals(19_500L, CameraTiltEvaluator.normalizeSensorTimestampMs(19_500_000_000L, nowMs))
        assertEquals(nowMs, CameraTiltEvaluator.normalizeSensorTimestampMs(15_000_000_000L, nowMs))
    }

    @Test
    fun focusHelperTriggersFocusOnUnfocusedInitialStateAndExitsOnceSettled() = runTest {
        var focusTriggered = 0
        var now = 1_000L
        var polls = 0
        CameraFocusBurstHelper.awaitStabilized(
            hasBoundCamera = true,
            boundAtMs = 0L,
            latestAfState = {
                if (polls == 0) CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED
                else CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
            },
            latestAeState = { CaptureResult.CONTROL_AE_STATE_CONVERGED },
            triggerCenterFocus = {
                focusTriggered++
                polls++
            },
            isStillActive = { true },
            nowMsProvider = { now += 15L; now },
            policy = VisionGatePolicy(cameraWarmupSettleMs = 0L, afSettleTimeoutMs = 200L, minAfObservationMs = 20L, afSettlePollMs = 15L),
        )
        assertEquals(1, focusTriggered)
    }
}
