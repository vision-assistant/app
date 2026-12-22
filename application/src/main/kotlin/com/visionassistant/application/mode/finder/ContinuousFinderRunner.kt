package com.visionassistant.application.mode.finder

import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.domain.finder.FinderRotationGate
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.TrackingHint
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ContinuousFinderRunner(
    private val frameSource: FrameSource,
    private val memoryBudget: MemoryBudgetManager,
    private val stopSpeech: () -> Unit,
    private val haptics: HapticFeedback,
    private val timingPolicy: SessionTimingPolicy,
    private val isThermalThrottling: () -> Boolean,
    private val monotonicClockMs: () -> Long,
    private val compute: CoroutineContext,
    private val isCurrent: () -> Boolean,
    private val article: StateFlow<Long?>,
) {
    suspend fun run(
        tracker: ObjectTracker,
        match: TargetLexiconMatch,
        feedback: FinderFeedback,
    ) {
        withContext(compute) { memoryBudget.prepareForSpecialist() }
        if (!tracker.isModelReady()) throw InferenceFailure(TaskFailureReason.MODEL_NOT_INSTALLED)
        coroutineScope {
            val observations = Observations(this, tracker, feedback)
            val guidance = launch(start = CoroutineStart.UNDISPATCHED) {
                article.collect { owner ->
                    if (isCurrent()) observations.listening(owner != null)
                }
            }
            val framing = frameSource.framingRevision?.let { changes ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    changes.drop(1).collect { if (isCurrent() && article.value == null) observations.reframe() }
                }
            }
            val motion = launch(start = CoroutineStart.UNDISPATCHED) {
                frameSource.finderRotation().collect { sample ->
                    if (isCurrent() && article.value == null) observations.rotation.observe(sample, monotonicClockMs())?.let(observations::onRotation)
                }
            }
            try {
                frameSource.openPacedStream {
                    if (isThermalThrottling()) timingPolicy.thermalFinderIntervalMs else timingPolicy.finderIntervalMs
                }.collect { frame ->
                    try {
                        if (isCurrent() && article.value == null) observations.process(frame, match)
                    } finally {
                        frame.closeZeroFill()
                    }
                }
                if (isCurrent()) throw InferenceFailure(TaskFailureReason.CAMERA_UNAVAILABLE)
            } finally {
                guidance.cancel()
                framing?.cancel()
                motion.cancel()
                observations.cancelWatch()
            }
        }
    }

    /** One instance per run. Rotation may invalidate a suspended inference, never mutate its tracker. */
    private inner class Observations(
        private val scope: CoroutineScope,
        private val tracker: ObjectTracker,
        private val feedback: FinderFeedback,
    ) {
        var rotation = FinderRotationGate(timingPolicy)
            private set
        private val qualityPolicy = VisionGatePolicy()
        private var watchdog: Job? = null
        private var expired = false
        private var resetRequired = false
        private var lastIssue: IqaIssue? = null
        private var announcedIssue: IqaIssue? = null
        private var reminderAt: Long? = null

        fun cancelWatch() { watchdog?.cancel() }

        fun watch(ageMs: Long) {
            cancelWatch()
            watchdog = scope.launch {
                delay((timingPolicy.finderFrameTtlMs - ageMs + 1).coerceAtLeast(1))
                expire()
            }
        }

        /** Never announce a position captured during a long explanation, even after a late inference. */
        fun listening(active: Boolean) {
            if (active) {
                cancelWatch()
                invalidate(stop = false)
                expired = false
                rotation = FinderRotationGate(timingPolicy)
            } else watch(0)
        }

        private fun invalidate(stop: Boolean = true) {
            resetRequired = true
            lastIssue = null
            announcedIssue = null
            reminderAt = null
            if (stop) stopSpeech()
        }

        private fun expire() {
            if (!isCurrent() || expired || article.value != null) return
            expired = true
            invalidate()
            feedback.onObservationExpired()
        }

        fun reframe() {
            invalidate()
            expired = false
            watch(0)
            feedback.onReframed()
        }

        fun onRotation(hint: TrackingHint) {
            invalidate()
            if (expired) return
            if (hint == TrackingHint.MOVE_SLOWER) {
                haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, feedback.hapticsEnabled)
            }
            feedback.onRotation(hint)
        }

        private fun discardWindow() {
            tracker.discardWindow()
            resetRequired = false
        }

        suspend fun process(frame: FrameBuffer, match: TargetLexiconMatch) {
            val start = monotonicClockMs()
            if (frame.isExpired(start, timingPolicy.finderFrameTtlMs)) return expire()
            if (resetRequired) discardWindow()
            if (rotation.blocks(frame.captureMonotonicMs, start)) {
                if (!expired) watch(start - frame.captureMonotonicMs)
                return
            }
            val framing = frameSource.framingRevision?.value
            val update = tracker.processFrame(frame, match, start)
            currentCoroutineContext().ensureActive()
            if (!isCurrent() || article.value != null) return
            if (framing != frameSource.framingRevision?.value) return discardWindow()
            val now = monotonicClockMs()
            if (frame.isExpired(now, timingPolicy.finderFrameTtlMs)) {
                expire()
                tracker.discardWindow()
                return
            }
            if (resetRequired || rotation.blocks(frame.captureMonotonicMs, now)) return discardWindow()
            if (update == null) return
            expired = false
            watch(now - frame.captureMonotonicMs)
            val issue = evaluateFinderVisibility(frameSource, frame, update, qualityPolicy)
            if (!isCurrent() || resetRequired || article.value != null) return
            if (!blockedByVisibility(issue)) guide(update, issue, now)
        }

        // A single dark frame while panning must not interrupt a confirmed position.
        private fun blockedByVisibility(issue: IqaIssue?): Boolean {
            val persistent = issue != null && lastIssue == issue
            lastIssue = issue
            if (!persistent) {
                announcedIssue = null
                return false
            }
            reminderAt = null
            if (announcedIssue != issue) {
                announcedIssue = issue
                tracker.discardWindow()
                feedback.onVisibility(issue)
            }
            return true
        }

        private fun guide(update: GuidanceUpdate, issue: IqaIssue?, now: Long) {
            val quiet = update.zone == SpatialZone.NOT_FOUND && update.hint == TrackingHint.POSITION && issue == null
            val previous = reminderAt
            if (!quiet) {
                reminderAt = null
            } else if (previous == null) {
                reminderAt = now
            } else if (now - previous >= timingPolicy.finderNotFoundReminderMs) {
                reminderAt = now
                feedback.onNotFoundReminder()
                return
            }
            feedback.onGuidanceUpdate(update)
            if (update.zoneChanged && update.zone == SpatialZone.CENTER) {
                haptics.emit(HapticSignal.TARGET_CENTERED_PULSE, feedback.hapticsEnabled)
            }
        }
    }
}

internal class FinderFeedback(
    val hapticsEnabled: Boolean,
    val onGuidanceUpdate: (GuidanceUpdate) -> Unit,
    val onRotation: (TrackingHint) -> Unit,
    val onObservationExpired: () -> Unit,
    val onVisibility: (IqaIssue) -> Unit,
    val onReframed: () -> Unit,
    val onNotFoundReminder: () -> Unit,
)

private fun evaluateFinderVisibility(
    frameSource: FrameSource,
    frame: FrameBuffer,
    update: GuidanceUpdate,
    qualityPolicy: VisionGatePolicy,
): IqaIssue? {
    if (frame.qualityMetrics == null || update.matchingCount != 0 || update.hint != TrackingHint.POSITION) {
        return null
    }
    return when (val reason = frameSource.evaluateQuality(frame, qualityPolicy, false).guidanceReason) {
        IqaIssue.LENS_OCCLUDED_CHECK_FINGER, IqaIssue.TOO_DARK_NO_TORCH -> reason
        IqaIssue.TOO_DARK_ENABLE_TORCH ->
            if (frameSource.torchState.value == CameraLight.ON) IqaIssue.TOO_DARK_AFTER_LIGHT else reason
        else -> null
    }
}
