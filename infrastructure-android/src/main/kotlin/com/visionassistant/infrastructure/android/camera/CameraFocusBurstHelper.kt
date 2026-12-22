package com.visionassistant.infrastructure.android.camera

import android.hardware.camera2.CaptureResult
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.delay

/**
 * Stabilizes CameraX AF/AE convergence prior to burst frame evaluation.
 */
internal object CameraFocusBurstHelper {
    private const val MIN_AF_POLL_INTERVAL_MS = 10L

    suspend fun awaitStabilized(
        hasBoundCamera: Boolean,
        boundAtMs: Long,
        latestAfState: () -> Int?,
        latestAeState: () -> Int?,
        triggerCenterFocus: suspend () -> Unit,
        isStillActive: () -> Boolean,
        nowMsProvider: () -> Long,
        policy: VisionGatePolicy,
    ) {
        if (!hasBoundCamera) return
        val warmupRemaining = policy.cameraWarmupSettleMs - (nowMsProvider() - boundAtMs)
        if (warmupRemaining > 0L) delay(warmupRemaining)
        val initialAf = latestAfState()
        if (initialAf == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED ||
            initialAf == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
            initialAf == CaptureResult.CONTROL_AF_STATE_INACTIVE
        ) {
            triggerCenterFocus()
        }
        val startMs = nowMsProvider()
        val settleDeadline = startMs + policy.afSettleTimeoutMs.coerceAtLeast(0L)
        val minWaitUntil = startMs + policy.minAfObservationMs.coerceAtLeast(0L)
        val pollMs = policy.afSettlePollMs.coerceAtLeast(MIN_AF_POLL_INTERVAL_MS)
        while (isStillActive()) {
            val nowMs = nowMsProvider()
            if (nowMs >= settleDeadline) break
            val af = latestAfState()
            val ae = latestAeState()
            if (af == null || ae == null) {
                if (nowMs >= minWaitUntil) break
                delay(pollMs)
                continue
            }
            val afScanning = af == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN ||
                af == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
            val aeSettling = ae == CaptureResult.CONTROL_AE_STATE_SEARCHING ||
                ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE
            if (!afScanning && !aeSettling) break
            delay(pollMs)
        }
    }
}
