package com.visionassistant.application.api

import kotlinx.coroutines.flow.StateFlow

/** A nullable control follows the current camera binding. Values are physical camera ratios, not photo scale. */
interface ViewfinderZoom {
    val level: StateFlow<ZoomLevel?>
    fun setRatio(ratio: Float): Boolean
}

/** Only expose a control if the lens supports both adjustment and returning to its normal view. */
@ConsistentCopyVisibility
data class ZoomLevel private constructor(val ratio: Float, val minimum: Float, val maximum: Float) {
    fun increase(): Float = when {
        ratio < NORMAL -> minOf(NORMAL, ratio + SMALL_STEP)
        ratio < FINE_LIMIT -> minOf(FINE_LIMIT, ratio + SMALL_STEP)
        else -> ratio + WHOLE_STEP
    }.coerceAtMost(maximum)

    fun decrease(): Float = when {
        ratio > FINE_LIMIT -> maxOf(FINE_LIMIT, ratio - WHOLE_STEP)
        ratio > NORMAL -> maxOf(NORMAL, ratio - SMALL_STEP)
        else -> ratio - SMALL_STEP
    }.coerceAtLeast(minimum)

    companion object {
        const val NORMAL = 1f
        private const val SMALL_STEP = .5f
        private const val WHOLE_STEP = 1f
        private const val FINE_LIMIT = 2f

        fun supported(ratio: Float, minimum: Float, maximum: Float): ZoomLevel? {
            if (!minimum.isFinite() || !maximum.isFinite() || !ratio.isFinite()) return null
            if (minimum <= 0f || minimum >= maximum || NORMAL !in minimum..maximum) return null
            if (ratio !in minimum..maximum) return null
            return ZoomLevel(ratio, minimum, maximum)
        }
    }
}
