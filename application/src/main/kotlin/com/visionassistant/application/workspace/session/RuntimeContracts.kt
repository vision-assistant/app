package com.visionassistant.application.workspace.session

import com.visionassistant.application.mode.finder.ObjectTracker
import com.visionassistant.application.mode.vqa.VqaSession
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.vision.FrameBuffer

internal interface OperationRuntime {
    val sessions: WorkspaceSession
    val models: ModelStore
    val thermalSevere: () -> Boolean
    val nowMs: () -> Long
}

internal interface FinderRuntime : OperationRuntime {
    fun tracker(): ObjectTracker
    val prompts: PromptCatalog
}

internal interface ConversationRuntime : OperationRuntime {
    val speech: SpeechController
    val conversation: VqaSession
    fun owns(photoId: PhotoId): Boolean
}

internal interface CaptureRuntime : FinderRuntime, ConversationRuntime {
    fun retainResult(frame: FrameBuffer): PhotoId
    fun clearRetainedResult()
    fun single(mode: FeatureMode): VisionTask
}
