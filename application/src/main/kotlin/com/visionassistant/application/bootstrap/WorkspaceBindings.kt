package com.visionassistant.application.bootstrap

import com.visionassistant.application.workspace.capture.control.CameraLightActions
import com.visionassistant.application.workspace.capture.control.CaptureActions
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.session.transition.CaptureTransitions
import com.visionassistant.application.workspace.session.transition.ConversationTransitions
import com.visionassistant.application.workspace.session.transition.DictationTransitions
import com.visionassistant.application.workspace.session.transition.FinderTransitions
import com.visionassistant.application.workspace.session.transition.LightTransitions
import com.visionassistant.application.workspace.session.transition.PlaybackTransitions
import com.visionassistant.application.workspace.session.transition.ScreenStore
import com.visionassistant.domain.task.FeatureMode
import kotlinx.coroutines.CoroutineScope

/** The feature dependencies become available as one unit after loading the definitions. */
internal class WorkspaceBindings(
    private val scope: CoroutineScope,
    ui: ScreenStore,
    vault: FrameBufferVault,
    val services: FeatureServices,
    onPortableOffer: () -> Unit,
) {
    val runtime = FeatureRuntime(services, vault) { ui.current }
    val audio = AudioActions(
        scope, PlaybackTransitions(ui), DictationTransitions(ui), runtime.speech,
        runtime.setupCueSpeaker, timing = { services.timing }, haptics = services.haptics,
    ) { runtime.isPiperTtsReady }
    val light = CameraLightActions(scope, LightTransitions(ui), runtime.camera, audio)
    val capture = CaptureActions(
        scope, CaptureTransitions(ui), FinderTransitions(ui), ConversationTransitions(ui), runtime, audio,
        timing = { services.timing }, haptics = { services.haptics }, offerPortable = onPortableOffer,
    )

    fun leaveMode() {
        light.stop()
        runtime.sessions.cancelAndBumpEpoch()
        audio.cancel()
        runtime.conversation.clearSession()
    }

    fun prepareMode(mode: FeatureMode) {
        if (runtime.lowMemory()) {
            runtime.sessions.prepareForModeSwitch(scope, mode)
        } else if (mode.usesVlmPrimary) {
            runtime.sessions.prewarmVlmInBackground(scope, runtime.models, mode)
        }
    }

    fun warnIfOverheating(): Boolean {
        return audio.warnSevereThermalIfNeeded(
            isSevere = runtime.thermalSevere(),
            nowMs = runtime.nowMs(),
            cooldownMs = services.timing.severeThermalAlertCooldownMs,
        )
    }
}
