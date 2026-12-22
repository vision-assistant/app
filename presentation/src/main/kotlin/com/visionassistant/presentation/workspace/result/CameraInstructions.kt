package com.visionassistant.presentation.workspace.result

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.Workspace
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.textLineHeight
import com.visionassistant.presentation.design.type

@Composable
internal fun Guide(
    session: Workspace, compact: Boolean, settings: SettingsState, spacing: Dp, modifier: Modifier,
) {
    val mic = settings.access.mic
    val tones = settings.preferences.hapticFeedback
    val steps = remember(session.mode, session.chatVisible, mic, tones) { Instructions.guide(session, mic, tones) }
    val badgeScale = LocalDensity.current.fontScale.coerceIn(1f, 1.45f)
    val badge = (if (compact) 24.dp else 27.dp) * badgeScale
    val indent = if (compact) 8.dp else 11.dp
    val size = if (compact) 16 else 17
    val line = textLineHeight(size)
    val style = type(size, FontWeight.Medium, palette.text)
    val accent = if (palette.dark || palette.strong) palette.accent else lerp(palette.accent, Color.Black, .17f)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val top = with(density) { ((line.toDp() - badge) / 2).coerceAtLeast(0.dp) }
        val textWidth = with(density) { (constraints.maxWidth - badge.roundToPx() - indent.roundToPx()).coerceAtLeast(1) }
        val labels = remember(steps, accent) { steps.map { stepLabel(it.line, accent) } }
        val required = remember(labels, textWidth, style, density, measurer, badge, top, spacing) {
            val numberHeight = with(density) { top.roundToPx() + badge.roundToPx() }
            val gap = with(density) { spacing.roundToPx() }
            val bounds = Constraints(maxWidth = textWidth)
            labels.sumOf { maxOf(numberHeight, measurer.measure(it, style, constraints = bounds).size.height) } +
                gap * (labels.size - 1)
        }
        if (required > constraints.maxHeight && maxHeight >= 48.dp) {
            StepPager(steps, size, accent)
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).semantics { isTraversalGroup = true },
                verticalArrangement = Arrangement.spacedBy(spacing)) {
                labels.forEachIndexed { index, label ->
                    Row(Modifier.fillMaxWidth().clearAndSetSemantics {
                        contentDescription = steps[index].numbered(index)
                    }, verticalAlignment = Alignment.Top) {
                        Box(Modifier.padding(top = top).size(badge).clip(RoundedCornerShape(50))
                            .background(if (palette.strong) palette.filled else palette.wash),
                            contentAlignment = Alignment.Center) {
                            Label("${index + 1}", size = if (compact) 14 else 15, weight = FontWeight.Bold,
                                color = if (palette.strong) palette.onFilled else palette.accent, align = TextAlign.Center)
                        }
                        Spacer(Modifier.width(indent))
                        Text(label, style = style)
                    }
                }
            }
        }
    }
}

/** A compact hint changes only the displayed step. The speaker still reads all instructions. */
@Composable
private fun StepPager(steps: List<Instructions.Step>, size: Int, accent: Color) {
    var index by remember(steps) { mutableIntStateOf(0) }
    val next = if (index == steps.lastIndex) 0 else index + 1
    val step = steps[index]
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(role = Role.Button, onClickLabel = if (next == 0) "Trở về bước đầu" else "Xem bước tiếp theo") {
            index = next
        }.semantics { contentDescription = step.numbered(index) },
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Label("${index + 1}", Modifier.clearAndSetSemantics {}, size - 2, FontWeight.Bold, accent)
        key(index) {
            Text(stepLabel(step.shortLine, accent),
                Modifier.weight(1f).clearAndSetSemantics {}.verticalScroll(rememberScrollState()),
                style = type(size, FontWeight.Medium, palette.text, TextAlign.Center))
        }
        Glyph(R.drawable.ic_next, tint = accent, size = 20.dp)
    }
}

private fun stepLabel(value: String, color: Color) = buildAnnotatedString {
    append(value)
    for (name in listOf("Chụp", "Nói", "Tìm", "Gửi")) {
        val index = value.indexOf(name)
        if (index >= 0) addStyle(SpanStyle(color, fontWeight = FontWeight.Bold), index, index + name.length)
    }
}

@Composable
internal fun DirectionIcon(session: Workspace) {
    val zone = session.search.guidance?.zone ?: return
    val colors = palette
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(13.dp)).background(colors.filled),
        contentAlignment = Alignment.Center) {
        if (zone == SpatialZone.CENTER) Glyph(R.drawable.ic_focus, tint = colors.onFilled, size = 27.dp)
        else Glyph(R.drawable.ic_arr, tint = colors.onFilled, size = 28.dp,
            modifier = Modifier.rotate(if (zone == SpatialZone.LEFT) 180f else 0f))
    }
}
