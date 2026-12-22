package com.visionassistant.domain.finder

import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlin.math.PI

/**
 * Pure domain gate for F5 VLM Visual Sonar:
 * enforces 350ms stillness before capture, cooldown (`2.5s` / `5.0s` thermal),
 * angular pan (`>= 11°`) before re-scanning on gyro devices (or `4.5s` timer fallback
 * when no gyro is present), and immediate abort if rapid hand motion occurs mid-VLM.
 */
class VisualSonarGate(
    private val policy: SessionTimingPolicy,
    startNowMs: Long,
) {
    private val gyroFreshMs = policy.finderMotionFreshMs.coerceAtLeast(500L)

    private var lastGyroSampleMs: Long = -1L
    private var lastGyroNowMs: Long = -1L
    private var stillSinceMs: Long = -1L
    private var idleAnchorMs: Long = startNowMs

    private var hasCompletedAnyAttempt: Boolean = false
    private var requirePanForNextScan: Boolean = false
    private var lastScanEndMs: Long = -1L
    private var accumulatedPanDeg: Float = 0f

    @Volatile
    var isScanning: Boolean = false
        private set

    @Volatile
    var movedDuringScan: Boolean = false
        private set

    private var highMotionStartMs: Long = -1L
    private var highMotionCount: Int = 0

    @Synchronized
    fun hasRecentGyro(nowMs: Long): Boolean =
        lastGyroNowMs >= 0L && (nowMs - lastGyroNowMs) <= gyroFreshMs

    @Synchronized
    fun observeGyro(sample: RotationSample, nowMs: Long): Boolean {
        val elapsed = sample.elapsedMs
        val rms = sample.rmsRadSec
        if (elapsed < 0L || elapsed > nowMs || !rms.isFinite() || rms < 0f) return false
        if (nowMs - elapsed > gyroFreshMs) return false
        if (elapsed <= lastGyroSampleMs) return false

        val dtMs = if (lastGyroSampleMs >= 0L) (elapsed - lastGyroSampleMs).coerceIn(0L, 500L) else 0L
        lastGyroSampleMs = elapsed
        lastGyroNowMs = nowMs

        if (isScanning) {
            if (rms > policy.finderMotionHigh) {
                if (highMotionStartMs < 0L) highMotionStartMs = elapsed
                highMotionCount++
                if (highMotionCount >= policy.finderMotionSamples &&
                    (elapsed - highMotionStartMs) >= policy.finderMotionConfirmMs
                ) {
                    movedDuringScan = true
                    return true
                }
            } else {
                highMotionStartMs = -1L
                highMotionCount = 0
            }
            return false
        }

        if (hasCompletedAnyAttempt && requirePanForNextScan && dtMs > 0L) {
            val deltaDeg = ((rms.toDouble() * dtMs / 1000.0) * 180.0 / PI).toFloat()
            accumulatedPanDeg += deltaDeg
        }

        if (rms <= policy.sonarStillMaxRadSec) {
            if (stillSinceMs < 0L) stillSinceMs = nowMs
        } else {
            stillSinceMs = -1L
        }
        return false
    }

    @Synchronized
    fun beginScan(nowMs: Long) {
        isScanning = true
        movedDuringScan = false
        highMotionStartMs = -1L
        highMotionCount = 0
        accumulatedPanDeg = 0f
    }

    @Synchronized
    fun onScanFinished(nowMs: Long, requirePan: Boolean) {
        isScanning = false
        movedDuringScan = false
        highMotionStartMs = -1L
        highMotionCount = 0
        hasCompletedAnyAttempt = true
        requirePanForNextScan = requirePan
        lastScanEndMs = nowMs
        idleAnchorMs = nowMs
        accumulatedPanDeg = 0f
        stillSinceMs = if (hasRecentGyro(nowMs) && stillSinceMs >= 0L) nowMs else -1L
    }

    @Synchronized
    fun isReadyToScan(nowMs: Long, isThrottling: Boolean): Boolean {
        if (isScanning) return false
        val stillMs = policy.sonarStillHoldMs.coerceAtLeast(0L)
        val hasGyro = hasRecentGyro(nowMs)

        val stillOk = if (hasGyro) {
            stillSinceMs >= 0L && (nowMs - stillSinceMs) >= stillMs
        } else {
            (nowMs - idleAnchorMs) >= stillMs
        }
        if (!stillOk) return false

        if (!hasCompletedAnyAttempt) return true

        val cooldownMs = if (isThrottling) policy.sonarThermalCooldownMs else policy.sonarNormalCooldownMs
        val elapsedSinceLast = nowMs - lastScanEndMs
        if (elapsedSinceLast < cooldownMs) return false

        if (!requirePanForNextScan) return true

        return if (hasGyro) {
            accumulatedPanDeg >= policy.sonarNextAngleDeg
        } else {
            elapsedSinceLast >= policy.sonarFallbackRescanMs
        }
    }
}
