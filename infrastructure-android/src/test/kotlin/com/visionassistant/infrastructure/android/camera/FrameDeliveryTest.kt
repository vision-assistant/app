package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FrameDeliveryTest {
    private val policy = VisionGatePolicy()
    private fun frame(i: Int) = FrameBuffer(2, 2, ByteArray(12) { 42 }, i.toLong(), i.toLong())
    private fun report(score: Float, glare: Float) =
        FrameQualityEvaluator.buildIqaReport(floatArrayOf(score, 100f, 0f, glare, 0f, 0f), policy, true, false)

    @Test fun malformedMetricsDoNotBlameTheUserOrTurnOnTheTorch() {
        val invalid = listOf(floatArrayOf(), floatArrayOf(0f, 0f, 0f), floatArrayOf(Float.NaN, 100f, 0f, 0f),
            floatArrayOf(45f, Float.POSITIVE_INFINITY, 0f, 0f), floatArrayOf(-1f, 120f, 0f, 0f),
            floatArrayOf(45f, 256f, 0f, 0f), floatArrayOf(45f, 0f, 1.1f, 0f), floatArrayOf(45f, 2f, 0f, -.1f),
            floatArrayOf(45f, 120f, 0f, 0f, 2f), floatArrayOf(45f, 120f, 0f, 0f, 0f, -1f))
        for (v in invalid) {
            val result = FrameQualityEvaluator.buildIqaReport(v, policy, true, true)
            assertFalse(result.passed)
            assertEquals(IqaIssue.MEASUREMENT_UNAVAILABLE, result.guidanceReason)
        }
        assertTrue(FrameQualityEvaluator.buildIqaReport(floatArrayOf(45f, 120f, 0f, 0f, 0f, 1.4f), policy, true, true).passed)
        assertEquals(IqaIssue.LOW_DETAIL, report(1f, 0f).guidanceReason)
    }

    @Test fun cameraReusesCompatibleTileMetricsButAlwaysAppliesCurrentMotionAndQualityRules() {
        val fresh = floatArrayOf(1f, 100f, 0f, 0f)
        var measurements = 0
        val quality = FrameQualityEvaluator { _, _ -> measurements++; fresh }
        val image = FrameBuffer(2, 2, ByteArray(12), 100L, 1L, gyroRmsAtCaptureRadSec = .9f,
            qualityMetrics = floatArrayOf(50f, 100f, 0f, 0f))
        fun evaluate(next: VisionGatePolicy) = quality.evaluate(image, next, false, true, measuredWith = policy)
        assertTrue(evaluate(policy).passed)
        assertEquals(IqaIssue.CAMERA_MOVING, evaluate(policy.copy(maxGyroRmsRadSec = .2f)).guidanceReason)
        assertEquals(0, measurements)
        assertEquals(IqaIssue.LOW_DETAIL, evaluate(policy.copy(iqaPercentile = .8f)).guidanceReason)
        assertEquals(1, measurements)
        image.closeZeroFill()
        assertEquals(IqaIssue.MEASUREMENT_UNAVAILABLE, evaluate(policy).guidanceReason)
    }

    @Test fun wipedFramesCannotReuseGoodMetrics() {
        val gone = frame(1).also { it.closeZeroFill() }
        val result = FrameQualityEvaluator.buildIqaReportWithPosture(gone, floatArrayOf(50f, 100f, 0f, 0f), policy, true, true)
        assertFalse(result.passed)
        assertEquals(IqaIssue.MEASUREMENT_UNAVAILABLE, result.guidanceReason)
    }

    @Test fun zoomBetweenChannelHandoffAndCollectorResumeDropsTheOldImage() = runTest {
        val delivery = FrameDelivery()
        val received = mutableListOf<Long>()
        val stream = launch(start = CoroutineStart.UNDISPATCHED) {
            delivery.stream { 1_000L }.collect { received += it.frameSeq }
        }
        val waiting = frame(1)
        val fresh = frame(2)
        // The receiver owns image 1 but has not resumed on the application dispatcher.
        delivery.onFrame(100L) { waiting }
        delivery.discardFraming()
        delivery.onFrame(101L) { fresh }
        runCurrent()
        stream.cancelAndJoin()
        assertTrue(waiting.isWiped && fresh.isWiped)
        assertEquals(listOf(2L), received)
    }

    @Test fun reframingWipesPendingAndInFlightImagesAndAllowsAnImmediateFreshObservation() {
        val delivery = FrameDelivery()
        val request = delivery.begin { 1_000L }
        val waiting = frame(1)
        val late = frame(2)
        val fresh = frame(3)
        delivery.onFrame(100L) { waiting }
        delivery.discardFraming()
        assertFalse(waiting.isUsable)
        assertTrue(request.incoming.tryReceive().isFailure)
        delivery.onFrame(101L) { delivery.discardFraming(); late }
        assertFalse(late.isUsable)
        delivery.onFrame(102L) { fresh }
        assertSame(fresh, request.incoming.tryReceive().getOrNull()?.frame)
        fresh.closeZeroFill()
        delivery.finish(request)
    }

    @Test fun aRealDarkFrameBeatsAMissingMeasurementEvenWhenBothHaveZeroDetail() = runTest {
        val delivery = FrameDelivery()
        val burst = async(start = CoroutineStart.UNDISPATCHED) {
            delivery.capture(policy) {
                val metrics = if (it.frameSeq == 2L) floatArrayOf(0f, 10f, 1f, 0f) else floatArrayOf()
                FrameQualityEvaluator.buildIqaReport(metrics, policy, false, true)
            }
        }
        val samples = (1..3).map(::frame)
        samples.forEach { sample -> delivery.onFrame(sample.frameSeq) { sample }; runCurrent() }
        assertSame(samples[1], burst.await())
        assertTrue(samples[0].isWiped && samples[2].isWiped)
        samples[1].closeZeroFill()
    }

    @Test fun noOldFrameCanPublishAfterRequestCloses() {
        val delivery = FrameDelivery()
        val lease = delivery.begin { 0 }
        val late = frame(1)
        delivery.onFrame(1) {
            delivery.finish(lease)
            late
        }
        assertTrue(late.isWiped)
        var converted = false
        delivery.onFrame(2) { converted = true; frame(2) }
        assertFalse(converted)
    }

    @Test fun supersededAndUndeliveredFramesAreDestroyed() {
        val delivery = FrameDelivery()
        val request = delivery.begin { 100 }
        val old = frame(1)
        val new = frame(2)
        delivery.onFrame(10) { old }
        delivery.onFrame(50) { error("conversion too early") }
        delivery.onFrame(110) { new }
        assertTrue(old.isWiped)
        assertFalse(new.isWiped)
        delivery.finish(request)
        assertTrue(new.isWiped)
    }

    @Test fun validFrameBeatsSharpenedGlareAndCancellationDestroysTheWinner() = runTest {
        val delivery = FrameDelivery()
        val burst = async(start = CoroutineStart.UNDISPATCHED) {
            delivery.capture(policy) { if (it.frameSeq == 2L) report(20f, 0f) else report(3.2f, 0.65f) }
        }
        val samples = (1..3).map(::frame)
        samples.forEach { sample -> delivery.onFrame(sample.frameSeq) { sample }; runCurrent() }
        assertSame(samples[1], burst.await())
        assertEquals(listOf(true, false, true), samples.map { it.isWiped })
        samples[1].closeZeroFill()
        val partial = async(start = CoroutineStart.UNDISPATCHED) { delivery.capture(policy) { report(40f, 0f) } }
        val valid = frame(6)
        delivery.onFrame(6) { valid }
        runCurrent()
        partial.cancelAndJoin()
        assertTrue(valid.isWiped)
    }

    @Test fun aStalledCameraNeverDuplicatesFrames() = runTest {
        val delivery = FrameDelivery()
        var evaluations = 0
        val burst = async(start = CoroutineStart.UNDISPATCHED) {
            delivery.capture(policy) { evaluations++; report(99f, 0f) }
        }
        val only = frame(1)
        delivery.onFrame(1) { only }
        advanceTimeBy(1_300)
        assertEquals(1, evaluations)
        assertSame(only, burst.await())
        only.closeZeroFill()
        assertNull(delivery.capture(policy) { error("no frames expected") })
    }

    @Test fun rateRequiresRealFreshMonotonicSamples() {
        val motion = MotionWindow(180L)
        org.junit.Assert.assertNull(motion.rate(0))
        check(!motion.angularVelocity(0L, Float.NaN, 0f, 0f))
        check(motion.angularVelocity(5L, 3f, 4f, 0f))
        check(!motion.angularVelocity(5L, 200f, 0f, 0f))
        check(!motion.angularVelocity(1L, 200f, 0f, 0f))
        org.junit.Assert.assertEquals(5f, requireNotNull(motion.rate(180)).rmsRadSec, .001f)
        org.junit.Assert.assertNull(motion.rate(186))
        motion.clear()
        org.junit.Assert.assertNull(motion.rate(5))
    }

    @Test fun gravityDoesNotProveAPageIsTilted() {
        val image = FrameBuffer(2, 2, ByteArray(12), 100L, 1L, pitchDegAtCapture = 88f)
        val report = FrameQualityEvaluator.buildIqaReportWithPosture(
            image, floatArrayOf(45f, 100f, 0f, 0f, 0f, 0f), policy, true, false)
        assertEquals(IqaIssue.OK_VALID, report.guidanceReason)
    }

    @Test fun rmsWindowRejectsFutureAndStaleSamples() {
        val motion = MotionWindow(100L)
        motion.angularVelocity(0, 3f, 0f, 0f)
        motion.angularVelocity(90, 4f, 0f, 0f)
        motion.angularVelocity(110, 8f, 0f, 0f)
        assertEquals(kotlin.math.sqrt(12.5f), motion.snapshot(100, policy).gyroRmsRadPerSec, .001f)
        assertEquals(0f, motion.snapshot(500, policy).gyroRmsRadPerSec, 0f)
    }

    @Test fun yuvSliceRespectsTheOriginalPositionAndTheClockDomain() {
        val b = ByteBuffer.allocateDirect(18)
        b.put(7, 21.toByte())
        b.position(3)
        val p = requireNotNull(YuvFrameReader.window(b, 4))
        assertEquals(3, b.position())
        assertEquals(21, p.get(0).toInt())
        assertEquals(11, p.capacity())
        assertNull(YuvFrameReader.window(b, 15))
        assertEquals(400L, YuvFrameReader.timestamp(400_000_000, 500, true))
        assertEquals(500L, YuvFrameReader.timestamp(400_000_000, 500, false))
    }
}
