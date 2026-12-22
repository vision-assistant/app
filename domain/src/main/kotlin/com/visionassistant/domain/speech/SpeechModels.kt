package com.visionassistant.domain.speech

enum class SttStatus {
    SUCCESS,
    EMPTY_SPEECH,
    CANCELLED,
    OFFLINE_MODEL_MISSING,
    MIC_HARDWARE_UNAVAILABLE,
    ENGINE_UNAVAILABLE,
}

data class SttResult(
    val status: SttStatus,
    val transcriptVi: String = "",
)

enum class HapticSignal {
    CAPTURE_CONFIRM,
    THINKING_PULSE,
    RESULT_READY,
    BUSY_REJECT,
    TARGET_CENTERED_PULSE,
    WARNING_DOUBLE_PULSE,
    AUDIO_MUTED_ALERT,
}

enum class SpeechAudioAlert {
    MUTED_VOLUME,
    AUDIO_BECOMING_NOISY,
    AUDIO_FOCUS_LOST,
}

data class SpeechAudioPolicy(
    val sampleRateHz: Int = 16_000,
    val blockSamples: Int = 320,
    val readPollMs: Long = 10L,
    val minVoiceSamplesMs: Int = 150,
    val maxInputMarginMs: Long = 140L,
    val initialNoiseFloor: Double = 0.008,
    val calibrationWindowMs: Int = 150,
    val noiseMin: Double = 0.002,
    val noiseMax: Double = 0.04,
    val noiseEmaAlpha: Double = 0.1,
    val onsetMultiplier: Double = 2.6,
    val onsetMin: Double = 0.012,
    val onsetMax: Double = 0.085,
    val hangoverMs: Int = 900,
    val vqaHangoverMs: Int = 1_400,
    val touchExplorationMicSettleMs: Long = 150L,
    val clauseSoftMaxChars: Int = 68,
    val clauseLookaheadChars: Int = 8,
    val clauseMinSplitChars: Int = 18,
)
