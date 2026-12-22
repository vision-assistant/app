package com.visionassistant.presentation.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.hintAnchor
import kotlin.math.roundToInt

private val railInset = 16.dp

/** One accessibility node. Dragging updates only the thumb and label until the finger lifts. */
@Composable
internal fun SettingSteps(
    title: String, icon: Int, index: Int, count: Int, target: Target?,
    label: (Int) -> String, spokenValue: String, change: (Int) -> Unit,
) {
    val last = count - 1
    val guideTarget = LocalCurrentTip.current?.tip?.tip?.target
    val adjustable = guideTarget == null || guideTarget == (target ?: Target.SPEED)
    var dragging by remember(count, adjustable) { mutableStateOf<Int?>(null) }
    val displayed = dragging ?: index
    val select by rememberUpdatedState<(Int) -> Boolean> { value ->
        val bounded = value.coerceIn(0, last)
        if (!adjustable || index == bounded) false else {
            change(bounded)
            true
        }
    }
    Column(Modifier.fillMaxWidth().hintAnchor(target).semantics(mergeDescendants = true) {
        if (!adjustable) disabled()
        stateDescription = spokenValue
        progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..last.toFloat(), count - 2)
        setProgress { it.isFinite() && select(it.roundToInt()) }
    }.onKeyEvent {
        if (it.type != KeyEventType.KeyDown) false
        else when (it.key) {
            Key.DirectionLeft, Key.DirectionDown -> select(index - 1)
            Key.DirectionRight, Key.DirectionUp -> select(index + 1)
            else -> false
        }
    }.focusable(enabled = adjustable).padding(horizontal = 14.dp).padding(top = 14.dp, bottom = 4.dp)) {
        StepCaption(title, icon, label(displayed))
        val input = if (!adjustable) Modifier else Modifier
            .pointerInput(last) {
                val inset = railInset.toPx()
                detectTapGestures { select(stepAt(it.x, size.width, inset, last)) }
            }
            .pointerInput(last) {
                val inset = railInset.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { dragging = stepAt(it.x, size.width, inset, last) },
                    onHorizontalDrag = { drag, _ ->
                        dragging = stepAt(drag.position.x, size.width, inset, last)
                        drag.consume()
                    },
                    onDragCancel = { dragging = null },
                    onDragEnd = {
                        val destination = dragging
                        dragging = null
                        if (destination != null) select(destination)
                    },
                )
            }
        StepRail(input, displayed, last)
    }
}

private fun stepAt(x: Float, width: Int, inset: Float, last: Int): Int {
    val fraction = ((x - inset) / (width - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)
    return (fraction * last).roundToInt()
}

@Composable
private fun StepCaption(title: String, icon: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        BadgeIcon(icon)
        if (largeText) {
            Column(Modifier.weight(1f)) {
                Label(title, size = 17, weight = FontWeight.SemiBold)
                Label(label, Modifier.clearAndSetSemantics { }, 16, FontWeight.Bold, palette.logo)
            }
        } else {
            Label(title, Modifier.weight(1f), size = 17, weight = FontWeight.SemiBold)
            Label(label, Modifier.clearAndSetSemantics { }, 16, FontWeight.Bold, palette.logo)
        }
    }
}

@Composable
private fun StepRail(input: Modifier, index: Int, last: Int) {
    val colors = palette
    Canvas(Modifier.fillMaxWidth().height(49.dp).then(input)) {
        val radius = railInset.toPx()
        fun point(i: Int) = Offset(radius + (size.width - 2 * radius) * i / last, center.y)
        drawLine(colors.secondary, point(0), point(last), 4.dp.toPx(), StrokeCap.Round)
        drawLine(colors.accent, point(0), point(index), 4.dp.toPx(), StrokeCap.Round)
        for (i in 0..last) {
            val selected = i == index
            val r = if (selected) 12.dp.toPx() else 5.dp.toPx()
            drawCircle(colors.panel, r, point(i))
            drawCircle(if (i <= index) colors.accent else colors.secondary, r, point(i), style = Stroke(2.dp.toPx()))
            if (selected) drawCircle(colors.accent, 6.dp.toPx(), point(i))
        }
    }
}
