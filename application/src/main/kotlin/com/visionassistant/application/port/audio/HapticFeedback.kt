package com.visionassistant.application.port.audio

import com.visionassistant.domain.speech.HapticSignal

fun interface HapticFeedback {
    fun emit(signal: HapticSignal, enabled: Boolean)
    suspend fun awaitAudioIdle(maxWaitMs: Long) = Unit
}
