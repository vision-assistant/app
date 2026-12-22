package com.visionassistant.infrastructure.android.camera

import com.visionassistant.application.api.ViewfinderZoom
import com.visionassistant.application.api.ZoomLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Main-thread control. CameraX can invalidate a previous request before the next one returns. */
internal class CameraZoom(
    private val timeoutMs: Long,
    private val invalidate: () -> Unit,
) : ViewfinderZoom {
    interface Lens {
        fun observe(report: (ZoomLevel?) -> Unit)
        fun request(ratio: Float, complete: (Boolean) -> Unit)
        fun disconnect()
    }

    private val display = MutableStateFlow<ZoomLevel?>(null)
    override val level = display.asStateFlow()
    private val framing = MutableStateFlow(0L)
    val revision = framing.asStateFlow()
    private val adjusting = MutableStateFlow(false)
    private var confirmed: ZoomLevel? = null
    private var lens: Lens? = null
    private var scope: CoroutineScope? = null
    private var timer: Job? = null
    private var binding = 0L
    private var command = 0L

    fun attach(scope: CoroutineScope, camera: Lens) {
        detach()
        this.scope = scope
        lens = camera
        val owner = binding
        try {
            camera.observe { value ->
                if (binding != owner || adjusting.value) return@observe
                if (confirmed != null && confirmed != value) invalidateFrame()
                confirmed = value
                display.value = value
            }
        } catch (_: RuntimeException) {
            // A broken zoom capability must not prevent autofocus, capture or torch use.
            detach()
        }
    }

    fun detach() {
        binding++
        command++
        timer?.cancel()
        timer = null
        val previous = lens
        lens = null
        scope = null
        if (confirmed != null) invalidateFrame()
        confirmed = null
        display.value = null
        adjusting.value = false
        previous?.disconnect()
    }

    private fun invalidateFrame() {
        framing.value++
        invalidate()
    }

    override fun setRatio(ratio: Float): Boolean {
        val camera = lens ?: return false
        val current = display.value ?: return false
        if (!ratio.isFinite() || ratio <= 0f) return false
        val next = ZoomLevel.supported(ratio.coerceIn(current.minimum, current.maximum),
            current.minimum, current.maximum) ?: return false
        if (next == current) return true
        val id = ++command
        timer?.cancel()
        if (!adjusting.value) {
            adjusting.value = true
            invalidateFrame()
        }
        display.value = next
        timer = scope?.launch {
            delay(timeoutMs)
            finish(id, null)
        }
        return try {
            camera.request(next.ratio) { applied -> finish(id, next.takeIf { applied }) }
            true
        } catch (_: RuntimeException) {
            finish(id, null)
            false
        }
    }

    private fun finish(id: Long, applied: ZoomLevel?) {
        if (id != command || !adjusting.value) return
        timer?.cancel()
        timer = null
        if (applied != null) confirmed = applied
        display.value = confirmed
        adjusting.value = false
    }

    fun acceptsFrame(version: Long) = !adjusting.value && version == revision.value

    suspend fun awaitSettled(): Long {
        adjusting.first { !it }
        return revision.value
    }
}
