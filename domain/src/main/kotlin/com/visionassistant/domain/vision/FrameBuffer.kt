package com.visionassistant.domain.vision

class FrameBuffer(
    val widthPx: Int,
    val heightPx: Int,
    val rgbBytes: ByteArray,
    val captureMonotonicMs: Long,
    val frameSeq: Long,
    val rotationAppliedDeg: Int = 0,
    val gyroRmsAtCaptureRadSec: Float = 0f,
    val pitchDegAtCapture: Float = 0f,
    val qualityMetrics: FloatArray? = null,
    val rollDegAtCapture: Float = 0f,
) {
    companion object {
        const val RGB_CHANNELS = 3
    }

    @Volatile
    var isWiped: Boolean = false
        private set

    val isUsable: Boolean
        get() = !isWiped && widthPx > 0 && heightPx > 0 && widthPx.toLong() * heightPx == rgbBytes.size.toLong() / RGB_CHANNELS &&
            rgbBytes.size % RGB_CHANNELS == 0

    @Synchronized
    fun copyIfAvailable(nextSeq: Long = frameSeq): FrameBuffer? =
        if (isUsable) copyDetached(nextSeq) else null

    @Synchronized
    fun copyDetached(nextSeq: Long = frameSeq): FrameBuffer {
        check(isUsable) { "Frame is closed or incomplete" }
        return derivedFrame(widthPx, heightPx, rgbBytes.copyOf(), nextSeq)
    }

    /** A crop owns its pixels and metadata. Closing the source cannot interrupt the row copy. */
    @Synchronized
    fun copyRegionIfAvailable(x: Int, y: Int, width: Int, height: Int): FrameBuffer? {
        if (!isUsable || width !in 1..widthPx || height !in 1..heightPx ||
            x !in 0..(widthPx - width) || y !in 0..(heightPx - height)) return null
        val rowBytes = width * RGB_CHANNELS
        val copy = ByteArray(rowBytes * height)
        for (row in 0 until height) {
            val source = ((y + row) * widthPx + x) * RGB_CHANNELS
            rgbBytes.copyInto(copy, row * rowBytes, source, source + rowBytes)
        }
        return derivedFrame(width, height, copy, frameSeq)
    }

    private fun derivedFrame(width: Int, height: Int, pixels: ByteArray, nextSeq: Long) =
        FrameBuffer(
            widthPx = width,
            heightPx = height,
            rgbBytes = pixels,
            captureMonotonicMs = captureMonotonicMs,
            frameSeq = nextSeq,
            rotationAppliedDeg = rotationAppliedDeg,
            gyroRmsAtCaptureRadSec = gyroRmsAtCaptureRadSec,
            pitchDegAtCapture = pitchDegAtCapture,
            qualityMetrics = qualityMetrics?.copyOf(),
            rollDegAtCapture = rollDegAtCapture,
        )

    @Synchronized
    fun closeZeroFill() {
        if (isWiped) return
        isWiped = true
        rgbBytes.fill(0)
    }

    fun isExpired(nowMonotonicMs: Long, ttlMs: Long): Boolean =
        captureMonotonicMs < 0L || nowMonotonicMs < captureMonotonicMs || nowMonotonicMs - captureMonotonicMs > ttlMs
}
