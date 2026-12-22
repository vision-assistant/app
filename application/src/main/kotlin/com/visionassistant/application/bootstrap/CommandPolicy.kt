package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt

/** Reject stale callbacks even if a different page or modal became visible after the tap. */
internal fun AssistantState.acceptsCommand(action: Action.Command): Boolean {
    val dismiss = action == Action.Back || action == Action.Dismiss
    if (prompt != null && !dismiss && action !is Action.CameraState) {
        val editing = prompt is Prompt.ConfirmTarget || prompt == Prompt.ReplaceDraft
        if (!editing || action !is Action.Edit) return false
    }
    if (!setup.ready && !dismiss && action !in startupActions) return false
    val active = session ?: return true
    if (page != Page.FEATURE && !dismiss && !action.hintControl && !action.inTaskSetting) return false
    if (active.zoomed && !dismiss && !action.hintControl &&
        action != Action.TogglePhoto && action != Action.SavePhoto
    ) return false
    return !active.lightBusy || !action.startsWork
}

internal val Action.Command.requiresAvailableSession get() = startsWork || this == Action.ToggleSpeech

internal fun AssistantState.shouldStopPlayback(action: Action.Command): Boolean {
    if (!playback.speaking && !readingGuide && playback.readerCue == null) return false
    return action.startsWork || action is Action.Edit || action == Action.TogglePhoto || action == Action.AskThisImage ||
        action is Action.CameraState && action.generation == session?.bindGeneration && action.feed == Feed.FAILED
}

private val Action.Command.startsWork get() = this == Action.Record || this == Action.Submit || this == Action.Capture

private val Action.Command.hintControl get() = this is Action.CloseHints || this is Action.PresentHint ||
    this is Action.ReplayHint || this is Action.PlayHintSignal || this is Action.StopHint ||
    this is Action.NextHint || this is Action.GuideLayout

private val startupActions = setOf(Action.RetrySetup, Action.UseMobile, Action.KeepInstalled, Action.OfferPortable)

private val Action.Command.inTaskSetting: Boolean
    get() = when (this) {
        is Action.Permission, is Action.SetSize, is Action.SetSpeed, is Action.SetTheme,
        Action.Permissions, Action.ToggleGuides, Action.ToggleAutomatic, Action.ToggleContrast, Action.ToggleHaptics,
        Action.ToggleVolumeShortcuts, Action.SampleVoice, Action.ToggleWifiOnly -> true
        else -> false
    }
