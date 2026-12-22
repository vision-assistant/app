package com.visionassistant.application.workspace.capture.control

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice.CameraAvailability
import com.visionassistant.application.api.WorkspaceNotice.CaptureRetry
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.mode.finder.control.FinderActions
import com.visionassistant.application.mode.vqa.control.VqaConversationActions
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.CaptureRuntime
import com.visionassistant.application.workspace.session.transition.CaptureTransitions
import com.visionassistant.application.workspace.session.transition.ConversationTransitions
import com.visionassistant.application.workspace.session.transition.FinderTransitions
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class CaptureActions(
    private val scope: CoroutineScope,
    private val ui: CaptureTransitions,
    finder: FinderTransitions,
    questions: ConversationTransitions,
    private val runtime: CaptureRuntime,
    private val audio: AudioActions,
    private val timing: () -> SessionTimingPolicy = { SessionTimingPolicy() },
    private val haptics: () -> HapticFeedback? = { null },
    private val offerPortable: () -> Unit,
) {
    private val state get() = ui.current
    private val sessions get() = runtime.sessions
    private val vibrate get() = state.settings.preferences.hapticFeedback
    private val conversation get() = runtime.conversation
    private var processingCueJob: Job? = null
    private val finderActions = FinderActions(scope, finder, runtime, audio, timing, ::ready, ::fail)
    private val vqaActions = VqaConversationActions(
        scope = scope,
        ui = questions,
        runtime = runtime,
        audio = audio,
        timing = timing,
        scheduleProcessingCue = ::scheduleProcessingCue,
        cancelProcessingCue = ::cancelProcessingCue,
        onFail = ::fail,
    )

    private fun cancelProcessingCue() {
        processingCueJob?.cancel()
        processingCueJob = null
    }

    private fun scheduleProcessingCue(operationId: Long) {
        cancelProcessingCue()
        processingCueJob = scope.launch {
            delay(timing().processingCueDelayMs)
            val session = ui.session ?: return@launch
            if (!state.foreground || state.prompt != null || state.recording ||
                session.operationId != operationId ||
                (session.operation != Operation.INFERRING && session.operation != Operation.ASKING) ||
                session.output.isNotBlank()
            ) return@launch
            ui.note("Đang xử lý, vui lòng chờ...", Tone.NORMAL)
            audio.announceProcessingCue("Đang xử lý, vui lòng chờ...")
        }
    }

    private fun ready(session: Workspace): Boolean {
        if (session.busy || session.lightBusy || sessions.isBusy || state.recording) {
            val message = Instructions.failure(TaskFailureReason.BUSY_REJECTED)
            ui.note(message, Tone.WARNING)
            audio.feedback(message)
            return false
        }
        val status = when {
            state.settings.access.camera == Access.UNAVAILABLE -> CameraAvailability.UNAVAILABLE
            state.settings.access.camera != Access.GRANTED -> {
                ui.dialog(Prompt.Permission(Sensor.CAMERA))
                return false
            }
            session.search.finderStopped || session.feed == Feed.FAILED -> {
                restartPreview()
                return false
            }
            session.feed != Feed.READY -> CameraAvailability.WAITING
            else -> return true
        }
        ui.cameraNotice(status)
        audio.feedback(status.text)
        return false
    }

    fun lostPreview(message: String) {
        val session = ui.session ?: return
        val idleFailure = !session.following && session.operation != Operation.CAPTURING && !session.frozen
        when {
            session.following -> endFinder(message, Tone.ERROR)
            session.operation == Operation.CAPTURING -> {
                sessions.cancelAndBumpEpoch()
                failCapture(message)
            }
        }
        ui.lostPreview(idleFailure)
        if (idleFailure && state.currentGuide == null) audio.feedback(CameraAvailability.FAILED.text)
    }

    fun restartPreview() {
        if (ui.session?.busy == true) return
        ui.reopen()
    }

    fun capture() {
        val session = ui.session ?: return
        if (session.finder) return
        if (session.resultPhotoVisible) {
            if (!session.busy) {
                runtime.speech.stopPlayback()
                ui.dialog(Prompt.ReplacePhoto)
            }
            return
        }
        if (session.chatVisible) {
            if (session.busy || state.recording) {
                val msg = Instructions.failure(TaskFailureReason.BUSY_REJECTED)
                ui.note(msg, Tone.WARNING)
                if (!state.recording) audio.feedback(msg)
                return
            }
            runtime.speech.stopPlayback()
            return ui.dialog(Prompt.ReplacePhoto)
        }
        if (!ready(session)) return
        audio.cancel()
        cancelProcessingCue()
        val opId = ui.nextOperation()
        ui.begin(opId)
        val started: Job? = if (session.asking) {
            sessions.captureVqaAnchor(scope, conversation, vibrate, autoLight = session.autoLight,
                onAnchored = { photoId ->
                    ui.anchor(photoId)
                    sessions.prewarmVlmInBackground(scope, runtime.models, FeatureMode.VQA)
                    if (state.currentGuide == null && !state.settings.preferences.showGuides) {
                        audio.feedback("Ảnh đã sẵn sàng. Hãy nói hoặc gõ câu hỏi.")
                    }
                }, onIqaRejected = ::quality, onFailure = ::fail)
        } else {
            sessions.runSingleShot(
                scope, runtime.single(session.mode), vibrate, ::singleResult, ::quality, ::fail,
                autoLight = session.autoLight,
                onAccepted = { frame ->
                    // FR-TASK-04: only an accepted replacement invalidates the older result.
                    if (session.hasPhoto) conversation.clearSession()
                    ui.accepted(runtime.retainResult(frame))
                    scheduleProcessingCue(opId)
                },
                onCompleted = { output, frame ->
                    val keep = output.failureReason == null && !output.isOfflineModelMissing && frame.isUsable
                    if (keep) {
                        ui.retain(runtime.retainResult(frame), output.evidence)
                    } else {
                        runtime.clearRetainedResult()
                    }
                    singleResult(output)
                    keep
                },
            )
        }
        if (started == null && ui.session?.operationId == opId && ui.session?.busy == true && !sessions.isBusy) {
            ui.idle()
        }
    }

    /** Cancel just the operation that was presented, even after a rapid second press. */
    fun stopOperation(id: Long) {
        val session = ui.session ?: return
        if (id <= 0L || id != session.operationId || !session.busy || session.following) return
        val wasInferring = session.operation == Operation.INFERRING
        cancelProcessingCue()
        sessions.cancelAndBumpEpoch()
        if (session.operation == Operation.ASKING) conversation.onCancelledMidDecode()
        if (wasInferring) runtime.clearRetainedResult()
        audio.cancelStream(stopAudio = false)
        audio.interrupt()
        ui.stop()
        if (state.currentGuide == null) ui.session?.let { audio.feedback(it.notice) }
    }

    private fun quality(issue: IqaIssue, finished: Boolean) {
        if (!finished) {
            val cue = if (issue == IqaIssue.LOW_DETAIL) CaptureRetry.REFOCUS else CaptureRetry.WITH_LIGHT
            if (ui.session?.notification != cue) {
                ui.retry(cue)
                audio.feedback(cue.text)
            }
            return
        }
        // A rejected replacement restores the frozen image. Its toolbar has no torch.
        val kept = ui.session?.let { it.replacement && it.hasPhoto } == true
        failCapture(if (kept && issue == IqaIssue.TOO_DARK_ENABLE_TORCH)
            DailyText.darkNoLed else Instructions.quality(issue))
        if (issue in setOf(IqaIssue.TOO_DARK_ENABLE_TORCH, IqaIssue.TOO_DARK_NO_TORCH,
                IqaIssue.TOO_DARK_AFTER_LIGHT, IqaIssue.LIGHT_FAILED)) ui.poorLight()
    }

    private fun failCapture(reason: String) {
        cancelProcessingCue()
        ui.silenceLiveResult()
        ui.reject(reason)
        ui.session?.let { audio.feedback(it.notice) }
    }

    private fun fail(reason: TaskFailureReason) {
        val session = ui.session ?: return
        cancelProcessingCue()
        audio.cancelStream(stopAudio = false)
        val message = Instructions.failure(reason)
        when {
            reason == TaskFailureReason.BUSY_REJECTED -> {
                if (ui.session?.busy == true && !sessions.isBusy) {
                    ui.busy(message)
                } else {
                    ui.note(message, Tone.WARNING)
                }
                audio.feedback(message)
            }
            // Finder and shutter failures own their notification, including any active guide.
            session.following -> endFinder(message, Tone.ERROR)
            session.operation == Operation.CAPTURING -> failCapture(message)
            else -> {
                if (session.operation == Operation.INFERRING) runtime.clearRetainedResult()
                ui.silenceLiveResult()
                ui.failed(message)
                audio.feedback(message)
            }
        }
        if (reason == TaskFailureReason.VLM_UNAVAILABLE && state.setup.ready && state.prompt == null) offerPortable()
    }

    private fun singleResult(result: TaskOutput) {
        val session = ui.session ?: return
        if (!result.isFinal) {
            if (result.streamText.isNotEmpty() || !result.latestClauseForTts.isNullOrBlank()) {
                cancelProcessingCue()
            }
            if (session.mode == FeatureMode.OCR && result.streamText.isNotEmpty()) {
                ui.partial(result.streamText)
            }
            result.latestClauseForTts?.takeIf { it.isNotBlank() }?.let { chunk ->
                if (session.mode == FeatureMode.TRAFFIC_SIGN) {
                    if (result.streamText.isNotEmpty()) ui.append(result.streamText)
                    if (result.isWaitingForSecondaryVlm || result.streamText.isEmpty()) {
                        ui.note(chunk, Tone.NORMAL)
                        if (!state.settings.access.touchExploration && !state.settings.preferences.autoReadResult) {
                            audio.feedback(chunk)
                        }
                    } else {
                        ui.clearNotice()
                    }
                }
                audio.streamChunk(chunk)
            }
            return
        }
        cancelProcessingCue()
        if (result.failureReason != null && result.failureReason != TaskFailureReason.NO_OUTPUT) {
            audio.cancelStream()
            return fail(requireNotNull(result.failureReason))
        }
        if (result.isOfflineModelMissing) {
            audio.cancelStream()
            return fail(TaskFailureReason.MODEL_NOT_INSTALLED)
        }
        val caution = result.needsCaution
        val includeCurrencyDisclaimer = session.mode == FeatureMode.CURRENCY && !session.currencyDisclaimerShown
        val finalText = ResultText.final(session.mode, result, includeCurrencyDisclaimer)
        val secondaryEmptyCue = "Chưa đọc thêm được biển khác.".takeIf { result.secondaryVlmEmpty }
        val markCurrencyDisclaimer = includeCurrencyDisclaimer &&
            result.currencyResult?.confirmedNotes?.isNotEmpty() == true
        ui.complete(secondaryEmptyCue, markCurrencyDisclaimer, caution)
        val streamTrimmed = result.streamText.trim()
        val partialCue = if (session.mode == FeatureMode.TRAFFIC_SIGN) "Nội dung chưa đầy đủ." else "Kết quả chưa đầy đủ."
        val onlyPartialTruncated = result.isPartialTruncated && streamTrimmed.isNotBlank() && (
            finalText == "Kết quả chưa đầy đủ.\n$streamTrimmed" ||
                finalText == "Nội dung chưa đầy đủ.\n$streamTrimmed" ||
                finalText.replace("\n$partialCue\n", "\n") == streamTrimmed
        )
        val matchesStream = (!caution && finalText == streamTrimmed && finalText.isNotBlank()) ||
            onlyPartialTruncated
        audio.finishStreamAndPresent(
            finalText,
            exactMatchWithStream = matchesStream,
            trailingStreamCue = secondaryEmptyCue ?: if (onlyPartialTruncated) partialCue else null,
        )
        if (secondaryEmptyCue != null) {
            ui.note(secondaryEmptyCue, Tone.NORMAL)
            if (state.settings.access.touchExploration) ui.reader(secondaryEmptyCue)
            else if (!state.settings.preferences.autoReadResult) audio.feedback(secondaryEmptyCue)
        }
        audio.warnSevereThermalIfNeeded(
            isSevere = runtime.thermalSevere(),
            nowMs = runtime.nowMs(),
            cooldownMs = timing().severeThermalAlertCooldownMs,
            updateNotice = ui.session?.notice.isNullOrBlank(),
        )
    }

    fun askThisImage(previousApproved: Boolean = false) = vqaActions.askThisImage(previousApproved)

    fun expireUnclaimedResult(): Boolean = vqaActions.expireUnclaimedResult()

    fun replace() {
        val session = ui.session ?: return
        if (!session.frozen || session.busy || state.recording) return
        ui.replace()
        // A guided visit narrates the real shutter once the camera reports READY.
        if (!state.walk.enabled || state.walk.chapter != session.mode) {
            audio.feedback(if (state.settings.preferences.showGuides) DailyText.keepStill else "Đang mở camera chụp ảnh mới.")
        }
    }

    fun cancelReplacement() {
        if (ui.session?.replacement != true) return
        sessions.cancelAndBumpEpoch()
        ui.undoReplacement()
        audio.feedback("Đã hủy chụp lại. Giữ ảnh trước.")
    }

    fun submit() {
        val session = ui.session ?: return
        if (state.recording || session.busy || sessions.isBusy) {
            val msg = Instructions.failure(TaskFailureReason.BUSY_REJECTED)
            ui.note(msg, Tone.WARNING)
            if (!state.recording) audio.feedback(msg)
            return
        }
        if (session.finder) finderActions.submit(session) else vqaActions.ask(session, session.draft.trim())
    }

    fun retryQuestion() = vqaActions.retryQuestion()

    fun startFinder(match: TargetLexiconMatch) = finderActions.startFinder(match)

    fun endFinder(message: String = DailyText.stopFind, tone: Tone = Tone.NORMAL, userStopped: Boolean = false) =
        finderActions.endFinder(message, tone, userStopped)

    fun pause() {
        val session = ui.session ?: return
        val wasInferring = session.operation == Operation.INFERRING
        cancelProcessingCue()
        audio.cancel()
        if (session.following) endFinder() else sessions.onAppBackgroundedPreserveVqa(conversation)
        if (wasInferring) runtime.clearRetainedResult()
        ui.suspendCapture()
    }
}
