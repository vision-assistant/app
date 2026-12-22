package com.visionassistant.infrastructure.android.camera

import com.visionassistant.application.api.FocusState
import com.visionassistant.application.api.FocusState.Phase
import com.visionassistant.application.api.FocusState.Point
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraPointFocusTest {
    private class Lens : CameraPointFocus.Lens {
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        val requests = mutableListOf<Triple<Float, Float, Boolean>>()
        var cancels = 0
        var accepts = true
        override fun start(x: Float, y: Float, hold: Boolean, timeoutMs: Long, done: (Boolean) -> Unit): Boolean {
            assertEquals(3000L, timeoutMs)
            requests += Triple(x, y, hold)
            callbacks += done
            return accepts
        }
        override fun cancel() { cancels++ }
    }

    private val focus = CameraPointFocus(3000)
    private val lens = Lens()

    @Test fun aTapMetersTheExactPointAndRestoresContinuousFocusAtThePolicyDeadline() = runTest {
        assertEquals(FocusState.Unavailable, focus.state.value)
        assertFalse(focus.aim(.2f, .7f, lock = false))
        focus.attach(this, lens)
        assertFalse(focus.ownsMetering)
        assertTrue(focus.aim(.2f, .7f, lock = false))
        assertEquals(Triple(.2f, .7f, false), lens.requests.single())
        assertEquals(Point(.2f, .7f, Phase.SEEKING), focus.state.value)
        advanceTimeBy(400)
        lens.callbacks.single()(true)
        assertEquals(Point(.2f, .7f, Phase.FOCUSED), focus.state.value)
        assertTrue(focus.ownsMetering)
        advanceTimeBy(2599)
        assertEquals(0, lens.cancels)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, lens.cancels)
        assertFalse(focus.ownsMetering)
        assertEquals(FocusState.Auto, focus.state.value)
    }

    @Test fun aLockNeedsConfirmationSurvivesTheTapTimerAndReleasesWithOneTouch() = runTest {
        focus.attach(this, lens)
        focus.aim(.25f, .75f, lock = false)
        focus.aim(.8f, .3f, lock = true)
        lens.callbacks.first()(true)
        assertEquals(Point(.8f, .3f, Phase.SEEKING), focus.state.value)
        lens.callbacks.last()(true)
        advanceTimeBy(30_000)
        assertEquals(Point(.8f, .3f, Phase.LOCKED), focus.state.value)
        assertTrue(focus.ownsMetering)
        assertTrue(focus.aim(.1f, .1f, lock = false))
        assertEquals(2, lens.requests.size)
        assertEquals(1, lens.cancels)
        assertEquals(FocusState.Auto, focus.state.value)
    }

    @Test fun lateCompletionAfterExitOrRebindingCannotLockOrCancelTheNextCamera() = runTest {
        focus.attach(this, lens)
        focus.aim(.2f, .3f, lock = true)
        focus.detach()
        assertEquals(1, lens.cancels)
        assertEquals(FocusState.Unavailable, focus.state.value)
        val replacement = Lens()
        focus.attach(this, replacement)
        focus.aim(.2f, .3f, lock = true)
        lens.callbacks.first()(true)
        assertEquals(Point(.2f, .3f, Phase.SEEKING), focus.state.value)
        replacement.callbacks.single()(true)
        lens.callbacks.first()(false)
        assertEquals(0, replacement.cancels)
        assertEquals(Point(.2f, .3f, Phase.LOCKED), focus.state.value)
        focus.resumeAuto()
        assertEquals(1, replacement.cancels)
    }

    @Test fun failureOrTimeoutNeverShowsALockAndCannotSuppressAutomaticBlurRecovery() = runTest {
        focus.attach(this, lens)
        for (input in listOf(-.1f, 1.1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFalse(focus.aim(input, .5f, lock = true))
            assertFalse(focus.aim(.5f, input, lock = false))
        }
        assertTrue(lens.requests.isEmpty())
        focus.aim(.5f, .5f, lock = true)
        advanceTimeBy(3000)
        runCurrent()
        lens.callbacks.first()(true)
        assertFalse(focus.ownsMetering)
        assertEquals(Point(.5f, .5f, Phase.MISSED), focus.state.value)
        advanceUntilIdle()
        assertEquals(FocusState.Auto, focus.state.value)
        focus.aim(.8f, .5f, lock = true)
        lens.callbacks.last()(false)
        assertEquals(Point(.8f, .5f, Phase.MISSED), focus.state.value)
        lens.accepts = false
        assertFalse(focus.aim(.2f, .2f, lock = false))
        advanceUntilIdle()
        assertEquals(FocusState.Auto, focus.state.value)
        assertEquals(3, lens.cancels)
    }
}
