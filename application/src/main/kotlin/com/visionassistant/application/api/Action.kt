package com.visionassistant.application.api

import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ThemeMode

sealed interface Action {
    sealed interface Command : Action

    sealed interface Navigation : Command
    data class Open(val mode: FeatureMode) : Navigation
    data object Settings : Navigation
    data object Permissions : Navigation
    data object Back : Navigation
    data class Permission(val sensor: Sensor) : Navigation
    data object OpenIntro : Navigation
    data object Dismiss : Navigation
    data object OfferPortable : Navigation
    data object RetrySetup : Navigation
    data object UseMobile : Navigation
    data object KeepInstalled : Navigation

    // A late callback cannot confirm the next dialog.
    sealed interface Dialog : Action
    data class Confirm(val id: Long) : Dialog
    data class PromptVisible(val id: Long, val words: String, val manual: Boolean = false) : Dialog
    data class DismissPrompt(val id: Long) : Dialog

    sealed interface Guidance : Command
    data class GuideLayout(val mode: FeatureMode, val bind: Long, val layout: FirstUse.Layout) : Guidance
    data class PresentHint(val address: FirstUse.Address, val linear: Boolean, val left: Boolean) : Guidance
    data class BrowseHome(val address: FirstUse.Address, val previous: Boolean = false) : Guidance
    data class OpenModeGuide(val mode: FeatureMode, val bind: Long) : Guidance
    data class NextHint(val address: FirstUse.Address, val previous: Boolean = false) : Guidance
    data class CloseHints(val address: FirstUse.Address) : Guidance
    data class ReplayHint(val address: FirstUse.Address) : Guidance
    data class PlayHintSignal(val address: FirstUse.Address) : Guidance
    data class StopHint(val address: FirstUse.Address) : Guidance
    data class GuideVisible(val key: GuideKey) : Guidance

    sealed interface WorkspaceCommand : Command
    data class CameraState(val generation: Long, val feed: Feed) : WorkspaceCommand
    data class ChangeLight(val generation: Long, val enabled: Boolean) : WorkspaceCommand
    data object Capture : WorkspaceCommand
    data object RestartCamera : WorkspaceCommand
    data class StopOperation(val id: Long) : WorkspaceCommand
    data object SavePhoto : WorkspaceCommand
    data object RetryFailedQuestion : WorkspaceCommand
    data class ResizePanel(val fraction: Float) : WorkspaceCommand
    data object ToggleChat : WorkspaceCommand
    data object TogglePhoto : WorkspaceCommand
    data object AskThisImage : WorkspaceCommand
    data object Submit : WorkspaceCommand
    data object StopFinding : WorkspaceCommand
    data class Edit(val value: String) : WorkspaceCommand

    sealed interface Playback : Command
    data class ReadAnswer(val turn: Int, val includeQuestion: Boolean = false) : Playback
    data object Record : Playback
    data object CancelVoice : Playback
    data object FinishVoice : Playback
    data object ToggleSpeech : Playback
    data object HearInstructions : Playback
    data object SampleVoice : Playback

    sealed interface Preferences : Command
    data object ToggleAutomatic : Preferences
    data object ToggleGuides : Preferences
    data class SetTheme(val mode: ThemeMode, val systemDark: Boolean? = null) : Preferences
    data class SetSize(val step: Int) : Preferences
    data class SetSpeed(val value: Float) : Preferences
    data object ToggleContrast : Preferences
    data object ToggleHaptics : Preferences
    data object ToggleVolumeShortcuts : Preferences
    data object ToggleWifiOnly : Preferences
    data object CheckModelUpdates : Preferences
    data object ApplyModelUpdates : Preferences
}

sealed interface SystemRequest {
    data class Request(val sensor: Sensor) : SystemRequest
    data class SavePhoto(val requestId: Long, val photoId: PhotoId) : SystemRequest
    data object AppSettings : SystemRequest
    data object Exit : SystemRequest
}
