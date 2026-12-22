package com.visionassistant.application.mode.finder.control

import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.mode.finder.FinderFeedback
import com.visionassistant.application.mode.finder.SonarFeedback
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.FinderRuntime
import com.visionassistant.application.workspace.session.transition.FinderTransitions
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.FinderRequest
import com.visionassistant.domain.finder.TrackingHint
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CoroutineScope

/** Coordinates continuous F5 Object Finder (YOLO live tracking + in-F5 VLM Visual Sonar). */
internal class FinderActions(
    private val scope: CoroutineScope,
    private val ui: FinderTransitions,
    private val runtime: FinderRuntime,
    private val audio: AudioActions,
    private val timing: () -> SessionTimingPolicy,
    private val ready: (Workspace) -> Boolean,
    private val fail: (TaskFailureReason) -> Unit,
) {
    private val state get() = ui.current
    private val sessions get() = runtime.sessions
    private val vibrate get() = state.settings.preferences.hapticFeedback

    fun submit(session: Workspace) {
        fun explainInput(message: String) {
            ui.note(message, Tone.WARNING)
            audio.feedback(message)
        }

        if (!ready(session)) return
        when (val request = session.search.request) {
            FinderRequest.Empty -> explainInput("Hãy nhập tên vật cần tìm.")
            FinderRequest.Negated -> explainInput("Đã hiểu. Hãy nhập tên vật cần tìm.")
            FinderRequest.Multiple -> explainInput("Chỉ nhập một vật cần tìm.")
            is FinderRequest.Confirm -> ui.dialog(Prompt.ConfirmTarget(request.match, request.omitted))
            is FinderRequest.Scan -> startVisualSonar(request.description)
            is FinderRequest.Track -> startFinder(request.match)
        }
    }

    fun startFinder(match: TargetLexiconMatch) {
        val session = ui.session ?: return
        if (!session.finder || !ready(session)) return
        val tracker = runtime.tracker()
        audio.cancel()
        val includeDistanceNote = !session.search.finderDistanceNoteShown
        val introLine = if (includeDistanceNote) {
            "Đang tìm ${match.canonicalVi}. Lia máy chậm quanh bạn; máy chỉ báo hướng theo khung hình, không đo khoảng cách."
        } else {
            "Đang tìm ${match.canonicalVi}. Lia máy chậm quanh bạn."
        }
        ui.track(match, introLine)
        sessions.startContinuousFinder(
            scope, tracker, match,
            feedback = trackingFeedback(match),
            onFailure = fail,
            awaitIntro = { introduce(introLine, scan = false) },
        )
    }

    /** Only an accepted search can speak. TalkBack owns the visible status when enabled. */
    private suspend fun introduce(line: String, scan: Boolean) {
        val intro = if (scan) audio.announceSonarCue(line) else audio.feedback(line)
        audio.warnSevereThermalIfNeeded(
            isSevere = runtime.thermalSevere(),
            nowMs = runtime.nowMs(),
            cooldownMs = timing().severeThermalAlertCooldownMs,
            updateNotice = ui.session?.notice.isNullOrBlank(),
        )
        intro?.join()
    }

    private fun reframe(target: String) {
        audio.interrupt()
        ui.reframe("Đang tìm $target.")
    }

    private fun trackingFeedback(match: TargetLexiconMatch) = FinderFeedback(
        hapticsEnabled = vibrate,
        onReframed = { reframe(match.canonicalVi) },
        onGuidanceUpdate = { update ->
            val before = ui.session
            val previous = before?.search?.guidance
            val text = ResultText.guidance(update)
            val stayingNotFound = update.zone == SpatialZone.NOT_FOUND &&
                previous?.zone == SpatialZone.NOT_FOUND &&
                update.hint == TrackingHint.POSITION &&
                !update.targetSwitched
            // A switch is an event, not a new position on the following frame.
            val prior = previous?.let { if (it.targetSwitched) ResultText.guidance(it.copy(targetSwitched = false)) else before.output }
                ?: before?.let { it.output.ifBlank { Instructions.status(it, state.playback.voice) } }
            val changed = !stayingNotFound && (update.zoneChanged || update.targetSwitched || prior != text)
            ui.guidance(update)
            if (changed) {
                audio.present(text)
            } else if (previous?.targetSwitched == true) {
                // Clear the one-shot prefix without speaking the very same position again.
                ui.position(text)
            }
        },
        onRotation = { hint ->
            val warning = hint == TrackingHint.MOVE_SLOWER
            val message = if (warning) "Lia máy chậm hơn." else "Đang tìm ${match.canonicalVi}."
            val changed = ui.session?.output != message
            ui.tracking(warning)
            audio.present(message, announce = warning && changed)
        },
        onVisibility = { issue ->
            val message = Instructions.visibility(issue)
            ui.warning()
            audio.present(message)
            if (!state.settings.preferences.autoReadResult) audio.feedback(message)
        },
        onObservationExpired = {
            ui.expired()
            audio.present("Đang tìm ${match.canonicalVi}. Chưa có hình ảnh đủ mới.")
        },
        onNotFoundReminder = {
            val reminder = "Chưa thấy ${match.canonicalVi}, hãy lia chậm sang hướng khác."
            ui.resume()
            audio.present(reminder)
        },
    )

    private fun sonarFeedback(target: String) = SonarFeedback(
        hapticsEnabled = vibrate,
        onReframed = { reframe(target) },
        onScanStarted = { audio.announceSonarCue("Giữ yên máy.", Tone.NORMAL) },
        onScanResult = { replyVi, isFirst ->
            val spoken = if (isFirst) {
                "$replyVi Hãy xoay sang góc khác rồi giữ yên."
            } else {
                replyVi
            }
            audio.presentSonarScanAndAwait(displayOutput = replyVi, spokenText = spoken)
        },
        onMovedTooFast = {
            audio.announceSonarCue("Máy di chuyển quá nhanh. Hãy dừng lại và giữ yên.", Tone.WARNING)
        },
        onIqaGuidance = { issue ->
            val message = Instructions.quality(issue).ifBlank { Instructions.visibility(issue) }
            if (message.isNotBlank()) audio.announceSonarCue(message, Tone.WARNING)
        },
        onThermalStopped = {
            endFinder("Thiết bị đang quá nóng, đã dừng quét để bảo vệ máy.", Tone.WARNING, userStopped = true)
        },
        onEmptyScan = {
            audio.announceSonarCue("Chưa nhận diện được góc này, hãy xoay nhẹ sang góc khác.", Tone.WARNING)
        },
    )

    private fun startVisualSonar(targetVi: String) {
        val session = ui.session ?: return
        val trimmed = targetVi.trim()
        if (trimmed.isEmpty() || !session.finder || !ready(session) || sessions.recovering) return
        audio.cancel()
        if (runtime.thermalSevere()) {
            // No search has started. Keep the editable target and avoid an idle stop command.
            val message = "Máy đang quá nóng. Hãy để máy nguội rồi chọn Tìm để thử lại."
            ui.note(message, Tone.WARNING)
            audio.feedback(message)
            return
        }
        val introLine = if (vibrate) {
            "Đang tìm $trimmed. Hãy hướng máy về một góc và giữ yên khi nghe tiếng bíp."
        } else {
            "Đang tìm $trimmed. Hãy hướng máy về một góc và giữ yên cho đến khi nghe kết quả."
        }
        ui.scan(trimmed, introLine)
        sessions.startVlmVisualSonar(
            scope = scope,
            modelStore = runtime.models,
            targetQueryVi = trimmed,
            feedback = sonarFeedback(trimmed),
            onFailure = fail,
            awaitIntro = { introduce(introLine, scan = true) },
            promptTemplateVi = runtime.prompts.visualSonarPromptTemplate,
        )
    }

    fun endFinder(message: String = DailyText.stopFind, tone: Tone = Tone.NORMAL, userStopped: Boolean = false) {
        if (ui.session?.following != true) return
        sessions.cancelAndBumpEpoch()
        audio.interrupt()
        ui.end(message, tone)
        // A guided stop announces the cause together with the actionable recovery control.
        if (state.currentGuide == null && (userStopped || tone != Tone.NORMAL)) audio.feedback(message)
    }
}
