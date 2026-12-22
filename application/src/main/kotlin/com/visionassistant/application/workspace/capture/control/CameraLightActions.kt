package com.visionassistant.application.workspace.capture.control

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.LightTransitions
import com.visionassistant.domain.vision.CameraLight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** One owner for manual commands. Automatic capture borrows the LED only when permitted. */
internal class CameraLightActions(
    private val scope: CoroutineScope,
    private val ui: LightTransitions,
    private val camera: FrameSource,
    private val audio: AudioActions,
) {
    private var pending: Job? = null
    private val observation = scope.launch {
        launch {
            camera.torchState.collect { actual -> ui.torch(actual) }
        }
        launch {
            camera.dimPreview.collect { dim -> ui.ambient(dim) }
        }
        // No repeated speech per frame. A result, dictation, dialog or the initial instruction
        // takes precedence. TalkBack reads the visible polite status and is never doubled here.
        var spokenAt: Long? = null
        ui.state.map { state ->
            if (state.playback.speaking || state.settings.access.touchExploration) null
            else Instructions.lightAdvice(state)?.let { state.session?.bindGeneration to it }
        }.distinctUntilChanged().collect { cue ->
            if (cue == null || spokenAt == cue.first) return@collect
            spokenAt = cue.first
            audio.feedback(cue.second)
        }
    }

    fun change(request: Action.ChangeLight) {
        val current = ui.current
        if (!current.canChangeLight || request.generation != current.session?.bindGeneration ||
            request.enabled == (camera.torchState.value == CameraLight.ON) || !camera.hasFlashUnit) return
        audio.interrupt()
        ui.request()
        pending = scope.launch {
            var updated = false
            try {
                val accepted = try {
                    camera.setTorch(request.enabled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (request.generation != ui.session?.bindGeneration || !ui.current.previewWanted) return@launch
                val on = camera.torchState.value == CameraLight.ON
                val ok = accepted && on == request.enabled
                val message = when {
                    !ok && request.enabled -> DailyText.ledFailed
                    !ok -> DailyText.offFailed
                    on -> DailyText.lit
                    else -> DailyText.unlit
                }
                updated = true
                ui.resolve(ok, message)
                val guideOwnsError = !ok && ui.current.currentGuide?.tip?.target == FirstUse.Target.LAMP
                if (guideOwnsError && ui.current.settings.access.touchExploration) ui.reader(message, viaCoach = true)
                else audio.feedback(message)
            } finally {
                if (!updated && request.generation == ui.session?.bindGeneration && ui.session?.lightBusy == true) {
                    ui.finish()
                }
            }
        }
    }

    fun stop() {
        pending?.cancel()
        pending = null
        camera.turnOffTorch()
        ui.finish()
    }

    fun close() {
        observation.cancel()
        stop()
    }
}
