package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.VisionGatePolicy
import java.nio.ByteBuffer

/**
 * Advisory only. Sample the Y plane within the shared CameraX crop without converting an RGB frame.
 * The shutter always runs its full independent IQA checks, even after this advisory.
 */
internal class PreviewLuminance(private val policy: VisionGatePolicy) {
    private var last: Long? = null
    private var dark = 0
    private var bright = 0
    private var shown = false

    fun due(elapsedMs: Long): Boolean = last?.let { elapsedMs - it >= policy.previewDimIntervalMs } ?: true

    /** Emit only transitions. Missing/invalid planes cannot establish a dark image. */
    fun sample(elapsedMs: Long, y: ByteBuffer, rowStride: Int, pixelStride: Int,
               left: Int, top: Int, width: Int, height: Int): Boolean? {
        if (!due(elapsedMs)) return null
        if (last?.let { elapsedMs - it > 2 * policy.previewDimIntervalMs } == true) {
            dark = 0
            bright = 0
        }
        last = elapsedMs
        val grid = policy.previewGridSize.coerceAtLeast(1)
        if (left < 0 || top < 0 || width < grid || height < grid || pixelStride != 1 ||
            rowStride < left.toLong() + width ||
            (top.toLong() + height - 1L) * rowStride + left + width > y.remaining()) {
            dark = 0
            bright = 0
            return if (shown) false.also { shown = false } else null
        }
        var sum = 0
        var low = 0
        val sampleCount = grid * grid
        val lumaThreshold = if (shown) policy.previewClearLumaThreshold else policy.previewDimLumaThreshold
        val ratioThreshold = if (shown) policy.previewClearDarkRatioThreshold else policy.previewDimDarkRatioThreshold
        val base = y.position() + top * rowStride + left
        for (j in 0 until grid) {
            val row = base + ((2L * j + 1) * height / (grid * 2)).toInt() * rowStride
            for (i in 0 until grid) {
                val x = ((2L * i + 1) * width / (grid * 2)).toInt()
                val level = y.get(row + x).toInt() and 255
                sum += level
                if (level < lumaThreshold) low++
            }
        }
        // Require both conditions here. In contrast a single failed condition is enough at capture.
        val dim = sum < sampleCount * lumaThreshold && low > sampleCount * ratioThreshold
        val dimSamples = policy.previewDimConsecutiveCount.coerceAtLeast(1)
        val clearSamples = policy.previewClearConsecutiveCount.coerceAtLeast(1)
        dark = if (dim) minOf(dark + 1, dimSamples) else 0
        bright = if (dim) 0 else minOf(bright + 1, clearSamples)
        val next = if (shown) bright < clearSamples else dark >= dimSamples
        if (next == shown) return null
        shown = next
        return next
    }
}
