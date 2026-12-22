package com.visionassistant.application.api

import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.CameraLight

enum class Page { SETUP, HOME, SETTINGS, PERMISSIONS, FEATURE }
enum class Tone { NORMAL, WARNING, ERROR, SUCCESS }
enum class LightingAlert { NONE, IMAGE, SWITCH }
enum class Access { REQUEST, GRANTED, BLOCKED, UNAVAILABLE }
enum class Sensor { CAMERA, MIC }
enum class Feed { OPENING, READY, FAILED }
enum class Operation { IDLE, CAPTURING, INFERRING, ASKING, FINDING }
enum class Voice { QUIET, LISTENING, FINISHING }

/** The control that owns the current app voice. A screen reader never owns an app playback. */
enum class SpeechPurpose { NONE, FEATURE, HINT, SAMPLE, FEEDBACK }

data class DeviceAccess(
    val camera: Access = Access.REQUEST,
    val mic: Access = Access.REQUEST,
    val touchExploration: Boolean = false,
) {
    operator fun get(sensor: Sensor) = if (sensor == Sensor.CAMERA) camera else mic
}

sealed interface Prompt {
    data object ReplacePhoto : Prompt
    data object SavePhoto : Prompt
    data object AskPrevious : Prompt
    data object LeaveConversation : Prompt
    data object LeaveResult : Prompt
    data object LeaveDraft : Prompt
    data object SkipGuide : Prompt
    data object DisableGuide : Prompt
    data object RestartGuide : Prompt
    data object ReplaceDraft : Prompt
    data object MobileData : Prompt
    data class PortableVision(val bytes: Long) : Prompt
    data class Permission(val sensor: Sensor) : Prompt
    data class ConfirmTarget(val target: TargetLexiconMatch, val omitted: String? = null) : Prompt
}

data class AssistantState(
    val page: Page = Page.SETUP,
    val settings: SettingsState = SettingsState(),
    val playback: PlaybackState = PlaybackState(),
    val setup: StartupState = StartupState(),
    val session: Workspace? = null,
    val light: CameraLight = CameraLight.UNAVAILABLE,
    val dimPreview: Boolean = false,
    val foreground: Boolean = true,
    val prompt: Prompt? = null,
    val message: String = "",
    val promptId: Long = 0,
    val walk: FirstUse.Walk = FirstUse.Walk(),
) {
    val recording get() = playback.voice != Voice.QUIET
    val readingGuide get() = playback.speechPurpose == SpeechPurpose.FEATURE || playback.speechPurpose == SpeechPurpose.HINT
    val searchPausedForReader get() = session?.following == true && playback.readerCue?.holdsSearch == true
    val readingHint get() = playback.speaking && playback.speechPurpose == SpeechPurpose.HINT
    val samplingVoice get() = page == Page.SETTINGS && playback.speaking && playback.speechPurpose == SpeechPurpose.SAMPLE && prompt == null
    val waitingForVision get() = !setup.ready && session != null
    // Do not let the inactivity timeout interrupt a large foreground transfer or first inference.
    // Explicit screen-off, leaving the app, dialogs and failures still release the window flag.
    val keepAwake get() = foreground && prompt == null && if (setup.ready) (session?.following == true || session?.busy == true || recording || playback.speaking) else !setup.failed
    val canOpenPreferences get() = page == Page.FEATURE && foreground && setup.ready && prompt == null &&
        !recording && session?.let { !it.zoomed && !it.replacement && !it.lightBusy && (!it.busy || it.following) } == true
    val lightAvailable get() = previewWanted && session?.feed == Feed.READY && light != CameraLight.UNAVAILABLE
    val canChangeLight get() = lightAvailable && prompt == null && !recording &&
        session?.let { !it.lightBusy && (!it.busy || it.following) } == true
    val previewWanted get() = foreground && page == Page.FEATURE && !waitingForVision &&
        settings.access.camera == Access.GRANTED && session?.requiresPreview == true
}

/** One visit to the camera or the question composer. Never identify a step by frame count. */
data class GuideKey(val bind: Long, val mode: FeatureMode, val composer: Boolean, val touch: Boolean)

/** Only used for an explicit replay, or a message without another live semantic owner. */
data class ReaderCue(
    val serial: Long,
    val words: String,
    val viaCoach: Boolean = false,
    val turn: Int? = null,
    val holdsSearch: Boolean = false,
)

val AssistantState.guideKey: GuideKey? get() {
    val s = session ?: return null
    if (page != Page.FEATURE || !foreground || waitingForVision || prompt != null || recording ||
        s.search.finderStopped || s.busy || s.zoomed || s.replacement || s.previousResult || s.hasDraft ||
        s.canReadResult || s.interruptsGuidance || s.conversation.transcript.isNotEmpty()) return null
    if (!s.chatVisible && (settings.access.camera != Access.GRANTED || s.feed != Feed.READY)) return null
    return GuideKey(s.bindGeneration, s.mode, s.chatVisible, settings.access.touchExploration)
}
