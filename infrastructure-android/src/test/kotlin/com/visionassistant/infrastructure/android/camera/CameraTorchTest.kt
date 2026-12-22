package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.CameraLight
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraTorchTest {
    private class Lamp : CameraTorch.Lamp {
        val writes = mutableListOf<Boolean>()
        val replies = mutableListOf<(Boolean) -> Unit>()
        var removed = 0
        var broken = false
        lateinit var observed: (Boolean) -> Unit
        override fun observe(report: (Boolean) -> Unit) {
            observed = report
            report(false)
        }
        override fun request(enabled: Boolean, completed: (Boolean) -> Unit) {
            writes += enabled
            check(!broken)
            replies += completed
        }
        override fun disconnect() { removed++ }
    }

    private val torch = CameraTorch(timeoutMs = 100)
    private val lamp = Lamp()

    @Test fun waitsForAnAcknowledgementAndTheHardwareInEitherOrder() = runTest {
        assertFalse(torch.set(true))
        assertEquals(CameraLight.UNAVAILABLE, torch.state.value)
        torch.attach(lamp)
        val start = async { torch.set(true) }
        runCurrent()
        lamp.observed(true)
        runCurrent()
        assertFalse(start.isCompleted)
        lamp.replies.first()(true)
        assertTrue(start.await())
        val stop = async { torch.set(false) }
        runCurrent()
        lamp.replies.last()(true)
        runCurrent()
        assertFalse(stop.isCompleted)
        lamp.observed(false)
        assertTrue(stop.await())
        assertEquals(listOf(true, false), lamp.writes)
    }

    @Test fun rebindOfTheSameHardwareInvalidatesBothOldCallbacksImmediately() = runTest {
        torch.attach(lamp)
        val firstObserver = lamp.observed
        val prior = async { torch.set(true) }
        runCurrent()
        torch.attach(lamp)
        runCurrent()
        assertTrue(prior.isCompleted)
        assertFalse(prior.await())
        assertEquals(1, lamp.removed)
        val next = async { torch.set(true) }
        runCurrent()
        firstObserver(true)
        lamp.replies.first()(true)
        runCurrent()
        assertFalse(next.isCompleted)
        assertEquals(CameraLight.OFF, torch.state.value)
        lamp.observed(true)
        lamp.replies.last()(true)
        assertTrue(next.await())
        firstObserver(false)
        assertEquals(CameraLight.ON, torch.state.value)
        assertEquals(listOf(true, false, true), lamp.writes)
    }

    @Test fun timeoutTurnsOffAnUnconfirmedLightAndALateReplyCannotTurnItBackOn() = runTest {
        torch.attach(lamp)
        val result = async { torch.set(true) }
        runCurrent()
        lamp.replies.single()(true)
        advanceTimeBy(99)
        assertFalse(result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertFalse(result.await())
        assertEquals(listOf(true, false), lamp.writes)
        lamp.replies.first()(true)
        assertEquals(CameraLight.OFF, torch.state.value)
    }

    @Test fun lossOfThePreviewCancelsPendingWorkWithoutWaitingForTheDeadline() = runTest {
        torch.attach(lamp)
        val result = async { torch.set(true) }
        runCurrent()
        lamp.observed(true)
        torch.detach()
        runCurrent()
        assertTrue(result.isCompleted)
        assertFalse(result.await())
        lamp.observed(true)
        assertEquals(CameraLight.UNAVAILABLE, torch.state.value)
        assertEquals(listOf(true, false), lamp.writes)
        assertEquals(1, lamp.removed)
    }

    @Test fun queuedCleanupFromThePreviousCaptureCannotExtinguishANewerManualCommand() = runTest {
        torch.attach(lamp)
        val queue = mutableListOf<Runnable>()
        torch.scheduleOff { queue.add(it) }
        val enable = async { torch.set(true) }
        runCurrent()
        lamp.replies.single()(true)
        lamp.observed(true)
        assertTrue(enable.await())
        queue.single().run()
        assertEquals(listOf(true), lamp.writes)
        torch.scheduleOff { it.run() }
        assertEquals(listOf(true, false), lamp.writes)
    }

    @Test fun rejectionCancellationAndDriverExceptionsAllReleaseTheLamp() = runTest {
        torch.attach(lamp)
        val start = async { torch.set(true) }
        runCurrent()
        lamp.replies.single()(false)
        assertFalse(start.await())
        val other = async { torch.set(true) }
        runCurrent()
        other.cancelAndJoin()
        assertTrue(other.isCancelled)
        lamp.broken = true
        assertFalse(torch.set(true))
        assertEquals(listOf(true, false, true, false, true, false), lamp.writes)
    }
}
