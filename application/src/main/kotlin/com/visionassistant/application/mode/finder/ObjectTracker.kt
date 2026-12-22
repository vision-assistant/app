package com.visionassistant.application.mode.finder

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.TrackingHint
import com.visionassistant.domain.finder.ZoneTracker
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer

class ObjectTracker(
    private val specialistEngine: SpecialistVisionEngine,
    private val modelStore: ModelStore,
    cocoEntries: List<CocoEntry>,
    private val timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
) {
    private val orderedEnLabels = cocoEntries.sortedBy { it.classId }.map { it.enLabel }
    private val tracker = ZoneTracker(timingPolicy)
    private val presenceWindow = ArrayDeque<Boolean>(timingPolicy.objectTrackerWindowSize.coerceAtLeast(1))
    private var isActivelyTracking = false
    private var highMotionSamples = 0
    private var sustainedMotion = false
    private var lastSeq = -1L
    private var lastCapture = -1L

    private fun resetTracking() {
        lastCapture = -1L
        highMotionSamples = 0
        sustainedMotion = false
        tracker.reset()
        presenceWindow.clear()
        isActivelyTracking = false
    }

    suspend fun isModelReady(): Boolean =
        modelStore.getDescriptor(ModelRole.OBJECT_DETECTOR).artifactRootPath.isNotEmpty()

    suspend fun processFrame(
        frame: FrameBuffer,
        target: TargetLexiconMatch,
        nowMs: Long,
    ): GuidanceUpdate? {
        if (frame.frameSeq <= lastSeq || !frame.isUsable || frame.isExpired(nowMs, timingPolicy.finderFrameTtlMs)) return null
        if (lastCapture >= 0 && frame.captureMonotonicMs < lastCapture) return null
        if (lastCapture >= 0 && frame.captureMonotonicMs - lastCapture > timingPolicy.finderFrameTtlMs) resetTracking()
        lastCapture = frame.captureMonotonicMs
        lastSeq = frame.frameSeq
        // A missing gyroscope produces zero. Never infer a direction or a speed then.
        val speed = frame.gyroRmsAtCaptureRadSec
        if (speed.isFinite() && speed > timingPolicy.finderMotionHigh) {
            highMotionSamples = (highMotionSamples + 1).coerceAtMost(timingPolicy.finderMotionSamples.coerceAtLeast(1))
            sustainedMotion = highMotionSamples >= timingPolicy.finderMotionSamples.coerceAtLeast(1)
        } else {
            highMotionSamples = 0
            if (!speed.isFinite() || speed <= timingPolicy.finderMotionLow) sustainedMotion = false
        }
        if (sustainedMotion || highMotionSamples > 0) {
            tracker.reset()
            presenceWindow.clear()
            isActivelyTracking = false
            return tracker.update(target.canonicalVi, emptyList(), frame.frameSeq, frame.captureMonotonicMs)
                ?.copy(hint = if (sustainedMotion) TrackingHint.MOVE_SLOWER else TrackingHint.VERIFYING)
        }
        val desc = modelStore.getDescriptor(ModelRole.OBJECT_DETECTOR)
        if (!specialistEngine.load(desc)) throw InferenceFailure(TaskFailureReason.ENGINE_UNAVAILABLE)
        val tauC = desc.perClassThresholds
            .getOrElse(target.classId) { desc.minConfidenceScore }
            .coerceAtLeast(0f)
        val admissionThreshold = if (isActivelyTracking) {
            tauC * timingPolicy.objectTrackerKeepScoreFactor
        } else {
            tauC
        }
        val activeDesc = if (isActivelyTracking) {
            val factor = timingPolicy.objectTrackerKeepScoreFactor
            desc.copy(
                minConfidenceScore = (desc.minConfidenceScore * factor).coerceAtLeast(0f),
                perClassThresholds = desc.perClassThresholds.map { (it * factor).coerceAtLeast(0f) },
            )
        } else {
            desc
        }
        val targetDetections = specialistEngine.detectObjects(frame, activeDesc, orderedEnLabels)
            .filter { it.classId == target.classId && it.score >= admissionThreshold }

        val windowSize = timingPolicy.objectTrackerWindowSize.coerceAtLeast(1)
        val minHits = timingPolicy.objectTrackerMinHits.coerceIn(1, windowSize)
        val hitThisFrame = targetDetections.isNotEmpty()
        if (presenceWindow.size >= windowSize) {
            presenceWindow.removeFirst()
        }
        presenceWindow.addLast(hitThisFrame)
        val windowHits = presenceWindow.count { it }

        val confirmedDetections = if (isActivelyTracking) {
            if (windowHits < minHits) {
                isActivelyTracking = false
                emptyList()
            } else {
                targetDetections
            }
        } else {
            if (windowHits >= minHits && hitThisFrame) {
                isActivelyTracking = true
                targetDetections
            } else {
                emptyList()
            }
        }
        val result = tracker.update(target.canonicalVi, confirmedDetections, frame.frameSeq, frame.captureMonotonicMs)
        return result?.copy(
            hint = if (hitThisFrame && confirmedDetections.isEmpty()) TrackingHint.VERIFYING else result.hint,
            frameWidthPx = frame.widthPx,
            frameHeightPx = frame.heightPx,
        )
    }

    fun checkExpired(nowMs: Long): Boolean {
        if (lastCapture < 0L || nowMs - lastCapture <= timingPolicy.finderFrameTtlMs) return false
        resetTracking()
        return true
    }

    fun discardWindow() = resetTracking()
}
