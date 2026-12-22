package com.visionassistant.application.port.audio

/** Pre-Piper system TTS fallback strictly scoped to first-run setup when TalkBack is off. */
interface SetupCueSpeaker {
    fun speakSetupCue(textVi: String, speedScale: Float = 1.0f) = Unit
    fun stop() = Unit
    fun shutdown() = Unit
}
