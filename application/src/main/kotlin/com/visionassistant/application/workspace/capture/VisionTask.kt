package com.visionassistant.application.workspace.capture

import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.flow.Flow

abstract class VisionTask(
    val mode: FeatureMode,
    val usesVlmPrimary: Boolean,
    val strictGlareCheck: Boolean = false,
    val gatePolicy: VisionGatePolicy = VisionGatePolicy.forMode(mode),
) {
    open fun validateFrame(frameSource: FrameSource, frame: FrameBuffer): IqaReport =
        frameSource.evaluateQuality(frame, gatePolicy, strictGlareCheck)

    abstract fun executeSingleShot(frame: FrameBuffer): Flow<TaskOutput>
}
