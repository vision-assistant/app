package com.visionassistant.application.port.capture

import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface FrameSource {
    /** Change of field of view invalidates localization and answers still in flight. */
    val framingRevision: StateFlow<Long>? get() = null
    val hasRearCamera: Boolean
    val torchState: StateFlow<CameraLight>
    val dimPreview: Flow<Boolean> get() = kotlinx.coroutines.flow.emptyFlow()
    val hasFlashUnit: Boolean get() = torchState.value != CameraLight.UNAVAILABLE
    suspend fun captureWithGate(policy: VisionGatePolicy, strictGlare: Boolean): FrameBuffer? = captureBestFrame(policy)
    suspend fun captureBestFrame(policy: VisionGatePolicy): FrameBuffer?
    fun openPacedStream(intervalMs: () -> Long): Flow<FrameBuffer> = openFrameStream(1_000f / intervalMs())
    fun openFrameStream(targetHz: Float): Flow<FrameBuffer>
    /** Optional, never requires a sensor on devices without a gyroscope. */
    fun finderRotation(): Flow<com.visionassistant.domain.finder.RotationSample> = kotlinx.coroutines.flow.emptyFlow()
    fun samplePosture(policy: VisionGatePolicy): PostureSnapshot
    fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean): IqaReport
    /** True only after the same camera has confirmed the command and the requested state. */
    suspend fun setTorch(enabled: Boolean): Boolean
    fun turnOffTorch()
    /** Triggers a single center AF/AE metering pass when supported by hardware; returns true if dispatched. */
    suspend fun refocusCenter(): Boolean = false
    fun release()
}
