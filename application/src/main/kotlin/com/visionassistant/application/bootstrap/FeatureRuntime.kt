package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.mode.currency.CurrencyTallyTask
import com.visionassistant.application.mode.finder.ObjectTracker
import com.visionassistant.application.mode.ocr.OcrReadTask
import com.visionassistant.application.mode.scene.SceneDescribeTask
import com.visionassistant.application.mode.sign.SignInterpretTask
import com.visionassistant.application.mode.vqa.VqaSession
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.application.workspace.resource.MemoryBudgetManager
import com.visionassistant.application.workspace.session.CaptureRuntime
import com.visionassistant.application.workspace.session.WorkspaceSession
import com.visionassistant.domain.finder.TargetQueryParser
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.FrameBuffer

internal class FeatureRuntime(
    private val ports: FeatureServices,
    private val vault: FrameBufferVault,
    state: () -> AssistantState,
) : CaptureRuntime {
    override val prompts = ports.definitions.prompts
    private val memory = MemoryBudgetManager(
        ports.vision,
        ports.detectors,
        ports.voice,
        ports.shouldEvictVlmForSpecialist,
    )
    val camera get() = ports.camera
    override val models get() = ports.models
    val lowMemory get() = ports.lowMemory
    override val thermalSevere get() = ports.thermalSevere
    override val nowMs get() = ports.now
    val setupCueSpeaker get() = ports.setupCueSpeaker
    val isPiperTtsReady get() = ports.voice.isTtsReady
    override val speech = SpeechController(
        ports.voice, { state().settings.preferences }, ports.timing,
        isTalkBackActiveProvider = { state().settings.access.touchExploration },
        compute = ports.compute,
    )
    override val sessions = WorkspaceSession(
        ports.camera, ports.vision, memory, speech, ports.haptics, ports.timing,
        ports.thermal, ports.now, ports.compute, ports.thermalSevere,
    )
    override val conversation = VqaSession(ports.vision, ports.models, vault, prompts, timingPolicy = ports.timing)
    override fun retainResult(frame: FrameBuffer) = vault.replace(frame)
    override fun clearRetainedResult() = vault.wipeAll()
    override fun owns(photoId: PhotoId) = vault.find(photoId) != null
    suspend fun releaseForHealth() = kotlinx.coroutines.withContext(ports.compute) {
        memory.onLowMemoryTrim()
    }
    override fun tracker() = ObjectTracker(ports.detectors, ports.models, ports.definitions.objects, ports.timing)

    val targets by lazy { TargetQueryParser(ports.definitions.objects) }

    fun banknotes() = CurrencyTallyTask(ports.detectors, ports.models)
    override fun single(mode: FeatureMode): VisionTask = when (mode) {
        FeatureMode.SCENE -> SceneDescribeTask(ports.vision, ports.models, prompts)
        FeatureMode.OCR -> OcrReadTask(ports.vision, ports.models, prompts)
        FeatureMode.TRAFFIC_SIGN -> SignInterpretTask(ports.detectors, ports.vision, ports.models, ports.definitions.signs, prompts)
        FeatureMode.CURRENCY -> banknotes()
        FeatureMode.VQA, FeatureMode.OBJECT_FINDER -> error("Use the dedicated conversational or tracking session")
    }
}
