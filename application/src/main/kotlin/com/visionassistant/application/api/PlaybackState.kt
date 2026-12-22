package com.visionassistant.application.api

data class PlaybackState(
    val voice: Voice = Voice.QUIET,
    val speaking: Boolean = false,
    val playingTurn: Int? = null,
    val resultLive: Boolean = false,
    val speechPurpose: SpeechPurpose = SpeechPurpose.NONE,
    val readerCue: ReaderCue? = null,
    val deferResult: Boolean = false,
) {
    /** A card has its own stop button. Brief feedback can be replaced immediately with a manual read. */
    fun speakerStopsSpeech(playing: Boolean = speaking): Boolean =
        playing && speechPurpose != SpeechPurpose.HINT && speechPurpose != SpeechPurpose.FEEDBACK
}
