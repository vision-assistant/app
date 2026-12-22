package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Target

/**
 * Input at the screen boundary. A physical key, a TalkBack action and a tap have
 * the same permissions. A guide can be tucked without unlocking the rest of a screen.
 * Dialogs, permission requests, recovery and in-flight work have their own controls.
 */
fun AssistantState.permitsInput(action: Action): Boolean {
    if (prompt != null) return action is Action.Confirm || action is Action.DismissPrompt ||
        action is Action.PromptVisible || action == Action.Dismiss || action == Action.Back ||
        action is Action.CameraState
    if (action == Action.HearInstructions) {
        val active = session ?: return false
        if (!foreground || page != Page.FEATURE || recording || active.zoomed || searchPausedForReader ||
            (active.busy && !active.following)) return false
    }
    val guide = currentGuide ?: return true
    val target = guide.tip.target
    return when (action) {
        is Action.CameraState, is Action.GuideLayout, is Action.GuideVisible,
        is Action.StopOperation, Action.StopFinding, Action.CancelVoice, Action.FinishVoice -> true
        is Action.OpenModeGuide -> false
        is Action.BrowseHome -> guide.overview != null && guide.address == action.address && (!action.previous || guide.canPrevious)
        is Action.NextHint -> guide.overview == null && action.address == guide.address &&
            (if (action.previous) guide.canPrevious else guide.canNext)
        is Action.CloseHints -> action.address == guide.address
        is Action.PresentHint -> action.address == guide.address
        is Action.StopHint -> action.address == guide.address
        is Action.ReplayHint -> !recording && !searchPausedForReader && action.address == guide.address
        is Action.PlayHintSignal -> action.address == guide.address && guide.tip.signal != null &&
            settings.preferences.hapticFeedback && !recording && session?.busy != true
        is Action.Open -> guide.overview == null && target == Target.OPEN && action.mode == guide.open
        Action.Settings -> target == Target.SETTINGS
        Action.Back -> guide.allows(Target.BACK)
        Action.Capture -> target == Target.CAPTURE || target == Target.RETAKE ||
            (session?.feed != Feed.FAILED && (guide.address.route == FirstUse.Route.FIRSTSHOT || guide.address.route == FirstUse.Route.CAMERA))
        Action.RestartCamera -> target == Target.RESTART
        is Action.ChangeLight -> guide.allows(Target.LAMP)
        Action.Record -> target == Target.TALK
        // The user must be able to correct the draft without losing IME focus.
        is Action.Edit -> guide.allows(Target.FIELD)
        Action.Submit -> guide.allows(Target.SUBMIT) && (target != Target.RETRY || session?.hasDraft == true)
        Action.RetryFailedQuestion -> target == Target.RETRY
        Action.AskThisImage -> target == Target.TRANSFER
        Action.TogglePhoto -> target == Target.PHOTO || guide.address.route == FirstUse.Route.ZOOM
        Action.SavePhoto -> guide.allows(Target.SAVE)
        is Action.ResizePanel -> target == Target.RESIZE
        Action.ToggleChat -> target == Target.FOLD
        Action.ToggleSpeech -> guide.allows(Target.READ)
        Action.HearInstructions -> guide.allows(Target.READ)
        is Action.ReadAnswer -> target == Target.TURN &&
            action.turn == session?.conversation?.transcript?.lastOrNull()?.turnIndex
        Action.ToggleAutomatic -> target == Target.AUTOMATIC
        Action.ToggleGuides -> target == Target.GUIDES
        Action.OpenIntro -> target == Target.REPLAY
        is Action.SetSpeed, Action.SampleVoice -> target == Target.SPEED
        Action.ToggleHaptics -> target == Target.VIBRATE
        Action.ToggleVolumeShortcuts -> target == Target.SHORTCUTS
        is Action.SetSize -> target == Target.SIZE
        Action.ToggleContrast -> target == Target.CONTRAST
        is Action.SetTheme -> target == Target.THEME
        Action.Permissions -> target == Target.PERMISSIONS
        is Action.Permission -> target == if (action.sensor == Sensor.CAMERA) Target.CAMERAACCESS else Target.MICACCESS
        Action.ToggleWifiOnly -> target == Target.WIFIONLY
        Action.CheckModelUpdates, Action.ApplyModelUpdates -> target == Target.MODELUPDATE
        Action.UseMobile, Action.OfferPortable, Action.KeepInstalled, Action.RetrySetup,
        Action.Dismiss, is Action.Confirm, is Action.DismissPrompt, is Action.PromptVisible -> false
    }
}

/** Back on the device always offers a deliberate way out, even when focus is on another target. */
fun AssistantState.guideBack(): Action = currentGuide
    ?.takeIf { prompt == null && !it.allows(Target.BACK) }
    ?.let { Action.CloseHints(it.address) } ?: Action.Back
