package com.visionassistant.presentation.input

import android.media.AudioManager
import android.view.KeyEvent
import android.view.ViewConfiguration
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.VolumeBinding
import com.visionassistant.application.api.VolumeButton
import com.visionassistant.application.api.permitsInput
import com.visionassistant.application.api.volumeBinding

/**
 * Per-window input boundary. Only passes commands, never raw events, to the task controller.
 * A touch double activation must not press the control that just replaced the old one.
 * No delay on a first tap. TalkBack owns its gestures, sliders and editing are continuous.
 */
class WorkspaceInput(
    private val doubleTapMs: Long = ViewConfiguration.getDoubleTapTimeout().toLong(),
    private val holdMs: () -> Long = { ViewConfiguration.getLongPressTimeout().toLong() },
    private val onHoldVolumeStep: (Int) -> Boolean = { false },
) {
    private data class Held(val key: VolumeButton, val down: Long, val device: Int, val binding: VolumeBinding)
    private var held: Held? = null
    private var adjustingVolume: VolumeButton? = null
    // Track keys even when the first one has no command, e.g. Volume Up while capturing.
    private val pressed = mutableSetOf<VolumeButton>()
    private var chord = false
    private var lastButton: VolumeButton? = null
    private var lastRelease = -1L
    private var lastSlot: Any? = null
    private var lastTap = -1L

    fun reset() {
        held = null
        adjustingVolume = null
        pressed.clear()
        chord = false
        lastButton = null
        lastSlot = null
        lastRelease = -1L
        lastTap = -1L
    }

    fun cancelPress() {
        held = null
        adjustingVolume = null
    }

    /** A single gate for clicks, IME send, accessibility actions and keys. */
    fun activate(action: Action, now: Long, dispatch: (Action) -> Unit) {
        val slot = when (action) {
            Action.Capture, Action.Submit, Action.RestartCamera, Action.StopFinding,
            Action.CancelVoice, is Action.StopOperation, Action.RetryFailedQuestion -> "shutter"
            Action.Record, Action.FinishVoice, Action.AskThisImage -> "voice"
            // A recognised long press consumes its own release. The next deliberate
            // tap must stop a lesson immediately, even inside the repeat interval.
            Action.ToggleSpeech -> "read"
            Action.HearInstructions -> action
            Action.ToggleAutomatic, Action.ToggleContrast, Action.ToggleHaptics,
            Action.ToggleVolumeShortcuts, Action.ToggleGuides, Action.ToggleChat,
            Action.TogglePhoto, Action.SavePhoto, Action.Back, Action.SampleVoice, Action.Settings,
            Action.OpenIntro, Action.RetrySetup, Action.UseMobile, Action.KeepInstalled,
            Action.OfferPortable, Action.Permissions,
            Action.ToggleWifiOnly, Action.CheckModelUpdates, Action.ApplyModelUpdates -> action
            is Action.ChangeLight -> "light"
            is Action.Permission -> action
            is Action.Open -> "open"
            is Action.OpenModeGuide -> "modeGuide"
            is Action.BrowseHome -> if (action.previous) "previous" else "next"
            is Action.NextHint -> if (action.previous) "previous" else "next"
            is Action.ReplayHint, is Action.StopHint -> "coach"
            is Action.PlayHintSignal -> action
            is Action.PromptVisible -> if (action.manual) "prompt" else null
            is Action.ReadAnswer -> action
            else -> null
        }
        if (slot != null) {
            val repeated = slot == lastSlot && now - lastTap in 0 until doubleTapMs
            lastTap = now
            lastSlot = slot
            if (repeated) return
            cancelPress()
        }
        dispatch(action)
    }

    /** True consumes the event. False delegates to the Activity superclass without synthesizing keys. */
    fun key(event: KeyEvent, eligible: Boolean, state: () -> AssistantState, dispatch: (Action) -> Unit): Boolean {
        val button = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeButton.DOWN
            KeyEvent.KEYCODE_VOLUME_UP -> VolumeButton.UP
            else -> {
                if (event.action == KeyEvent.ACTION_DOWN) cancelPress()
                return false
            }
        }
        if (!eligible || event.isCanceled || !event.hasNoModifiers()) {
            reset()
            return false
        }
        val start = held
        if (event.action == KeyEvent.ACTION_DOWN) {
            // A second distinct key before release is a system chord. Repeats are volume adjustment.
            if (pressed.any { it != button }) chord = true
            pressed += button
            if (chord || event.repeatCount != 0 || event.isLongPress) {
                val activeHold = !chord && ((start != null && start.key == button &&
                    start.down == event.downTime && start.device == event.deviceId) ||
                    adjustingVolume == button)
                cancelPress()
                if (activeHold) {
                    val direction = if (button == VolumeButton.UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    if (onHoldVolumeStep(direction)) {
                        adjustingVolume = button
                        return true
                    }
                }
                return false
            }
            val view = state()
            val binding = view.volumeBinding(button)?.takeIf { view.permitsInput(it.command) }
            held = binding?.let { Held(button, event.downTime, event.deviceId, it) }
            return held != null
        }
        val wasAdjusting = adjustingVolume == button
        cancelPress()
        pressed -= button
        if (chord) {
            if (pressed.isEmpty()) chord = false
            return false
        }
        if (event.action == KeyEvent.ACTION_UP && wasAdjusting) return true
        if (event.action != KeyEvent.ACTION_UP || start == null || start.key != button ||
            start.down != event.downTime || start.device != event.deviceId ||
            event.repeatCount != 0 || event.eventTime - event.downTime !in 0 until holdMs()) return false
        val view = state()
        if (start.binding != view.volumeBinding(button) || !view.permitsInput(start.binding.command)) return true
        val rapid = lastButton == button && event.downTime - lastRelease in 0 until doubleTapMs
        lastRelease = event.eventTime
        lastButton = button
        if (!rapid) activate(start.binding.command, event.eventTime, dispatch)
        return true
    }
}

fun preferredVolumeAdjustStream(
    manager: AudioManager,
    accessibilityActive: Boolean = false,
    sdkInt: Int = android.os.Build.VERSION.SDK_INT,
): Int = if (accessibilityActive &&
    sdkInt >= android.os.Build.VERSION_CODES.O &&
    manager.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY) > 0
) {
    AudioManager.STREAM_ACCESSIBILITY
} else {
    AudioManager.STREAM_MUSIC
}
