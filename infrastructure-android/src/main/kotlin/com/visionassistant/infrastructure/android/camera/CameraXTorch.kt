package com.visionassistant.infrastructure.android.camera

import androidx.camera.core.Camera
import androidx.camera.core.TorchState
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.util.concurrent.Executor

/** One adapter per CameraX binding. The observable and the returned future have separate lifetimes. */
internal class CameraXTorch(
    private val camera: Camera,
    private val owner: LifecycleOwner,
    private val main: Executor,
) : CameraTorch.Lamp {
    private val events = camera.cameraInfo.torchState
    private var observer: Observer<Int>? = null

    override fun observe(report: (Boolean) -> Unit) {
        val listener = Observer<Int> { report(it == TorchState.ON) }
        observer = listener
        listener.onChanged(events.value ?: TorchState.OFF)
        events.observe(owner, listener)
    }

    override fun request(enabled: Boolean, completed: (Boolean) -> Unit) {
        val operation = camera.cameraControl.enableTorch(enabled)
        operation.addListener({ completed(runCatching { operation.get() }.isSuccess) }, main)
    }

    override fun disconnect() {
        observer?.let(events::removeObserver)
        observer = null
    }
}
