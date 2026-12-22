package com.visionassistant.application.mode.ocr

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.generation.streamVlmSingleShot
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.flow.Flow

class OcrReadTask(
    private val vlmEngine: VlmEngine,
    private val modelStore: ModelStore,
    private val promptCatalog: PromptCatalog,
) : VisionTask(FeatureMode.OCR, usesVlmPrimary = true, strictGlareCheck = true) {
    override fun executeSingleShot(frame: FrameBuffer): Flow<TaskOutput> = streamVlmSingleShot(
        vlmEngine = vlmEngine,
        modelStore = modelStore,
        frame = frame,
        promptVi = promptCatalog.ocrPrompt,
        mode = FeatureMode.OCR,
    )
}
