package com.visionassistant.application.workspace.session

import com.visionassistant.application.mode.finder.ContinuousFinderRunner
import com.visionassistant.application.mode.finder.FinderFeedback
import com.visionassistant.application.mode.finder.ObjectTracker
import com.visionassistant.application.mode.finder.SonarFeedback
import com.visionassistant.application.mode.finder.VlmVisualSonarRunner
import com.visionassistant.application.mode.vqa.VqaSession
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.capture.captureWithAutoTorch
import com.visionassistant.application.workspace.capture.collectSessionResult
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.SessionState
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Entry points and UI callbacks run on the owning scope's serial dispatcher.
 * Each new operation reserves its slot synchronously. Native work may finish after cancellation,
 * so a result is admissible only while its operation still owns the current epoch.
 */
class WorkspaceSession(
    private val frameSource: FrameSource,
    private val vlmEngine: VlmEngine,
    val memoryBudget: MemoryBudgetManager,
    val speechController: SpeechController,
    private val haptics: HapticFeedback,
    private val timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
    private val isThermalThrottlingProvider: () -> Boolean = { false },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val compute: CoroutineContext = EmptyCoroutineContext,
    private val isThermalSevereProvider: () -> Boolean = { false },
) {
    private val epoch = AtomicLong(0)
    private var activeTask: Job? = null
    private var draining: Job? = null
    private var deadline: Job? = null
    private var cleanup: Job? = null
    private var vlmPrewarmJob: Job? = null
    private val activeModeSwitches = ArrayDeque<Job>()
    val recovering: Boolean get() = cleanup?.isCompleted == false || draining?.isCompleted == false
    private val phase = MutableStateFlow(SessionState.IDLE_GUIDE)
    val lifecycleState = phase.asStateFlow()
    val currentEpoch: Long get() = epoch.get()
    val isBusy: Boolean get() = activeTask?.isCompleted == false

    fun cancelAndBumpEpoch(): Long {
        val next = epoch.incrementAndGet()
        val previous = activeTask
        deadline?.cancel()
        deadline = null
        activeTask = null
        previous?.cancel()
        if (previous != null && !previous.isCompleted) draining = previous
        activeModeSwitches.forEach { it.cancel() }
        activeModeSwitches.removeAll { it.isCompleted }
        vlmPrewarmJob?.cancel()
        vlmPrewarmJob = null
        vlmEngine.abortGeneration()
        speechController.stopAudioImmediately()
        frameSource.turnOffTorch()
        phase.value = SessionState.IDLE_GUIDE
        return next
    }

    fun onAppBackgroundedPreserveVqa(vqaSession: VqaSession) {
        cancelAndBumpEpoch()
        vqaSession.onCancelledMidDecode()
    }

    fun releaseVisionGraphs(scope: CoroutineScope) {
        if (isBusy || cleanup?.isCompleted == false) return
        val outdated = draining
        cleanup = scope.launch {
            outdated?.join()
            try {
                withContext(compute) { memoryBudget.onTimeoutReset() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                vlmEngine.markKvCacheDirty()
            } catch (_: Exception) {
                vlmEngine.markKvCacheDirty()
            }
        }
    }

    fun releaseIdleGraphs(scope: CoroutineScope) {
        if (isBusy || cleanup?.isCompleted == false) return
        val outdated = draining
        cleanup = scope.launch {
            outdated?.join()
            try {
                withContext(compute) { memoryBudget.onLowMemoryTrim() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                vlmEngine.markKvCacheDirty()
            } catch (_: Exception) {
                vlmEngine.markKvCacheDirty()
            }
        }
    }

    fun prewarmVlmInBackground(scope: CoroutineScope, modelStore: ModelStore, mode: FeatureMode) {
        if (!mode.usesVlmPrimary || isBusy || cleanup?.isCompleted == false || vlmPrewarmJob?.isCompleted == false) return
        val outdated = draining
        vlmPrewarmJob = scope.launch {
            outdated?.join()
            try {
                withContext(compute) {
                    val desc = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
                    if (desc.artifactRootPath.isNotBlank()) {
                        vlmEngine.load(desc, VlmGenerationConfig.forMode(mode))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                // Best-effort prewarm; actual capture will surface errors if any.
            } catch (_: Exception) {
                // Best-effort prewarm.
            }
        }
    }

    fun prepareForModeSwitch(scope: CoroutineScope, mode: FeatureMode) {
        if (isBusy || cleanup?.isCompleted == false) return
        activeModeSwitches.removeAll { it.isCompleted }
        val pendingSwitches = activeModeSwitches.toList()
        pendingSwitches.forEach { it.cancel() }
        val outdated = draining
        val switchJob = scope.launch {
            outdated?.join()
            pendingSwitches.forEach { it.join() }
            try {
                withContext(compute) {
                    if (mode.usesVlmPrimary) memoryBudget.prepareForVlm() else memoryBudget.prepareForSpecialist()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                if (!mode.usesVlmPrimary) vlmEngine.markKvCacheDirty()
            } catch (_: Exception) {
                if (!mode.usesVlmPrimary) vlmEngine.markKvCacheDirty()
            }
        }
        activeModeSwitches.addLast(switchJob)
    }

    private fun start(
        scope: CoroutineScope,
        initial: SessionState,
        vibrate: Boolean,
        onFailure: (TaskFailureReason) -> Unit,
        mode: FeatureMode? = null,
        work: suspend (Long) -> Unit,
    ): Job? {
        if (recovering) {
            onFailure(TaskFailureReason.RECOVERING)
            return null
        }
        draining = null
        if (isBusy) {
            haptics.emit(HapticSignal.BUSY_REJECT, vibrate)
            onFailure(TaskFailureReason.BUSY_REJECTED)
            return null
        }
        // Reserving a new idle turn must not abort a successful VQA prefix.
        if (mode?.usesVlmPrimary == false) {
            vlmPrewarmJob?.cancel()
            vlmPrewarmJob = null
        }
        val pendingModeSwitches = activeModeSwitches.filter { !it.isCompleted }
        pendingModeSwitches.forEach { it.cancel() }
        activeModeSwitches.clear()
        val key = epoch.incrementAndGet()
        speechController.stopPlayback()
        phase.value = initial
        // The shutter cue is tied to an accepted frame, never to a button press or a VQA turn.
        fun fail(reason: TaskFailureReason) {
            if (key != currentEpoch) return
            haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, vibrate)
            onFailure(reason)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                pendingModeSwitches.forEach { it.join() }
                work(key)
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                // A frame stream can close while the controller itself is still active.
                fail(if (phase.value == SessionState.CAPTURING_AND_IQA || initial == SessionState.TRACKING_CONTINUOUS)
                    TaskFailureReason.CAMERA_UNAVAILABLE else TaskFailureReason.ENGINE_UNAVAILABLE)
            } catch (failure: InferenceFailure) {
                fail(failure.reason)
            } catch (_: SecurityException) {
                fail(TaskFailureReason.CAMERA_UNAVAILABLE)
            } catch (_: IllegalStateException) {
                fail(if (phase.value == SessionState.CAPTURING_AND_IQA || initial == SessionState.TRACKING_CONTINUOUS)
                    TaskFailureReason.CAMERA_UNAVAILABLE else TaskFailureReason.ENGINE_UNAVAILABLE)
            } catch (_: LinkageError) {
                fail(TaskFailureReason.ENGINE_UNAVAILABLE)
            } catch (_: Exception) {
                fail(TaskFailureReason.ENGINE_UNAVAILABLE)
            } finally {
                if (key == currentEpoch) {
                    deadline?.cancel()
                    deadline = null
                    activeTask = null
                    phase.value = SessionState.IDLE_GUIDE
                }
            }
        }
        activeTask = job
        // A sibling can release the UI and signal native cancellation even if JNI ignores coroutine cancellation.
        if (initial != SessionState.TRACKING_CONTINUOUS) {
            deadline = scope.launch {
                delay(timingPolicy.deadlineMs(mode).coerceAtLeast(1L))
                if (key == currentEpoch && activeTask === job && !job.isCompleted) {
                    deadline = null
                    cancelAndBumpEpoch()
                    haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, vibrate)
                    releaseVisionGraphs(scope)
                    onFailure(TaskFailureReason.TIMEOUT_SAFE)
                }
            }
        }
        job.start()
        return job
    }

    private suspend fun capture(
        key: Long,
        policy: VisionGatePolicy,
        strict: Boolean,
        vibrate: Boolean,
        autoLight: Boolean,
        reject: (IqaIssue, Boolean) -> Unit,
        accept: suspend (FrameBuffer) -> Boolean,
    ) = captureWithAutoTorch(
        frameSource = frameSource,
        haptics = haptics,
        timingPolicy = timingPolicy,
        compute = compute,
        policy = policy,
        strict = strict,
        vibrate = vibrate,
        autoLight = autoLight,
        isCurrentEpoch = { key == currentEpoch },
        isBusy = { isBusy },
        reject = reject,
        accept = accept,
    )

    private suspend fun collectResult(
        key: Long,
        output: Flow<TaskOutput>,
        vibrate: Boolean,
        publish: (TaskOutput) -> Unit,
    ) = collectSessionResult(
        output = output,
        timingPolicy = timingPolicy,
        speechController = speechController,
        haptics = haptics,
        vibrate = vibrate,
        isCurrentEpoch = { key == currentEpoch },
        onFinalPhase = { phase.value = SessionState.RESULT_READY },
        publish = publish,
    )

    fun runSingleShot(
        scope: CoroutineScope,
        task: VisionTask,
        hapticsEnabled: Boolean,
        onPartialUpdate: (TaskOutput) -> Unit,
        onIqaRejected: (IqaIssue, Boolean) -> Unit,
        onFailure: (TaskFailureReason) -> Unit,
        onAccepted: ((FrameBuffer) -> Unit)? = null,
        autoLight: Boolean = true,
        // True transfers the frame from capture() to a single owner. Consumers without a vault still wipe on return.
        onCompleted: ((TaskOutput, FrameBuffer) -> Boolean)? = null,
    ): Job? = start(scope, SessionState.CAPTURING_AND_IQA, hapticsEnabled, onFailure, task.mode) { key ->
        capture(key, task.gatePolicy, task.strictGlareCheck, hapticsEnabled, autoLight, onIqaRejected) { frame ->
            phase.value = if (task.usesVlmPrimary) SessionState.INFERRING_VLM else SessionState.INFERRING_SPECIALIST
            // Keep the captured photo in the vault under one identity. Inference needs its own
            // pixels because cancelling or leaving the screen can revoke the photo immediately.
            val input = if (onAccepted == null) frame else frame.copyDetached()
            try {
                onAccepted?.invoke(frame)
                withContext(compute) {
                    if (task.usesVlmPrimary) memoryBudget.prepareForVlm() else memoryBudget.prepareForSpecialist()
                }
                var terminal: TaskOutput? = null
                collectResult(key, task.executeSingleShot(input), hapticsEnabled) { item ->
                    if (item.isFinal && onCompleted != null) terminal = item else onPartialUpdate(item)
                }
                // The stream can throw, stop or time out after a final emission. Do not publish a stale image.
                currentCoroutineContext().ensureActive()
                val result = terminal
                key == currentEpoch && result != null && onCompleted != null && onCompleted(result, frame)
            } finally {
                if (input !== frame) input.closeZeroFill()
            }
        }
    }

    fun captureVqaAnchor(
        scope: CoroutineScope,
        vqaSession: VqaSession,
        hapticsEnabled: Boolean,
        onAnchored: (PhotoId) -> Unit,
        autoLight: Boolean = true,
        onIqaRejected: (IqaIssue, Boolean) -> Unit,
        onFailure: (TaskFailureReason) -> Unit,
    ): Job? = start(scope, SessionState.CAPTURING_AND_IQA, hapticsEnabled, onFailure) { key ->
        capture(key, vqaSession.gatePolicy, false, hapticsEnabled, autoLight, onIqaRejected) { candidate ->
            onAnchored(vqaSession.acceptAnchor(candidate))
            true
        }
    }

    fun askVqaTurn(
        scope: CoroutineScope,
        vqaSession: VqaSession,
        questionText: String,
        hapticsEnabled: Boolean,
        onPartialUpdate: (TaskOutput) -> Unit,
        onFailure: (TaskFailureReason) -> Unit,
        contextVi: String? = null,
    ): Job? = start(scope, SessionState.INFERRING_VLM, hapticsEnabled, onFailure, FeatureMode.VQA) { key ->
        withContext(compute) { memoryBudget.prepareForVlm() }
        collectResult(key, vqaSession.askQuestion(questionText, contextVi), hapticsEnabled, onPartialUpdate)
    }

    internal fun startContinuousFinder(
        scope: CoroutineScope,
        tracker: ObjectTracker,
        match: TargetLexiconMatch,
        feedback: FinderFeedback,
        onFailure: (TaskFailureReason) -> Unit,
        awaitIntro: suspend () -> Unit = {},
    ): Job? = start(scope, SessionState.TRACKING_CONTINUOUS, feedback.hapticsEnabled, onFailure) { key ->
        // A frame, a gyro event or the stale-frame watchdog can all interrupt speech.
        // Subscribe only after the introduction so the first position is also fresh.
        awaitIntro()
        speechController.awaitPlaybackIdle()
        if (key != currentEpoch) return@start
        ContinuousFinderRunner(
            frameSource = frameSource,
            memoryBudget = memoryBudget,
            stopSpeech = speechController::stopPlayback,
            haptics = haptics,
            timingPolicy = timingPolicy,
            isThermalThrottling = isThermalThrottlingProvider,
            monotonicClockMs = monotonicClockMs,
            compute = compute,
            isCurrent = { key == currentEpoch },
            article = speechController.activeArticle,
        ).run(
            tracker = tracker,
            match = match,
            feedback = feedback,
        )
    }

    /**
     * In-F5 gyro-gated VLM Visual Sonar:
     * keeps the user inside continuous FINDING mode while scanning unseen objects via Qwen3-VL-4B.
     */
    internal fun startVlmVisualSonar(
        scope: CoroutineScope,
        modelStore: ModelStore,
        targetQueryVi: String,
        feedback: SonarFeedback,
        onFailure: (TaskFailureReason) -> Unit,
        awaitIntro: suspend () -> Unit = {},
        promptTemplateVi: String = PromptCatalog.DEFAULT_VISUAL_SONAR_PROMPT_TEMPLATE,
    ): Job? = start(scope, SessionState.TRACKING_CONTINUOUS, feedback.hapticsEnabled, onFailure) { key ->
        VlmVisualSonarRunner(
            frameSource = frameSource,
            vlmEngine = vlmEngine,
            memoryBudget = memoryBudget,
            haptics = haptics,
            timingPolicy = timingPolicy,
            isThermalThrottling = isThermalThrottlingProvider,
            isThermalSevere = isThermalSevereProvider,
            monotonicClockMs = monotonicClockMs,
            compute = compute,
            isCurrent = { key == currentEpoch },
            article = speechController.activeArticle,
            suppressThinkingPulse = { speechController.isSpeaking.value || speechController.shouldYieldToTalkBack() },
        ).run(
            modelStore = modelStore,
            targetQueryVi = targetQueryVi,
            feedback = feedback,
            awaitIntro = {
                speechController.awaitArticleIdle()
                if (key == currentEpoch) awaitIntro()
                speechController.awaitPlaybackIdle()
            },
            promptTemplateVi = promptTemplateVi,
        )
    }
}
