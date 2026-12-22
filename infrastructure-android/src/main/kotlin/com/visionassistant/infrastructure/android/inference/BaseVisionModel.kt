package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.infrastructure.nativeapi.NativeRuntime

internal abstract class BaseVisionModel(
    protected val memoryMonitor: MemoryThermalGuard,
) {
    abstract val isLoaded: Boolean

    abstract suspend fun load(descriptor: ModelDescriptor): Boolean

    abstract suspend fun unload()

    protected fun ensureRamBudget(requiredMb: Int): Boolean =
        memoryMonitor.ensureRamBudget(requiredMb)

    protected fun syncThermalProfile() {
        NativeRuntime.setThermalLevel(memoryMonitor.thermalLevel.wireLevel)
    }
}
