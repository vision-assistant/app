package com.visionassistant.application.api

/** One short press, scoped to a visible workspace. The system always owns accessibility volume. */
enum class VolumeButton { DOWN, UP }

/** No frame, input text or transcript is retained between key-down and key-up. */
@ConsistentCopyVisibility
data class VolumeBinding internal constructor(
    val command: Action,
    private val session: Long,
    private val dialog: Long,
    private val revision: Long,
    private val operation: Long,
    private val voice: Voice,
    private val speakingOwner: SpeechPurpose?,
    private val frozen: Boolean,
    private val turns: Int,
    private val step: FirstUse.Address?,
)

fun AssistantState.volumeBinding(button: VolumeButton): VolumeBinding? {
    val s = session ?: return null
    if (!foreground || page != Page.FEATURE || !setup.ready || prompt != null || s.zoomed ||
        !settings.preferences.volumeShortcuts || settings.access.touchExploration) return null
    val guide = currentGuide
    val command = when {
        // The microphone owns both buttons until the recognizer releases it.
        recording && button == VolumeButton.UP -> Action.CancelVoice
        recording -> if (playback.voice == Voice.LISTENING) Action.FinishVoice else return null
        button == VolumeButton.UP -> when {
            readingHint -> guide?.let { Action.StopHint(it.address) } ?: Action.ToggleSpeech
            playback.speaking -> Action.ToggleSpeech
            s.busy && !s.following -> return null
            !s.canReadResult && !s.hasDraft && guide != null -> Action.ReplayHint(guide.address)
            else -> Action.ToggleSpeech
        }
        s.following -> Action.StopFinding
        s.busy -> Action.StopOperation(s.operationId)
        s.lightBusy -> return null
        s.chatVisible -> if (s.hasDraft) Action.Submit else Action.Capture
        s.resultPhotoVisible -> Action.Capture // Always opens the same confirmation as the shutter.
        settings.access.camera != Access.GRANTED -> return null
        s.search.finderStopped || s.feed == Feed.FAILED -> Action.RestartCamera
        s.feed != Feed.READY -> return null
        s.finder -> if (s.hasDraft) Action.Submit else Action.ToggleSpeech
        else -> Action.Capture
    }
    // A guide can move between controls that both use the shutter. The original
    // release must not operate a new step. Position updates are not new searches.
    val step = guide?.address?.takeUnless { command == Action.StopFinding }
    val owner = playback.speechPurpose.takeIf { button == VolumeButton.UP && playback.speaking }
    return VolumeBinding(command, s.bindGeneration, promptId, s.editRevision, s.operationId, playback.voice,
        owner, s.frozen, s.conversation.latestTurn, step)
}
