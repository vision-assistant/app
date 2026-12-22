package com.visionassistant.domain.speech

/** One note followed by intentional silence. A gap is part of a signal, never a new event. */
data class ToneSegment(
    val freqHz: Double,
    val durationMs: Int,
    val amplitude: Double,
    val gapAfterMs: Int = 0,
) {
    init {
        require(freqHz > 0 && durationMs > 0 && amplitude in 0.0..1.0 && gapAfterMs >= 0)
    }
}

/** Alternating pulse and silence durations, starting with a pulse. Empty means silent to touch. */
data class FeedbackPattern(
    val tones: List<ToneSegment>,
    val pulsesMs: List<Long>,
    val fallbackMs: Long = pulsesMs.firstOrNull() ?: 0L,
) {
    init {
        require(pulsesMs.isEmpty() || pulsesMs.size % 2 == 1)
        require(pulsesMs.all { it > 0L })
    }
}

/** Equal high notes identify a centred target. Rising and falling pairs have separate meanings. */
data class HapticAudioPolicy(
    val earconSampleRateHz: Int = SAMPLE_RATE_HZ,
    val earconFadeMinDivisor: Int = FADE_DIVISOR,
    val earconSleepBufferMs: Long = 25L,
    val capture: FeedbackPattern = FeedbackPattern(listOf(ToneSegment(740.0, 105, .34)), listOf(38L)),
    val thinking: FeedbackPattern = FeedbackPattern(listOf(ToneSegment(392.0, 80, .19)), emptyList()),
    val result: FeedbackPattern = FeedbackPattern(
        listOf(ToneSegment(494.0, 90, .31, 55), ToneSegment(784.0, 150, .33)), listOf(40L),
    ),
    val busy: FeedbackPattern = FeedbackPattern(listOf(ToneSegment(330.0, 170, .31)), listOf(50L)),
    val centered: FeedbackPattern = FeedbackPattern(
        listOf(ToneSegment(988.0, 126, .36, 92), ToneSegment(988.0, 126, .36)), listOf(52L, 118L, 52L),
    ),
    val warning: FeedbackPattern = FeedbackPattern(
        listOf(ToneSegment(622.0, 150, .33, 68), ToneSegment(349.0, 210, .38)), listOf(110L, 95L, 135L),
    ),
    val mutedAlert: FeedbackPattern = FeedbackPattern(emptyList(), listOf(55L, 50L, 55L, 50L, 90L), 110L),
    val microphoneStartMs: Long = 38L,
    val microphoneEndMs: Long = 28L,
) {
    fun pattern(signal: HapticSignal): FeedbackPattern = when (signal) {
        HapticSignal.CAPTURE_CONFIRM -> capture
        HapticSignal.THINKING_PULSE -> thinking
        HapticSignal.RESULT_READY -> result
        HapticSignal.BUSY_REJECT -> busy
        HapticSignal.TARGET_CENTERED_PULSE -> centered
        HapticSignal.WARNING_DOUBLE_PULSE -> warning
        HapticSignal.AUDIO_MUTED_ALERT -> mutedAlert
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FADE_DIVISOR = 6
    }
}
