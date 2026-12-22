package com.visionassistant.presentation.workspace.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.permitsInput
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.DualTitle
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.ActionIcon
import com.visionassistant.presentation.design.features
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.design.titleStyle
import com.visionassistant.presentation.guidance.GuideBookmark
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor

internal data class FeatureHeading(
    val size: Int, val sideInset: Dp, val titleTop: Dp, val titleHeight: Dp, val toolbar: Dp,
) {
    val height get() = titleTop + titleHeight
}

/** Keep one geometry across all modes, even while the help button is unavailable. */
@Composable
internal fun rememberFeatureHeading(width: Dp, padding: Dp, minimum: Dp): FeatureHeading {
    val density = LocalDensity.current
    val measure = rememberTextMeasurer()
    val color = palette.text
    return remember(measure, density, width, padding, minimum, color) {
        val largest = when {
            width < 340.dp -> 19
            width < 369.dp -> 20
            else -> 22
        }
        val smallest = when {
            width < 340.dp -> 15
            width < 350.dp -> 16
            else -> 18
        }
        // Reserve both 48 dp controls on each side, plus one dp of clearance.
        val margin = 97.dp
        val full = with(density) { width.roundToPx() - padding.roundToPx() * 2 }.coerceAtLeast(1)
        val room = full - with(density) { margin.roundToPx() * 2 }
        val inline = (largest downTo smallest).firstOrNull { candidate ->
            features.all { measure.measure(it.name, titleStyle(candidate, color), softWrap = false).size.width <= room }
        }
        val size = inline ?: 20
        val bounds = Constraints(maxWidth = if (inline == null) full else room)
        val pixels = features.maxOf { measure.measure(it.name, titleStyle(size, color), constraints = bounds).size.height }
        val label = with(density) { pixels.toDp() }
        if (inline == null) FeatureHeading(size, 0.dp, 48.dp, maxOf(48.dp, label + 6.dp), 48.dp)
        else {
            val height = maxOf(minimum, label + 8.dp)
            FeatureHeading(size, margin, 0.dp, height, height)
        }
    }
}

@Composable
internal fun FeatureHeader(
    state: AssistantState, dock: DockControls, layout: FeatureHeading, send: (Action) -> Unit, help: Action.OpenModeGuide?,
) {
    val colors = palette
    val shortcuts = headingActions(state, dock, send)
    val guide = LocalCurrentTip.current
    val tucked = guide?.tucked == true
    Box(Modifier.fillMaxWidth().guideRow(GuideRow.HEADER)) {
        Row(Modifier.fillMaxWidth().heightIn(min = layout.toolbar), verticalAlignment = Alignment.CenterVertically) {
            ActionIcon("Quay lại", R.drawable.ic_back, { send(Action.Back) },
                Modifier.hintAnchor(FirstUse.Target.BACK.takeUnless { dock.center.action == Action.Back }))
            Spacer(Modifier.weight(1f))
            when {
                tucked -> GuideBookmark()
                help != null -> ModeGuideButton(help, send)
                guide?.tip?.tip?.target == FirstUse.Target.HELP -> ModeGuideButton(guide.tip.advance(), send)
            }
            AutomaticRead(state, send)
        }
        Box(Modifier.padding(top = layout.titleTop).padding(horizontal = layout.sideInset)
            .fillMaxWidth().heightIn(min = layout.titleHeight)
            .hintAnchor(FirstUse.Target.TITLE),
            contentAlignment = Alignment.Center) {
            DualTitle(colors.feature.item.verb, colors.feature.item.subject, layout.size,
                Modifier.semantics {
                    heading()
                    traversalIndex = DockReadOrder.Title
                    customActions = shortcuts
                })
        }
    }
}

@Composable
private fun AutomaticRead(state: AssistantState, send: (Action) -> Unit) {
    val colors = palette
    val on = state.settings.preferences.autoReadResult
    val settings = state.canOpenPreferences && state.permitsInput(Action.Settings)
    Box(Modifier.size(48.dp).hintAnchor(FirstUse.Target.AUTOMATIC)
        .clip(RoundedCornerShape(16.dp))
        .then(if (colors.strong) Modifier.panel(16.dp, colors.panel, colors.text) else Modifier)
        .combinedClickable(enabled = state.permitsInput(Action.ToggleAutomatic), role = Role.Switch,
            hapticFeedbackEnabled = state.settings.preferences.hapticFeedback && !state.settings.access.touchExploration,
            onLongClickLabel = if (settings) "Mở Cài đặt" else null,
            onLongClick = if (settings) ({ send(Action.Settings) }) else null,
            onClick = { send(Action.ToggleAutomatic) })
        .semantics {
            contentDescription = "Tự đọc kết quả"
            toggleableState = androidx.compose.ui.state.ToggleableState(on)
        }, contentAlignment = Alignment.Center) {
        val fill = if (on) colors.wash else Color.Transparent
        Box(Modifier.size(42.dp).background(fill, RoundedCornerShape(15.dp)), contentAlignment = Alignment.Center) {
            Glyph(if (on) R.drawable.ic_audio else R.drawable.ic_mute,
                tint = if (on) colors.accent else colors.secondary, size = 24.dp)
        }
    }
}
