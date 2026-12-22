package com.visionassistant.domain.finder

import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.DetectionBox

class ZoneTracker(
    private val policy: SessionTimingPolicy = SessionTimingPolicy(),
) {
    private var smoothedX: Float? = null
    private var previous: DetectionBox? = null
    private var hadMultiple = false
    private var confirmedMultiple = false
    private var multiplicityStreak = 0
    private var confirmedZone: SpatialZone = SpatialZone.NOT_FOUND
    private var candidateZone: SpatialZone = SpatialZone.NOT_FOUND
    private var candidateStreak: Int = 0
    private var lastProcessedFrameSeq: Long = -1L
    private var lastValidObservationMs: Long = 0L
    private var expiredAnnounced: Boolean = false

    fun reset() {
        clearTarget()
        lastProcessedFrameSeq = -1L
        lastValidObservationMs = 0L
        expiredAnnounced = false
    }

    // Expiry or a missed detection must not make a delayed frame look new.
    private fun clearTarget() {
        previous = null
        smoothedX = null
        hadMultiple = false
        confirmedMultiple = false
        multiplicityStreak = 0
        confirmedZone = SpatialZone.NOT_FOUND
        candidateZone = SpatialZone.NOT_FOUND
        candidateStreak = 0
    }

    fun update(
        targetNameVi: String,
        boxes: List<DetectionBox>,
        frameSeq: Long,
        nowMs: Long,
    ): GuidanceUpdate? {
        if (frameSeq > 0L) {
            if (frameSeq <= lastProcessedFrameSeq) return null
            lastProcessedFrameSeq = frameSeq
        }
        lastValidObservationMs = nowMs
        expiredAnnounced = false
        if (boxes.isEmpty()) return lostTarget(targetNameVi, frameSeq)

        val multiple = boxes.size > 1
        val prior = previous
        val continuation = prior?.let { closestMatch(it, boxes) }
        // A single isolated detection can move quickly. Switch only when targets could be confused.
        val switched = prior != null && continuation == null && (multiple || hadMultiple || confirmedMultiple)
        val best = continuation ?: boxes.maxBy { it.score * (AREA_WEIGHT_OFFSET + it.boxNorm.area) }
        val countChanged = confirmMultiplicity(multiple)
        val center = smoothCenter(best.boxNorm.centerX, switched)
        val moved = confirmZone(classifyWithHysteresis(center, confirmedZone), switched)
        previous = best

        return GuidanceUpdate(
            targetNameVi = targetNameVi,
            zone = confirmedZone,
            zoneChanged = moved || countChanged,
            shouldSpeakReminder = false,
            smoothedCenterX = center,
            bestBoxNorm = best.boxNorm,
            confidence = best.score,
            matchingCount = boxes.size,
            targetSwitched = switched,
            frameSeq = frameSeq,
            visibleBoxes = boxes,
        )
    }

    private fun lostTarget(name: String, frameSeq: Long): GuidanceUpdate {
        val lost = confirmedZone != SpatialZone.NOT_FOUND
        clearTarget()
        return GuidanceUpdate(name, SpatialZone.NOT_FOUND, lost, false, null, null, 0f, 0, false, frameSeq)
    }

    /** Preserve identity when scores swap. The first equally close detection wins. */
    private fun closestMatch(prior: DetectionBox, boxes: List<DetectionBox>): DetectionBox? {
        var nearest: DetectionBox? = null
        var bestDistance = Float.POSITIVE_INFINITY
        for (box in boxes) {
            val separation = distance(box, prior)
            if (nearest != null && separation.compareTo(bestDistance) >= 0) continue
            if (separation <= policy.finderTargetSwitchJumpNorm || box.boxNorm.iouWith(prior.boxNorm) > 0f) {
                nearest = box
                bestDistance = separation
            }
        }
        return nearest
    }

    private fun confirmMultiplicity(multiple: Boolean): Boolean {
        hadMultiple = multiple
        if (multiple == confirmedMultiple) {
            multiplicityStreak = 0
            return false
        }
        multiplicityStreak++
        if (confirmedZone != SpatialZone.NOT_FOUND && multiplicityStreak < policy.finderConfirmConsecutiveHits) {
            return false
        }
        confirmedMultiple = multiple
        multiplicityStreak = 0
        return true
    }

    private fun smoothCenter(center: Float, switched: Boolean): Float {
        val last = smoothedX
        val alpha = policy.finderEmaAlpha
        val next = if (switched || last == null) center else alpha * center + (1f - alpha) * last
        smoothedX = next
        return next
    }

    private fun confirmZone(zone: SpatialZone, switched: Boolean): Boolean {
        candidateStreak = if (zone == candidateZone) candidateStreak + 1 else 1
        candidateZone = zone
        val stable = confirmedZone == SpatialZone.NOT_FOUND || candidateStreak >= policy.finderConfirmConsecutiveHits
        if (!switched && (zone == confirmedZone || !stable)) return false
        confirmedZone = zone
        confirmedMultiple = hadMultiple
        multiplicityStreak = 0
        return true
    }

    private fun distance(a: DetectionBox, b: DetectionBox) = kotlin.math.hypot(
        a.boxNorm.centerX - b.boxNorm.centerX, a.boxNorm.centerY - b.boxNorm.centerY,
    )

    fun checkExpired(nowMs: Long): Boolean {
        if (lastValidObservationMs <= 0L || expiredAnnounced) return false
        if (nowMs - lastValidObservationMs <= policy.finderFrameTtlMs) return false
        expiredAnnounced = true
        clearTarget()
        return true
    }

    private fun classifyWithHysteresis(x: Float, current: SpatialZone): SpatialZone {
        val l = policy.finderLeftBoundaryNorm
        val r = policy.finderRightBoundaryNorm
        val h = policy.finderZoneHysteresisNorm
        return when (current) {
            SpatialZone.LEFT -> if (x > l + h) (if (x > r + h) SpatialZone.RIGHT else SpatialZone.CENTER) else SpatialZone.LEFT
            SpatialZone.RIGHT -> if (x < r - h) (if (x < l - h) SpatialZone.LEFT else SpatialZone.CENTER) else SpatialZone.RIGHT
            SpatialZone.CENTER -> when {
                x < l - h -> SpatialZone.LEFT
                x > r + h -> SpatialZone.RIGHT
                else -> SpatialZone.CENTER
            }
            SpatialZone.NOT_FOUND -> when {
                x < l -> SpatialZone.LEFT
                x > r -> SpatialZone.RIGHT
                else -> SpatialZone.CENTER
            }
        }
    }

    private companion object {
        // Acquisition score = detector confidence × (offset + normalized box area).
        const val AREA_WEIGHT_OFFSET = 0.5f
    }
}
