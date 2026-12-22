package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.CameraLight
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread state. CameraX acknowledges a request and reports the physical LED independently. */
internal class CameraTorch(private val timeoutMs: Long) {
    interface Lamp {
        fun observe(report: (Boolean) -> Unit)
        fun request(enabled: Boolean, completed: (Boolean) -> Unit)
        fun disconnect()
    }

    private class Change(val enabled: Boolean) {
        var accepted = false
        val result = CompletableDeferred<Boolean>()
    }

    private val observed = MutableStateFlow(CameraLight.UNAVAILABLE)
    val state = observed.asStateFlow()
    // CameraX can return the same hardware after rebinding. Each observation has its own owner.
    private class Binding(val lamp: Lamp)
    private var binding: Binding? = null
    private var pending: Change? = null
    @Volatile private var generation = 0L

    fun attach(device: Lamp) {
        detach()
        generation++
        val owner = Binding(device)
        binding = owner
        device.observe { on ->
            if (binding === owner) {
                observed.value = if (on) CameraLight.ON else CameraLight.OFF
                pending?.let(::acknowledge)
            }
        }
    }

    suspend fun set(enabled: Boolean): Boolean {
        val device = binding?.lamp ?: return false
        val change = Change(enabled)
        val previous = pending
        val ticket = ++generation
        pending = change
        previous?.result?.complete(false)
        var confirmed = false
        try {
            if (ticket != generation) return false
            device.request(enabled) { accepted ->
                if (pending === change) {
                    change.accepted = accepted
                    if (accepted) acknowledge(change) else change.result.complete(false)
                }
            }
            val accepted = withTimeoutOrNull(timeoutMs) { change.result.await() } == true
            confirmed = accepted && ticket == generation && matches(enabled)
            return confirmed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return false
        } finally {
            if (pending === change) {
                pending = null
                if (!confirmed && enabled) extinguish()
            }
        }
    }

    private fun matches(enabled: Boolean) =
        observed.value == if (enabled) CameraLight.ON else CameraLight.OFF

    private fun acknowledge(change: Change) {
        if (change.accepted && matches(change.enabled)) change.result.complete(true)
    }

    // A background capture may finish just as the next preview acquires the same physical camera.
    fun scheduleOff(main: Executor) {
        val ticket = generation
        main.execute { if (ticket == generation) extinguish() }
    }

    fun extinguish() = stop(detach = false)

    fun detach() = stop(detach = true)

    private fun stop(detach: Boolean) {
        val device = binding?.lamp ?: return
        generation++
        val previous = pending
        pending = null
        if (detach) binding = null
        runCatching { device.request(false) {} }
        if (detach) {
            device.disconnect()
            observed.value = CameraLight.UNAVAILABLE
        }
        previous?.result?.complete(false)
    }
}
