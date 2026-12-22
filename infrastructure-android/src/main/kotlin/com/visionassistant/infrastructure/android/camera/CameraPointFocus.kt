package com.visionassistant.infrastructure.android.camera

import com.visionassistant.application.api.FocusState
import com.visionassistant.application.api.FocusState.Phase
import com.visionassistant.application.api.FocusState.Point
import com.visionassistant.application.api.ViewfinderFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Serialised on the preview's main thread. A new camera or swipe away revokes all outstanding requests. */
internal class CameraPointFocus(private val timeoutMs: Long) : ViewfinderFocus {
    interface Lens {
        fun start(x: Float, y: Float, hold: Boolean, timeoutMs: Long, done: (Boolean) -> Unit): Boolean
        fun cancel()
    }

    private val current = MutableStateFlow<FocusState>(FocusState.Unavailable)
    override val state = current.asStateFlow()
    private var lens: Lens? = null
    private var scope: CoroutineScope? = null
    private var timer: Job? = null
    private var generation = 0L

    val ownsMetering: Boolean
        get() = (current.value as? Point)?.phase?.let { it != Phase.MISSED } == true

    fun attach(scope: CoroutineScope, lens: Lens) {
        detach()
        this.scope = scope
        this.lens = lens
        current.value = FocusState.Auto
    }

    fun detach() {
        resumeAuto()
        scope = null
        lens = null
        current.value = FocusState.Unavailable
    }

    override fun resumeAuto() {
        generation++
        timer?.cancel()
        timer = null
        if (ownsMetering) lens?.cancel()
        current.value = if (lens == null) FocusState.Unavailable else FocusState.Auto
    }

    override fun aim(xFraction: Float, yFraction: Float, lock: Boolean): Boolean {
        val bound = lens ?: return false
        if (xFraction !in 0f..1f || yFraction !in 0f..1f) return false
        if (!lock && (current.value as? Point)?.phase == Phase.LOCKED) {
            resumeAuto()
            return true
        }
        val id = ++generation
        val point = Point(xFraction, yFraction, Phase.SEEKING)
        current.value = point
        schedule(timeoutMs) {
            if (current.value == point) miss(point) else resumeAuto()
        }
        // CameraX cancels its previous request on replacement. Its previous listener can run synchronously.
        val started = bound.start(xFraction, yFraction, lock, timeoutMs) { focused ->
            if (id == generation && current.value == point) {
                when {
                    !focused -> miss(point)
                    lock -> {
                        timer?.cancel()
                        current.value = point.copy(phase = Phase.LOCKED)
                    }
                    else -> current.value = point.copy(phase = Phase.FOCUSED)
                }
            }
        }
        if (!started && id == generation) miss(point)
        return started
    }

    private fun miss(point: Point) {
        resumeAuto()
        current.value = point.copy(phase = Phase.MISSED)
        schedule(MISS_VISIBILITY_MS) { resumeAuto() }
    }

    private fun schedule(duration: Long, action: () -> Unit) {
        timer?.cancel()
        timer = scope?.launch {
            delay(duration)
            action()
        }
    }

    private companion object {
        const val MISS_VISIBILITY_MS = 900L
    }
}
