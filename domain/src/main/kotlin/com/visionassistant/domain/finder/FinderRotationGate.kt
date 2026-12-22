package com.visionassistant.domain.finder

import com.visionassistant.domain.task.timing.SessionTimingPolicy

/**
 * The camera and the gyroscope share elapsed realtime. Only the owning session writes this gate.
 * A turn invalidates older detections even if the native call ends AFTER movement has stopped.
 * A silent or disconnected sensor must not block live frames indefinitely.
 */
class FinderRotationGate(private val policy: SessionTimingPolicy) {
    private var last = -1L
    private var firstHigh = -1L
    private var confirmed = false
    private var cutoff = -1L
    private var highCount = 0
    private val fresh = policy.finderMotionFreshMs.coerceAtLeast(1L)

    private fun release() {
        firstHigh = -1L
        highCount = 0
        confirmed = false
    }

    /** Null means no state change. No box, target or direction can come from this sensor. */
    fun observe(sample: RotationSample, nowMs: Long): TrackingHint? {
        val time = sample.elapsedMs
        val value = sample.rmsRadSec
        if (time <= last || time > nowMs || nowMs - time > fresh || !value.isFinite() || value < 0f) return null
        if (time - last > fresh) release()
        last = time
        if (value > policy.finderMotionHigh) {
            val entering = firstHigh < 0
            if (entering) firstHigh = time
            cutoff = time
            highCount = (highCount + 1).coerceAtMost(policy.finderMotionSamples.coerceAtLeast(1))
            if (!confirmed && highCount >= policy.finderMotionSamples &&
                time - firstHigh >= policy.finderMotionConfirmMs) {
                confirmed = true
                return TrackingHint.MOVE_SLOWER
            }
            return if (entering) TrackingHint.VERIFYING else null
        }
        if (firstHigh < 0) return null
        cutoff = time
        if (confirmed && value > policy.finderMotionLow) return null
        val wasConfirmed = confirmed
        release()
        return if (wasConfirmed) TrackingHint.VERIFYING else null
    }

    fun blocks(capturedMs: Long, nowMs: Long): Boolean {
        if (nowMs - last > fresh) release()
        return capturedMs <= cutoff || firstHigh >= 0
    }
}
