package com.visionassistant.application.mode.sign

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.FrameBuffer.Companion.RGB_CHANNELS
import com.visionassistant.domain.vision.RectNorm
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/** Pixel bounds use an exclusive end, matching RGB row copies and masks. */
private data class Span(val start: Int, val end: Int) {
    val size get() = end - start

    fun expanded(minimum: Int, bounds: Span): Span {
        if (size >= minimum) return this
        if (bounds.size <= minimum) return bounds
        val left = ((start + end) / 2 - minimum / 2).coerceIn(bounds.start, bounds.end - minimum)
        return Span(left, left + minimum)
    }

    fun relative(point: Float, extent: Int) = ((point * extent - start) / size.toFloat()).coerceIn(0f, 1f)
}

private data class PixelRect(val x: Span, val y: Span) {
    fun relative(rect: RectNorm, source: FrameBuffer) = RectNorm(
        x.relative(rect.left, source.widthPx), y.relative(rect.top, source.heightPx),
        x.relative(rect.right, source.widthPx), y.relative(rect.bottom, source.heightPx),
    )
}

internal object SignRoiOps {
    // Allow a small overlap at a detected edge while keeping the target sign intact.
    private const val ADJACENT_EDGE_TOLERANCE = 0.02f

    fun maskBoxesBlackCopy(
        frame: FrameBuffer,
        boxes: List<RectNorm>,
        protectBoxes: List<RectNorm> = emptyList(),
    ): FrameBuffer? {
        if (boxes.isEmpty()) return null
        val copy = frame.copyIfAvailable() ?: return null
        val protected = protectBoxes.mapNotNull { copy.maskBounds(it) }
        for (box in boxes) copy.blacken(box, protected)
        return copy
    }

    private fun FrameBuffer.maskBounds(box: RectNorm): PixelRect? {
        fun bounds(lo: Float, hi: Float, size: Int) = Span(
            floor(lo.coerceIn(0f, 1f) * size).toInt().coerceIn(0, size),
            ceil(hi.coerceIn(0f, 1f) * size).toInt().coerceIn(0, size),
        )
        val x = bounds(box.left, box.right, widthPx)
        val y = bounds(box.top, box.bottom, heightPx)
        return if (x.size > 0 && y.size > 0) PixelRect(x, y) else null
    }

    private fun FrameBuffer.blacken(box: RectNorm, protected: List<PixelRect>) {
        val target = maskBounds(box) ?: return
        for (row in target.y.start until target.y.end) {
            val rowStart = row * widthPx
            if (protected.isEmpty()) {
                rgbBytes.fill(0, (rowStart + target.x.start) * RGB_CHANNELS, (rowStart + target.x.end) * RGB_CHANNELS)
                continue
            }
            for (col in target.x.start until target.x.end) {
                if (protected.any { row in it.y.start until it.y.end && col in it.x.start until it.x.end }) continue
                val offset = (rowStart + col) * RGB_CHANNELS
                rgbBytes.fill(0, offset, offset + RGB_CHANNELS)
            }
        }
    }

    fun cropRgbWithContextPadding(
        frame: FrameBuffer,
        roiNorm: RectNorm,
        padFraction: Float,
        minCropDimPx: Int,
        excludeBoxes: List<RectNorm> = emptyList(),
    ): FrameBuffer? {
        if (!frame.isUsable || !padFraction.isFinite()) return null
        val bounds = cropBounds(frame, roiNorm, padFraction, minCropDimPx, excludeBoxes) ?: return null
        val (x, y) = bounds
        if (x.size == frame.widthPx && y.size == frame.heightPx && excludeBoxes.isEmpty()) return null
        val crop = frame.copyRegionIfAvailable(x.start, y.start, x.size, y.size) ?: return null
        if (excludeBoxes.isNotEmpty()) {
            val protected = listOfNotNull(crop.maskBounds(bounds.relative(roiNorm, frame)))
            for (excluded in excludeBoxes) {
                val mask = bounds.relative(excluded, frame)
                if (mask.width > 0f && mask.height > 0f) crop.blacken(mask, protected)
            }
        }
        return crop
    }

    private fun cropBounds(
        frame: FrameBuffer, target: RectNorm, padding: Float, minSize: Int, exclude: List<RectNorm>,
    ): PixelRect? {
        if (target.left !in 0f..1f || target.top !in 0f..1f || target.right !in 0f..1f ||
            target.bottom !in 0f..1f || target.width <= 0f || target.height <= 0f) return null
        val dx = target.width * padding.coerceAtLeast(0f)
        val dy = target.height * padding.coerceAtLeast(0f)
        val padded = RectNorm(
            (target.left - dx).coerceAtLeast(0f), (target.top - dy).coerceAtLeast(0f),
            (target.right + dx).coerceAtMost(1f), (target.bottom + dy).coerceAtMost(1f),
        )
        val horizontal = exclude.filter { minOf(padded.bottom, it.bottom) > maxOf(padded.top, it.top) }
        val vertical = exclude.filter { minOf(padded.right, it.right) > maxOf(padded.left, it.left) }
        val x = cropAxis(frame.widthPx, minSize, target, padded, horizontal, RectNorm::left, RectNorm::right)
        val y = cropAxis(frame.heightPx, minSize, target, padded, vertical, RectNorm::top, RectNorm::bottom)
        return if (x == null || y == null) null else PixelRect(x, y)
    }

    private inline fun cropAxis(
        size: Int, minimum: Int, target: RectNorm, padded: RectNorm, neighbors: List<RectNorm>,
        begin: (RectNorm) -> Float, end: (RectNorm) -> Float,
    ): Span? {
        var low = 0f
        var high = 1f
        for (box in neighbors) {
            if (end(box) <= begin(target) + ADJACENT_EDGE_TOLERANCE) low = maxOf(low, minOf(begin(target), end(box)))
            if (begin(box) >= end(target) - ADJACENT_EDGE_TOLERANCE) high = minOf(high, maxOf(end(target), begin(box)))
        }
        val start = round(maxOf(low, begin(padded)) * size).toInt().coerceIn(0, size)
        val stop = round(minOf(high, end(padded)) * size).toInt().coerceIn(0, size)
        if (start >= stop) return null
        val safe = Span(floor(low * size).toInt().coerceIn(0, start), ceil(high * size).toInt().coerceIn(stop, size))
        return Span(start, stop).expanded(minimum.coerceAtLeast(1), safe)
    }
}
