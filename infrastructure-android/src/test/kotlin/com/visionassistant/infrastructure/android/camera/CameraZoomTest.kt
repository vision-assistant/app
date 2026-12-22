package com.visionassistant.infrastructure.android.camera

import com.visionassistant.application.api.ZoomLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraZoomTest {
    private class Driver : CameraZoom.Lens {
        lateinit var report: (ZoomLevel?) -> Unit
        val requests = mutableListOf<Float>()
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        var removed = false
        var fail = false
        override fun observe(report: (ZoomLevel?) -> Unit) {
            this.report = report
            report(ZoomLevel.supported(1f, .6f, 4f))
        }
        override fun request(ratio: Float, complete: (Boolean) -> Unit) {
            if (fail) throw IllegalStateException("camera detached")
            requests += ratio
            callbacks += complete
        }
        override fun disconnect() { removed = true }
    }

    private var changes = 0
    private val zoom = CameraZoom(timeoutMs = 500) { changes++ }
    private val lens = Driver()

    @Test fun aFixedLensOrAnInvalidRangeOffersNoControl() = runTest {
        assertFalse(zoom.setRatio(2f))
        assertNull(ZoomLevel.supported(1f, 1f, 1f))
        assertNull(ZoomLevel.supported(2f, 2f, 5f))
        assertNull(ZoomLevel.supported(1f, 0f, 5f))
        assertNull(ZoomLevel.supported(0f, 1f, 5f))
        assertNull(ZoomLevel.supported(1f, 1f, Float.POSITIVE_INFINITY))
        zoom.attach(this, lens)
        assertFalse(zoom.setRatio(Float.NaN))
        assertFalse(zoom.setRatio(-3f))
        lens.report(null)
        assertNull(zoom.level.value)
        assertFalse(zoom.setRatio(2f))
        assertTrue(lens.requests.isEmpty())
    }

    @Test fun latestGestureWinsAndCaptureWaitsForTheRepeatingRequest() = runTest {
        zoom.attach(this, lens)
        val initial = zoom.revision.value
        assertTrue(zoom.setRatio(3f))
        val capture = async { zoom.awaitSettled() }
        runCurrent()
        assertTrue(zoom.setRatio(6f))
        lens.callbacks.first()(false)
        lens.report(ZoomLevel.supported(3f, .6f, 4f))
        assertFalse(zoom.acceptsFrame(initial))
        assertFalse(zoom.acceptsFrame(zoom.revision.value))
        assertFalse(capture.isCompleted)
        assertEquals(4f, zoom.level.value!!.ratio, 0f)
        lens.callbacks.last()(true)
        assertTrue(zoom.acceptsFrame(capture.await()))
        assertFalse(zoom.acceptsFrame(initial))
        assertEquals(1, changes)
        assertTrue(zoom.setRatio(.2f))
        lens.callbacks.last()(true)
        assertEquals(listOf(3f, 4f, .6f), lens.requests)
        assertEquals(.6f, zoom.level.value!!.ratio, 0f)
    }

    @Test fun failedRequestsNeverLeaveTheCameraBlockedOrDisplayAFictitiousRatio() = runTest {
        zoom.attach(this, lens)
        assertTrue(zoom.setRatio(2f))
        lens.callbacks.single()(true)
        assertTrue(zoom.setRatio(3f))
        lens.callbacks.last()(false)
        assertEquals(2f, zoom.level.value!!.ratio, 0f)
        assertTrue(zoom.setRatio(4f))
        advanceTimeBy(501)
        lens.callbacks.last()(true)
        assertEquals(2f, zoom.level.value!!.ratio, 0f)
        lens.fail = true
        assertFalse(zoom.setRatio(1f))
        assertEquals(2f, zoom.level.value!!.ratio, 0f)
        assertTrue(zoom.acceptsFrame(zoom.revision.value))
    }

    @Test fun rebindDropsBothTheOldFutureAndTheOldCameraObserver() = runTest {
        zoom.attach(this, lens)
        val previous = lens.report
        zoom.setRatio(3f)
        zoom.attach(this, lens)
        previous(ZoomLevel.supported(.6f, .6f, 4f))
        lens.callbacks.single()(true)
        assertEquals(1f, zoom.level.value!!.ratio, 0f)
        assertTrue(lens.removed)
        val next = ZoomLevel.supported(2f, 1f, 8f)
        lens.report(next)
        assertEquals(next, zoom.level.value)
        zoom.detach()
        lens.report(next)
        assertNull(zoom.level.value)
        assertFalse(zoom.setRatio(2f))
    }

    @Test fun discreteStepsCanAlwaysReachOneAndBothDeviceLimits() {
        fun level(ratio: Float) = requireNotNull(ZoomLevel.supported(ratio, .7f, 3.6f))
        assertEquals(1f, level(.7f).increase(), 0f)
        assertEquals(.7f, level(1f).decrease(), 0f)
        assertEquals(1f, level(1.3f).decrease(), 0f)
        assertEquals(2f, level(2.7f).decrease(), 0f)
        assertEquals(2f, level(1.9f).increase(), 0f)
        assertEquals(3.6f, level(3f).increase(), 0f)
    }
}
