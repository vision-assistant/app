package com.visionassistant.presentation.workspace.result

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.hintAnchor
import kotlin.math.roundToInt

/**
 * A fixed 48 dp row and 20 dp for the focus rim and pointer. Never change the
 * camera bounds. Keep at least 96 dp for a result, or 128 dp when editing.
 * On shorter surfaces the independent placement calculation picks another region.
 */
internal fun guidedPanelLimit(available: Dp, photo: Boolean, landscape: Boolean, visible: Boolean, editor: Boolean): Dp {
    val strip = 48.dp + 20.dp
    val minimumContent = if (editor) 128.dp else 96.dp
    if (!visible || !photo || landscape) return available
    // When only part of the strip fits, let the card extend into locked space.
    // An all-or-nothing reservation hides the entire instruction at large fonts.
    return (available - strip).coerceAtLeast(minOf(available, minimumContent))
}

/** Endpoints reserve room for typing and the image action. Collapsing does not modify this fraction. */
internal class PanelHeight(min: Dp, val max: Dp, initial: Dp, fraction: Float?, minTravel: Dp = 48.dp) {
    private val low = min.coerceAtMost(max)
    val travel = max - low
    val enabled = travel >= minTravel
    val value = (fraction ?: if (enabled) (initial - low) / travel else 0f).coerceIn(0f, 1f)
    val current = if (enabled) low + travel * value else max
}

@Composable
internal fun DragHandle(state: AssistantState, range: PanelHeight, send: (Action) -> Unit, modifier: Modifier = Modifier) {
    if (!range.enabled) return
    val view = LocalView.current
    val colors = palette
    val distance = with(LocalDensity.current) { range.travel.toPx() }
    val position by rememberUpdatedState(range.value)
    val callback by rememberUpdatedState(send)
    val feedback by rememberUpdatedState(state.settings.preferences.hapticFeedback && !state.settings.access.touchExploration)
    val step = .25f
    fun tick() {
        if (feedback) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
    fun adjust(fraction: Float): Boolean {
        if (!fraction.isFinite()) return false
        val bounded = fraction.coerceIn(0f, 1f)
        if (position == bounded) return false
        callback(Action.ResizePanel(bounded))
        tick()
        return true
    }
    Box(modifier.sizeIn(minWidth = 58.dp, minHeight = 48.dp).testTag("resize-panel").hintAnchor(com.visionassistant.application.api.FirstUse.Target.RESIZE)
        .semantics {
            contentDescription = "Chiều cao nội dung"
            stateDescription = "${(range.value * 100).roundToInt()} phần trăm"
            progressBarRangeInfo = ProgressBarRangeInfo(range.value, 0f..1f)
            setProgress { adjust(it) }
            customActions = listOf(
                CustomAccessibilityAction("Tăng chiều cao") { adjust(position + step) },
                CustomAccessibilityAction("Giảm chiều cao") { adjust(position - step) },
            )
        }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionUp, Key.DirectionRight -> adjust(position + step)
                Key.DirectionDown, Key.DirectionLeft -> adjust(position - step)
                Key.MoveHome -> adjust(0f)
                Key.MoveEnd -> adjust(1f)
                else -> false
            }
        }
        .pointerInput(distance) {
            var current = 0f
            var original = 0f
            detectVerticalDragGestures(
                onDragStart = { original = position; current = position },
                onDragEnd = { if (current != original) tick() },
            ) { change, delta ->
                change.consume()
                current = (current - delta / distance).coerceIn(0f, 1f)
                callback(Action.ResizePanel(current))
            }
        }
        .clickable(onClickLabel = "Chuyển mức chiều cao") { adjust(if (position >= .999f) 0f else position + step) },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(38.dp, 5.dp).background(colors.secondary, RoundedCornerShape(4.dp)))
    }
}
