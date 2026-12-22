package com.visionassistant.presentation.guidance

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.CameraReadOrder
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.palette

/** Only the original control receives taps and accessibility actions. */
internal class FocusedControl(
    val tip: FirstUse.Guide,
    tuckedState: MutableState<Boolean>,
    val send: (Action) -> Unit,
) {
    var target by mutableStateOf<Rect?>(null)
    var corner by mutableStateOf(16.dp)
    var field by mutableStateOf<Rect?>(null)
    var header by mutableStateOf<Rect?>(null)
    var dock by mutableStateOf<Rect?>(null)
    var lamp by mutableStateOf<Rect?>(null)
    var photo by mutableStateOf<Rect?>(null)
    var panel by mutableStateOf<Rect?>(null)
    var fold by mutableStateOf<Rect?>(null)
    var tucked by tuckedState
    var bringBack by mutableIntStateOf(0)

    fun tuck() {
        tucked = true
        send(Action.StopHint(tip.address))
    }
}

internal val LocalCurrentTip = staticCompositionLocalOf<FocusedControl?> { null }

internal enum class GuideRow { HEADER, DOCK, PHOTO, PANEL, FOLD, LAMP }

/** Secondary controls retain their physical position. Only the floating guide can move. */
@Composable
internal fun Modifier.guideRow(row: GuideRow): Modifier {
    val host = LocalCurrentTip.current ?: return this
    fun update(bounds: Rect?) {
        when (row) {
            GuideRow.HEADER -> host.header = bounds
            GuideRow.DOCK -> host.dock = bounds
            GuideRow.PHOTO -> host.photo = bounds
            GuideRow.LAMP -> host.lamp = bounds
            GuideRow.PANEL -> host.panel = bounds
            GuideRow.FOLD -> host.fold = bounds
        }
    }
    DisposableEffect(host, row) { onDispose { update(null) } }
    return onGloballyPositioned { update(it.boundsInRoot()) }
}

// Keep names and traversal order for exploration, but never focus or activate a
// different action. Consume only the press, so lists can still scroll under the guide.
private fun Modifier.lockedDuringGuide() = focusProperties { canFocus = false }
    .semantics { disabled() }
    .pointerInput(Unit) {
        awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).consume() }
    }

@Composable
internal fun Modifier.hintAnchor(slot: Target?, mode: FeatureMode? = null, corner: Dp = 16.dp): Modifier {
    val host = LocalCurrentTip.current ?: return this
    val primary = host.tip.tip.target
    if (slot == Target.FIELD && (primary == Target.TALK || primary == Target.SUBMIT || primary == Target.RETRY)) {
        val field = onGloballyPositioned { host.field = it.boundsInRoot() }
        return if (primary == Target.TALK) field.lockedDuringGuide() else field
    }
    // Real secondary actions share the same policy as keys and TalkBack.
    if (slot != null && slot != primary && host.tip.allows(slot)) return this
    if (slot != primary || mode != null && host.tip.open != mode) {
        // The panel contains separate targets (send, reply, resize, fold). The
        // speech slider inherits the active SPEED group.
        if (slot == Target.TITLE || slot == Target.BRAND || slot == Target.PANEL || slot == null && primary == Target.SPEED) return this
        if (slot == Target.CAPTURE && (host.tip.address.route == FirstUse.Route.FIRSTSHOT || host.tip.address.route == FirstUse.Route.CAMERA)) return this
        return lockedDuringGuide()
    }
    val requester = remember { BringIntoViewRequester() }
    if (slot == Target.OPEN || slot == Target.TURN || slot == Target.RETRY || slot == Target.SETTINGS ||
        host.tip.address.route == FirstUse.Route.SETTINGS || host.tip.address.route == FirstUse.Route.PERMISSIONS) {
        LaunchedEffect(host.tip.address, host.bringBack) { requester.bringIntoView() }
    }
    // Expose tutorial playback on the real control. TalkBack users should never have
    // to cross the entire screen to find the floating card. Existing slider, panel
    // and text-field editing actions must remain untouched.
    val shortcut = !(host.tip.address.route == FirstUse.Route.SEARCH && slot == Target.READ) &&
        slot in setOf(Target.OPEN, Target.SETTINGS, Target.CAPTURE, Target.READ,
        Target.TALK, Target.STOPFIND, Target.TRANSFER, Target.SUBMIT, Target.RETAKE,
        Target.RESTART, Target.LAMP, Target.AUTOMATIC, Target.BACK, Target.FOLD, Target.PHOTO, Target.SAVE,
        Target.PHOTO_ZOOM, Target.PHOTO_RESET, Target.HELP,
        Target.GUIDES, Target.REPLAY, Target.CONTRAST, Target.VIBRATE, Target.SHORTCUTS,
        Target.THEME, Target.PERMISSIONS, Target.WIFIONLY, Target.MODELUPDATE, Target.CAMERAACCESS, Target.MICACCESS)
    val step = host.tip
    val action = if (step.overview != null && slot == Target.OPEN) Modifier.lockedDuringGuide()
    else if (shortcut && !host.tucked) Modifier.semantics {
        if (slot == Target.OPEN || slot == Target.SETTINGS) traversalIndex = -.5f
        if (slot == Target.LAMP) traversalIndex = CameraReadOrder.GuidedSwitch
        customActions = buildList {
            val replayLabel = if (step.tip.signal != null) "Nghe thử âm báo" else "Nghe lại hướng dẫn này"
            add(CustomAccessibilityAction(replayLabel) {
                host.send(Action.ReplayHint(step.address)); true
            })
            if (step.canPrevious) add(CustomAccessibilityAction("Hướng dẫn trước") {
                host.send(step.advance(previous = true)); true
            })
            if (step.canAdvance) add(CustomAccessibilityAction("Hướng dẫn tiếp theo") {
                host.send(step.advance()); true
            })
            add(CustomAccessibilityAction("Tạm ẩn hướng dẫn") {
                host.tuck()
                true
            })
            add(CustomAccessibilityAction(if (step.finishesHere) "Kết thúc hướng dẫn" else "Bỏ qua hướng dẫn") {
                host.send(Action.CloseHints(step.address)); true
            })
        }
    } else Modifier
    return this.then(action).bringIntoViewRequester(requester)
        .onGloballyPositioned { host.target = it.boundsInRoot(); host.corner = corner }
        .then(if (slot == Target.LAMP) Modifier else Modifier.testTag("guideTarget"))
}

@Composable
internal fun GuideBookmark() {
    val host = LocalCurrentTip.current ?: return
    if (!host.tucked) return
    val colors = palette
    Square("Hiện lại hướng dẫn", R.drawable.ic_book, {
        host.tucked = false
        host.bringBack++
    }, Modifier.testTag("guideResume"), 48.dp, colors.accent, colors.tint)
}

@Composable
internal fun ReportGuideLayout(state: AssistantState, session: Workspace, layout: FirstUse.Layout, send: (Action) -> Unit) {
    // A hidden guide temporarily gives its space back. That must not remove a
    // resize step, change the current address and immediately reopen the guide.
    if (state.currentGuide != null && state.prompt == null && LocalCurrentTip.current?.tucked != true &&
        state.walk.layout != layout) {
        LaunchedEffect(session.mode, session.bindGeneration, layout) {
            send(Action.GuideLayout(session.mode, session.bindGeneration, layout))
        }
    }
}
