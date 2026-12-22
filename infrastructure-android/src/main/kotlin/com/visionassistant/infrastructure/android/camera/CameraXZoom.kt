package com.visionassistant.infrastructure.android.camera

import androidx.camera.core.Camera
import androidx.camera.core.ZoomState
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.visionassistant.application.api.ZoomLevel
import java.util.concurrent.Executor

/** CameraControl changes the shared camera stream for Preview and ImageAnalysis. */
internal class CameraXZoom(
    private val camera: Camera,
    private val owner: LifecycleOwner,
    private val main: Executor,
) : CameraZoom.Lens {
    private val events = camera.cameraInfo.zoomState
    private var observer: Observer<ZoomState>? = null

    override fun observe(report: (ZoomLevel?) -> Unit) {
        val listener = Observer<ZoomState> { state ->
            report(ZoomLevel.supported(state.zoomRatio, state.minZoomRatio, state.maxZoomRatio))
        }
        observer = listener
        events.observe(owner, listener)
    }

    override fun request(ratio: Float, complete: (Boolean) -> Unit) {
        val result = camera.cameraControl.setZoomRatio(ratio)
        result.addListener({ complete(runCatching { result.get() }.isSuccess) }, main)
    }

    override fun disconnect() {
        observer?.let(events::removeObserver)
        observer = null
    }
}
