package com.visionassistant.infrastructure.android.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.visionassistant.domain.vision.VisionGatePolicy

/** One CameraX group gives the view and image analysis the same viewport and zoom transform. */
internal class CameraUseCases(
    view: PreviewView,
    viewport: ViewPort,
    private val defaults: VisionGatePolicy,
    onCaptureState: (focus: Int?, exposure: Int?) -> Unit,
) {
    // Prefer the rear sensor's full field for both streams. A 16:9 request can
    // crop a 4:3 sensor before the viewfinder even sees it.
    private val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
    private val preview = buildPreviewUseCase(view, object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            onCaptureState(result.get(CaptureResult.CONTROL_AF_STATE), result.get(CaptureResult.CONTROL_AE_STATE))
        }
    })
    val analysis = buildImageAnalysisUseCase()
    val group: UseCaseGroup = UseCaseGroup.Builder().setViewPort(viewport)
        .addUseCase(preview).addUseCase(analysis).build()

    fun unbind(provider: ProcessCameraProvider?) {
        analysis.clearAnalyzer()
        provider?.unbind(preview, analysis)
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    fun readsRealtimeTimestamp(selected: Camera): Boolean =
        Camera2CameraInfo.from(selected.cameraInfo)
            .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun buildPreviewUseCase(
        view: PreviewView,
        captureStateCallback: CameraCaptureSession.CaptureCallback,
    ): Preview {
        val showBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        // CameraX owns continuous AF and switches to AUTO for a metering request. Interop overrides would pin it.
        Camera2Interop.Extender(showBuilder)
            .setSessionCaptureCallback(captureStateCallback)
        return showBuilder.build().also { it.surfaceProvider = view.surfaceProvider }
    }

    private fun buildImageAnalysisUseCase(): ImageAnalysis {
        val selector = ResolutionSelector.Builder().setAspectRatioStrategy(ratio)
            .setResolutionStrategy(ResolutionStrategy(
                Size(defaults.previewTargetWidthPx, defaults.previewTargetHeightPx),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
            )).build()
        val readBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        return readBuilder.build()
    }
}
