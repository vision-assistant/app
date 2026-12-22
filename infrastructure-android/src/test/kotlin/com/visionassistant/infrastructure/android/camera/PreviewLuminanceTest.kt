package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.VisionGatePolicy
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PreviewLuminanceTest {
    private val meter = PreviewLuminance(VisionGatePolicy())
    private fun frame(at: Long, value: Int, brightColumns: Int = 0): Boolean? {
        val src = ByteBuffer.allocateDirect(91 * 70 + 13)
        src.position(13)
        for (row in 0 until 70) for (x in 0 until 91) {
            // Bright padding and an offset origin must not be averaged into the crop.
            val level = if (row !in 7 until 55 || x !in 5 until 69) 255 else if (x < 5 + brightColumns) 40 else value
            src.put(src.position() + row * 91 + x, level.toByte())
        }
        val result = meter.sample(at, src, 91, 1, 5, 7, 64, 48)
        assertEquals(13, src.position())
        return result
    }

    @Test fun oneSecondBeforeDarkAndTwoBrightObservationsBeforeRestoringTheGuide() {
        assertNull(frame(1, 4))
        assertFalse(meter.due(450))
        assertNull(frame(451, 200))
        assertNull(frame(501, 4))
        assertEquals(true, frame(1001, 4))
        assertNull(frame(1501, 0))
        assertNull(frame(2001, 250))
        assertEquals(false, frame(2501, 255))
        assertNull(frame(3001, 250))
    }

    @Test fun aDarkPatchOrAPauseIsNotAContinuousDarkScene() {
        for (time in 0L..3000L step 500L) assertNull(frame(time, 0, brightColumns = 32))
        assertNull(frame(3500, 0))
        assertNull(frame(4000, 0))
        assertNull(frame(5500, 0))
        assertNull(frame(6000, 0))
        assertEquals(true, frame(6500, 0))
        assertEquals(false, meter.sample(7000, ByteBuffer.allocate(1), 80, 1, 0, 0, 80, 80))
    }

    @Test fun incompatiblePlanesCannotCreateADarkAdvisory() {
        for (time in 0L..3000L step 500L) {
            assertNull(meter.sample(time, ByteBuffer.allocate(8), Int.MAX_VALUE, 1,
                0, Int.MAX_VALUE, 128, Int.MAX_VALUE))
        }
    }
}
