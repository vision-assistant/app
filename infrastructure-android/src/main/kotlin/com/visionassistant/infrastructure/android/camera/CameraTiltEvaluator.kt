package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.VisionGatePolicy
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Shared posture geometry and sensor-timestamp guard across [PostureMonitor] and [FrameQualityEvaluator].
 */
internal object CameraTiltEvaluator {
    /** Near-nadir camera tilt (>= 55 deg) suffers accelerometer roll gimbal singularity and must bypass roll limits. */
    const val ROLL_GIMBAL_LOCK_PITCH_DEG = 55f
    /** Discard sensor timestamps drifted by > 2s from SystemClock.elapsedRealtime() (HAL/driver clock skew). */
    const val MAX_SENSOR_CLOCK_SKEW_MS = 2_000L

    fun computePitchDeg(x: Float, y: Float, z: Float): Float =
        Math.toDegrees(atan2(z.toDouble(), hypot(x, y).toDouble())).toFloat()

    fun computeRollDeg(x: Float, y: Float, pitchDeg: Float): Float =
        if (abs(pitchDeg) < ROLL_GIMBAL_LOCK_PITCH_DEG) {
            Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
        } else {
            0f
        }

    fun isUpright(pitchDeg: Float, rollDeg: Float, policy: VisionGatePolicy): Boolean =
        pitchDeg in policy.minPitchDeg..policy.maxPitchDeg &&
            (abs(pitchDeg) >= ROLL_GIMBAL_LOCK_PITCH_DEG || abs(rollDeg) <= policy.maxRollDeg)

    fun normalizeSensorTimestampMs(sensorTimestampNs: Long, elapsedNowMs: Long): Long {
        val sensorMs = sensorTimestampNs / 1_000_000L
        return if (abs(sensorMs - elapsedNowMs) > MAX_SENSOR_CLOCK_SKEW_MS) elapsedNowMs else sensorMs
    }
}
