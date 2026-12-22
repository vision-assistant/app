package com.visionassistant.application.port.inference

import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer

interface SpecialistVisionEngine {
    suspend fun load(descriptor: ModelDescriptor): Boolean
    suspend fun load(descriptor: ModelDescriptor, generationConfig: VlmGenerationConfig): Boolean =
        load(
            descriptor.copy(
                imageMaxTokens = generationConfig.imageMaxTokens,
                contextWindowTokens = generationConfig.contextWindowTokens,
            )
        )
    suspend fun detectSigns(
        frame: FrameBuffer,
        descriptor: ModelDescriptor,
        labels: List<String>,
    ): List<DetectionBox>
    suspend fun detectSignsWithGate(
        frame: FrameBuffer,
        descriptor: ModelDescriptor,
        labels: List<String>,
    ): SignDetectionResult = SignDetectionResult(
        boxes = detectSigns(frame, descriptor, labels),
        placardEdgePassed = true,
        hadAmbiguousMargin = false,
    )
    suspend fun detectObjects(
        frame: FrameBuffer,
        descriptor: ModelDescriptor,
        labels: List<String>,
    ): List<DetectionBox>
    suspend fun detectAndClassifyNotes(
        frame: FrameBuffer,
        descriptor: ModelDescriptor,
    ): List<NoteCandidate>
    fun unload(modelId: ModelRole)
    fun unloadAll()
}
