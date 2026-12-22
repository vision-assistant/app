package com.visionassistant.presentation.guidance

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.LocalReducedMotion
import com.visionassistant.presentation.design.cameraGlass
import com.visionassistant.presentation.design.features
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.type

private fun Modifier.tipArrow(placement: TipPlacement, color: Color) = drawBehind {
    val arrowSize = 11.dp.toPx()
    val anchorX = placement.anchorX.dp.toPx().coerceIn(2 * arrowSize, size.width - 2 * arrowSize)
    val rawAnchorY = placement.anchorY.dp.toPx() - (placement.room.dp.toPx() - size.height) / 2f
    val anchorY = rawAnchorY.coerceIn(2 * arrowSize, maxOf(2 * arrowSize, size.height - 2 * arrowSize))
    val path = Path().apply {
        when (placement.side) {
            TipSide.BOTTOM -> { moveTo(anchorX - arrowSize, 1f); lineTo(anchorX, -arrowSize); lineTo(anchorX + arrowSize, 1f) }
            TipSide.TOP -> { moveTo(anchorX - arrowSize, size.height - 1f); lineTo(anchorX, size.height + arrowSize); lineTo(anchorX + arrowSize, size.height - 1f) }
            TipSide.LEFT -> { moveTo(size.width - 1f, anchorY - arrowSize); lineTo(size.width + arrowSize, anchorY); lineTo(size.width - 1f, anchorY + arrowSize) }
            TipSide.RIGHT -> { moveTo(1f, anchorY - arrowSize); lineTo(-arrowSize, anchorY); lineTo(1f, anchorY + arrowSize) }
        }
        close()
    }
    drawPath(path, color)
}

@Composable
private fun GuideMascot(placement: TipPlacement, compact: Boolean, free: Float) {
    val pose = when {
        placement.up && placement.mirror -> R.drawable.va_point_up_left
        placement.up -> R.drawable.va_point_up
        placement.mirror -> R.drawable.va_point_down_left
        else -> R.drawable.va_point_down
    }
    val drift = if (LocalReducedMotion.current || palette.strong) null else
        rememberInfiniteTransition(label = "Trợ lý").animateFloat(0f, 1f,
            infiniteRepeatable(tween(4700, easing = LinearEasing)), label = "Nhịp chỉ dẫn")
    val width = minOf(78f, (placement.width - 28f) * if (compact) .20f else .235f, free - 7f)
    Image(painterResource(pose), null,
        Modifier.width(width.coerceAtLeast(1f).dp).aspectRatio(1.03f).graphicsLayer {
            scaleX = if (placement.mirror) -1f else 1f
            translationY = kotlin.math.sin((drift?.value ?: 0f) * 6.2831855f) * size.height * .026f
        })
}

@Composable
internal fun GuideCard(
    guide: FirstUse.Guide, state: AssistantState, send: (Action) -> Unit, placement: TipPlacement, spoken: String, tuck: () -> Unit,
) {
    val colors = palette
    val glass = cameraGlass().copy(alpha = if (colors.strong) 1f else .965f)
    val feature = features.firstOrNull { it.mode == guide.open } ?: colors.feature
    val lightError = guide.tip.target == FirstUse.Target.LAMP && state.session?.lightingAlert == LightingAlert.SWITCH
    val tone = when {
        colors.strong -> colors.text
        lightError -> colors.warning
        colors.dark -> feature.pale
        else -> feature.darkInk
    }
    val scale = LocalDensity.current.fontScale
    val compact = placement.room < 192 || placement.width < 327 || scale >= 1.35f
    val rim = if (compact) 19.dp else 24.dp
    val shape = RoundedCornerShape(rim)
    val footer = if (placement.room < 132) 48 else if (compact) 57 else 68
    val room = (placement.room - footer - 1f).coerceAtLeast(1f)
    val hasBody = placement.room > footer + 16f
    Column(Modifier.fillMaxWidth().heightIn(max = placement.room.dp).testTag("guideCard").shadow(12.dp, shape, clip = false)
        .tipArrow(placement, glass).guideFrameBorder(rim)
        .clip(shape).background(glass)
        .semantics { isTraversalGroup = true; traversalIndex = if (state.settings.access.touchExploration) .75f else -.75f }) {
        if (guide.address.route == FirstUse.Route.RECORD || state.searchPausedForReader) {
            // Never play over a live microphone or replace a TalkBack article.
            // Finish, cancel and resume stay in their normal positions.
            Text(guide.tip.body,
                Modifier.fillMaxWidth().heightIn(max = placement.room.dp)
                    .verticalScroll(rememberScrollState()).padding(12.dp),
                style = type(if (compact) 15 else 16, FontWeight.Medium, colors.text))
            return@Column
        }
        val voice = GuideVoice(guide, state)
        if (hasBody) {
            Row(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = room.dp)) {
                GuideBody(guide, placement, room, compact, tone, spoken, voice, send, tuck)
                if (!guide.finishesHere && room >= 48f) GuideExit(guide, send)
            }
        }
        GuideButtons(guide, state, send, tone, placement.width, footer, hasBody, voice, tuck)
    }
}

@Composable
private fun RowScope.GuideBody(
    guide: FirstUse.Guide, placement: TipPlacement, room: Float, compact: Boolean, tone: Color,
    spoken: String, voice: GuideVoice, send: (Action) -> Unit, tuck: () -> Unit,
) {
    val scale = LocalDensity.current.fontScale
    // Give the instructions the full width when a mascot would leave less than
    // roughly 12 em of readable copy. Do not shrink text to fit the illustration.
    val exitWidth = if (guide.finishesHere) 0f else 48f
    val mascot = room >= 90f && placement.width >= 233f &&
        (placement.width - exitWidth - 32f) * .72f >= 12f * (if (compact) 15f else 16f) * scale
    val margin = if (compact || !mascot) 12.dp else 18.dp
    val edge = if (room < 75f) 3 else if (compact) 9 else 15
    val tip = guide.tip
    val label = buildAnnotatedString {
        append(tip.body)
        val start = tip.body.indexOf(tip.emphasis)
        if (start >= 0 && tip.emphasis.isNotBlank()) {
            addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, start + tip.emphasis.length)
        }
    }
    Row(Modifier.weight(1f).heightIn(min = 48.dp).testTag("guideBody")
        .clickable(role = Role.Button, onClickLabel = voice.description) { send(voice.action) }
        .clearAndSetSemantics {
            contentDescription = spoken
            customActions = listOf(CustomAccessibilityAction("Tạm ẩn hướng dẫn") { tuck(); true })
        }
        .padding(start = if (placement.mirror) margin else 11.dp, end = if (guide.finishesHere) margin else 0.dp,
            top = (edge + 2).dp, bottom = (edge - 2).dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (mascot && !placement.mirror) GuideMascot(placement, compact, room - 2 * edge)
        val showHeading = room >= 18f + 3f * 16f * 1.38f * scale || label.isEmpty()
        GuideCopy(guide, label, compact, tone, showHeading, Modifier.weight(1f)) {
            if (voice.separateSample) SignalSample(tone) { send(Action.PlayHintSignal(guide.address)) }
        }
        if (mascot && placement.mirror) GuideMascot(placement, compact, room - 2 * edge)
    }
}

/** Never show a chopped sentence on a small viewport. Voice and semantics keep the full cue. */
@Composable
private fun GuideCopy(
    guide: FirstUse.Guide, label: AnnotatedString, compact: Boolean, tone: Color, showHeading: Boolean, modifier: Modifier,
    sample: @Composable () -> Unit,
) {
    val colors = palette
    val heading = type(if (compact) 16 else 18, FontWeight.Bold, tone)
    val detail = type(if (compact) 15 else 16, FontWeight.Medium, colors.text)
    val scroll = rememberScrollState()
    LaunchedEffect(guide.address) { scroll.scrollTo(0) }
    // On a short card without a title, keep complete text rows above the
    // controls. A half line behind the buttons looks like lost instructions.
    val viewport = if (showHeading) modifier else modifier.layout { measurable, constraints ->
        val line = detail.lineHeight.roundToPx().coerceAtLeast(1)
        val rows = constraints.maxHeight / line
        val height = if (rows < 1) constraints.maxHeight else maxOf(constraints.minHeight, rows * line)
        val copy = measurable.measure(constraints.copy(maxHeight = height))
        layout(copy.width, copy.height) { copy.placeRelative(0, 0) }
    }
    Column(viewport.drawWithContent {
        drawContent()
        val travel = scroll.maxValue
        if (travel > 0 && travel < Int.MAX_VALUE) {
            val thumb = maxOf(12.dp.toPx(), size.height * size.height / (travel + size.height))
            val top = (size.height - thumb) * scroll.value / travel
            drawRoundRect(tone, androidx.compose.ui.geometry.Offset(size.width + 3.dp.toPx(), top),
                androidx.compose.ui.geometry.Size(3.dp.toPx(), thumb), androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()))
        }
    }.verticalScroll(scroll).testTag("guideCopy")) {
        if (showHeading) Text(guide.tip.heading, style = heading)
        if (label.isNotEmpty()) {
            if (showHeading) Spacer(Modifier.height(4.dp))
            Text(label, style = detail)
        }
        sample()
    }
}
