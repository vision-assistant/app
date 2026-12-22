package com.visionassistant.application.mode.sign

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignFrameTest {
    private fun capture() = FrameBuffer(
        widthPx = 16, heightPx = 12, rgbBytes = ByteArray(16 * 12 * 3) { (it % 255 + 1).toByte() },
        captureMonotonicMs = 8032, frameSeq = 19, rotationAppliedDeg = 90,
        gyroRmsAtCaptureRadSec = .17f, pitchDegAtCapture = -4f, rollDegAtCapture = 16.5f,
        qualityMetrics = floatArrayOf(1f, 2f),
    )

    private fun assertCapturePreserved(source: FrameBuffer, output: FrameBuffer) {
        assertEquals(source.captureMonotonicMs, output.captureMonotonicMs)
        assertEquals(source.frameSeq, output.frameSeq)
        assertEquals(source.rotationAppliedDeg, output.rotationAppliedDeg)
        assertEquals(source.pitchDegAtCapture, output.pitchDegAtCapture, 0f)
        assertEquals(source.gyroRmsAtCaptureRadSec, output.gyroRmsAtCaptureRadSec, 0f)
        assertNotSame(source.qualityMetrics, output.qualityMetrics)
        assertArrayEquals(source.qualityMetrics, output.qualityMetrics, 0f)
        assertEquals(source.rollDegAtCapture, output.rollDegAtCapture, 0f)
    }

    @Test
    fun maskedCopyKeepsPoseAndProtectsOverlappingSignPixels() {
        val source = capture()
        val original = source.rgbBytes.copyOf()
        val masked = checkNotNull(SignRoiOps.maskBoxesBlackCopy(
            source, boxes = listOf(RectNorm(0f, 0f, .5f, .5f)),
            protectBoxes = listOf(RectNorm(.25f, .25f, 1f, 1f)),
        ))
        for (y in 0 until source.heightPx) for (x in 0 until source.widthPx) {
            val black = x < 8 && y < 6 && !(x >= 4 && y >= 3)
            for (channel in 0..2) {
                val index = (y * source.widthPx + x) * 3 + channel
                assertEquals(if (black) 0.toByte() else original[index], masked.rgbBytes[index])
            }
        }
        assertCapturePreserved(source, masked)
        masked.closeZeroFill()
        assertTrue(masked.rgbBytes.all { it == 0.toByte() })
        assertArrayEquals(original, source.rgbBytes)
    }

    @Test
    fun paddedCropKeepsPoseAndCopiesOnlyTheSelectedRows() {
        val source = capture()
        val crop = checkNotNull(SignRoiOps.cropRgbWithContextPadding(
            source, RectNorm(.25f, .25f, .75f, .75f), padFraction = .25f, minCropDimPx = 1,
            excludeBoxes = listOf(RectNorm(0f, 0f, .1875f, 1f)),
        ))
        // round-to-even on the vertical edge, with x=3 constrained by the excluded box.
        assertEquals(11, crop.widthPx)
        assertEquals(8, crop.heightPx)
        for (row in 0 until crop.heightPx) {
            val src = ((row + 2) * source.widthPx + 3) * 3
            val size = crop.widthPx * 3
            assertArrayEquals(
                source.rgbBytes.copyOfRange(src, src + size),
                crop.rgbBytes.copyOfRange(row * size, (row + 1) * size),
            )
        }
        assertCapturePreserved(source, crop)
    }

    @Test
    fun rejectUnavailableFramesOrInvalidRegionsWithoutProducingCopies() {
        val frame = capture()
        val full = RectNorm(0f, 0f, 1f, 1f)
        val part = RectNorm(.1f, .1f, .5f, .5f)
        assertNull(SignRoiOps.cropRgbWithContextPadding(frame, full, .2f, 1))
        assertNull(SignRoiOps.cropRgbWithContextPadding(frame, part.copy(top = Float.NaN), .2f, 1))
        assertNull(SignRoiOps.cropRgbWithContextPadding(frame, part.copy(left = -.1f), .2f, 1, listOf(full)))
        assertNull(frame.copyRegionIfAvailable(Int.MAX_VALUE, 0, 4, 1))
        assertNull(frame.copyRegionIfAvailable(0, 0, 1, Int.MAX_VALUE))
        frame.closeZeroFill()
        assertNull(frame.copyRegionIfAvailable(0, 0, 1, 1))
        assertNull(SignRoiOps.cropRgbWithContextPadding(frame, part, .2f, 1))
        assertNull(SignRoiOps.maskBoxesBlackCopy(frame, listOf(part)))
    }
}
