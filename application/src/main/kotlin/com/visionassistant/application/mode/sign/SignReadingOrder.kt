package com.visionassistant.application.mode.sign

import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm
import kotlin.math.abs

/** Resolve overlapping groups before sorting so the comparator stays transitive. */
internal object SignReadingOrder {
    private const val SAME_POLE_MIN_OVERLAP_RATIO = 0.25f
    private const val SAME_POLE_MAX_CENTER_DELTA_RATIO = 0.55f
    private const val MIN_VALID_WIDTH = 1e-6f

    private class Pole(group: List<DetectionBox>) {
        val signs = group.sortedWith(compareBy<DetectionBox> { it.boxNorm.top }.thenBy { it.boxNorm.left })
        val top = signs.minOf { it.boxNorm.top }
        val bottom = signs.maxOf { it.boxNorm.bottom }
        val center = signs.map { it.boxNorm.centerX }.average()
    }

    fun sort(boxes: List<DetectionBox>): List<DetectionBox> {
        if (boxes.size <= 1) return boxes
        val poles = groups(boxes) { a, b -> samePole(a.boxNorm, b.boxNorm) }.map(::Pole)
        val rows = groups(poles) { a, b -> minOf(a.bottom, b.bottom) > maxOf(a.top, b.top) }
        return rows.sortedBy { row -> row.minOf { it.top } }
            .flatMap { row -> row.sortedBy { it.center } }
            .flatMap { it.signs }
    }

    private fun samePole(a: RectNorm, b: RectNorm): Boolean {
        val overlap = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
        val narrow = minOf(a.width, b.width)
        return (narrow > MIN_VALID_WIDTH && overlap >= SAME_POLE_MIN_OVERLAP_RATIO * narrow) ||
            abs(a.centerX - b.centerX) <= SAME_POLE_MAX_CENTER_DELTA_RATIO * maxOf(a.width, b.width)
    }

    private inline fun <T> groups(items: List<T>, connected: (T, T) -> Boolean): List<List<T>> {
        val visited = BooleanArray(items.size)
        val groups = mutableListOf<List<T>>()
        val queue = ArrayDeque<Int>()
        for (start in items.indices) {
            if (visited[start]) continue
            visited[start] = true
            queue.addLast(start)
            val group = mutableListOf<T>()
            while (queue.isNotEmpty()) {
                val item = items[queue.removeFirst()]
                group.add(item)
                for (next in items.indices) {
                    if (!visited[next] && connected(item, items[next])) {
                        visited[next] = true
                        queue.addLast(next)
                    }
                }
            }
            groups.add(group)
        }
        return groups
    }
}
