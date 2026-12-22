package com.visionassistant.infrastructure.android.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.view.PreviewView
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** The visible preview can be rotated and cropped. Never treat its coordinates as raw sensor fractions. */
internal class CameraXMetering(
    private val camera: Camera,
    private val preview: PreviewView,
    private val main: Executor,
) : CameraPointFocus.Lens {
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    fun supportsTouchFocus(): Boolean = runCatching {
        val info = Camera2CameraInfo.from(camera.cameraInfo)
        val modes = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val regions = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        // A fixed lens or AE-only support can still produce a successful metering future.
        regions > 0 && modes?.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) == true
    }.getOrDefault(false)

    override fun start(x: Float, y: Float, hold: Boolean, timeoutMs: Long, done: (Boolean) -> Unit): Boolean {
        if (preview.width == 0 || preview.height == 0 || !preview.isAttachedToWindow) return false
        return runCatching {
            val point = preview.meteringPointFactory.createPoint(x * preview.width, y * preview.height)
            // A tap in the margins of a fitted preview does not hit a sensor location.
            if (point.x !in 0f..1f || point.y !in 0f..1f) return false
            val builder = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            if (hold) builder.disableAutoCancel() else builder.setAutoCancelDuration(timeoutMs, TimeUnit.MILLISECONDS)
            val action = builder.build()
            if (!camera.cameraInfo.isFocusMeteringSupported(action)) return false
            val request = camera.cameraControl.startFocusAndMetering(action)
            request.addListener({ done(runCatching { request.get().isFocusSuccessful }.getOrDefault(false)) }, main)
            true
        }.getOrDefault(false)
    }

    override fun cancel() {
        runCatching { camera.cameraControl.cancelFocusAndMetering() }
    }

    companion object {
        /** Preserve the capture and sonar fallback for users who never touch the preview. */
        fun center(camera: Camera, autoCancelSec: Long): Boolean = runCatching {
            val center = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(.5f, .5f)
            val action = FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(autoCancelSec.coerceAtLeast(1L), TimeUnit.SECONDS)
                .build()
            if (!camera.cameraInfo.isFocusMeteringSupported(action)) return false
            camera.cameraControl.startFocusAndMetering(action)
            true
        }.getOrDefault(false)
    }
}
