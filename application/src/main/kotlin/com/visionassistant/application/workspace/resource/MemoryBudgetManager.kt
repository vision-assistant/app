package com.visionassistant.application.workspace.resource

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine

class MemoryBudgetManager(
    private val vlmEngine: VlmEngine,
    private val specialistEngine: SpecialistVisionEngine,
    private val speechEngine: SpeechEngine,
    private val shouldEvictVlmForSpecialist: () -> Boolean = { true },
) {
    suspend fun prepareForVlm() {
        specialistEngine.unloadAll()
    }

    suspend fun prepareForSpecialist() {
        if (shouldEvictVlmForSpecialist()) {
            vlmEngine.unload()
        }
    }

    suspend fun onTimeoutReset() {
        vlmEngine.unload()
        specialistEngine.unloadAll()
    }

    suspend fun onLowMemoryTrim() {
        vlmEngine.unload()
        specialistEngine.unloadAll()
        // The session alone owns its anchor. UI_HIDDEN must not erase a valid conversation.
        speechEngine.releaseCaches()
    }
}
