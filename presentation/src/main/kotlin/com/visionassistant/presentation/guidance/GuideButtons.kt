package com.visionassistant.presentation.guidance

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.ActionIcon
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.palette

private const val NEXT = "Hướng dẫn tiếp theo"
private const val PREVIOUS = "Hướng dẫn trước"
private const val HIDE = "Tạm ẩn hướng dẫn"
private const val SKIP = "Bỏ qua hướng dẫn"
private const val FINISH = "Kết thúc hướng dẫn"
private const val TOUCH_DP = 48

/** The main speaker and the card surface expose the same action and spoken label. */
internal class GuideVoice(guide: FirstUse.Guide, state: AssistantState) {
    val active = state.readingHint
    private val sample = guide.tip.signal != null && state.settings.access.touchExploration
    val separateSample = guide.tip.signal != null && !state.settings.access.touchExploration
    val description = when {
        active -> "Dừng đọc hướng dẫn"
        sample -> "Nghe thử âm báo"
        else -> "Nghe lại hướng dẫn này"
    }
    val label = if (active) "Dừng" else if (sample) "Nghe thử" else "Nghe lại"
    val action: Action.Guidance = if (active) Action.StopHint(guide.address) else Action.ReplayHint(guide.address)
}

@Composable
internal fun GuideExit(guide: FirstUse.Guide, send: (Action) -> Unit) {
    ActionIcon(SKIP, R.drawable.ic_close, { send(Action.CloseHints(guide.address)) },
        Modifier.testTag("guideSkip"), palette.secondary)
}

@Composable
internal fun GuideButtons(
    guide: FirstUse.Guide, state: AssistantState, send: (Action) -> Unit, tone: Color,
    width: Float, height: Int, hasCopy: Boolean, voice: GuideVoice, tuck: () -> Unit,
) {
    val scale = LocalDensity.current.fontScale
    val speaker = state.playback.readerCue?.takeIf { it.viaCoach }
    val next = { send(guide.advance()) }
    val previous = { send(guide.advance(previous = true)) }
    val close = { send(Action.CloseHints(guide.address)) }
    val advance = guide.canAdvance || guide.finishesHere
    val inlineExit = !hasCopy && !guide.finishesHere
    val icons = 1 + listOf(guide.canPrevious, inlineExit).count { it }
    // Reserve a full touch target for replay, navigation and exit before optional controls.
    val mandatory = icons + if (advance) 1 else 0
    val showTuck = width >= (mandatory + 1) * TOUCH_DP
    val controls = mandatory + if (showTuck) 1 else 0
    val spare = (width - TOUCH_DP * controls).coerceAtLeast(0f)
    val edge = minOf(12f, spare / 6)
    val labelSpace = spare - 2 * edge
    val nextText = advance && scale <= 1.35f && labelSpace >= 44f * scale
    val listenText = scale <= 1.35f && labelSpace >= (if (nextText) 119f else 68f) * scale
    val icon = if (voice.active) R.drawable.ic_stop else R.drawable.ic_audio
    val colors = palette
    Row(Modifier.fillMaxWidth().height(height.dp).padding(horizontal = edge.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.widthIn(min = TOUCH_DP.dp).height(TOUCH_DP.dp).clip(RoundedCornerShape(14.dp))
            .testTag("guideSpeak").readerPlayback(speaker).semantics {
                traversalIndex = -1f
                contentDescription = voice.description
                customActions = buildList {
                    if (!showTuck) add(CustomAccessibilityAction(HIDE) { tuck(); true })
                    if (guide.canPrevious) add(CustomAccessibilityAction(PREVIOUS) { previous(); true })
                    if (guide.canAdvance) add(CustomAccessibilityAction(NEXT) { next(); true })
                    add(CustomAccessibilityAction(if (guide.finishesHere) FINISH else SKIP) { close(); true })
                }
            }.clickable(role = Role.Button) {
                send(voice.action)
            }.padding(horizontal = if (listenText) 6.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Glyph(icon, tint = tone)
            if (listenText) Label(voice.label,
                Modifier.padding(start = 6.dp).clearAndSetSemantics { }, 15, FontWeight.Bold, tone)
        }
        Spacer(Modifier.weight(1f))
        if (showTuck) ActionIcon(HIDE, R.drawable.ic_next, tuck,
            Modifier.testTag("guideTuck").graphicsLayer { rotationZ = 90f }, colors.secondary)
        if (guide.canPrevious) ActionIcon(PREVIOUS, R.drawable.ic_back, previous, Modifier.testTag("guidePrevious"), tone)
        if (advance) {
            val (tag, name, symbol) = when {
                guide.finishesHere -> Triple("guideSkip", FINISH, R.drawable.ic_check)
                else -> Triple("guideNext", NEXT, R.drawable.ic_next)
            }
            val ink = if (colors.dark) Color.Black else Color.White
            Row(Modifier.testTag(tag).widthIn(min = TOUCH_DP.dp).height(TOUCH_DP.dp)
                .clip(RoundedCornerShape(16.dp)).background(tone)
                .semantics { contentDescription = name }
                .clickable(role = Role.Button, onClick = if (guide.finishesHere) close else next)
                .padding(horizontal = if (nextText) 13.dp else 0.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                if (nextText) {
                    val label = when {
                        guide.finishesHere -> "Xong"
                        else -> "Tiếp"
                    }
                    Label(label, Modifier.clearAndSetSemantics { }, 15, FontWeight.Bold, ink)
                    Spacer(Modifier.width(5.dp))
                }
                Glyph(symbol, tint = ink)
            }
        }
        if (inlineExit) GuideExit(guide, send)
    }
}

/** Fits in the scrollable instruction text without adding a sixth control to the footer. */
@Composable
internal fun SignalSample(tone: Color, listen: () -> Unit) {
    Row(
        Modifier.testTag("guideSample").heightIn(min = TOUCH_DP.dp).widthIn(min = TOUCH_DP.dp)
            .clip(RoundedCornerShape(14.dp)).background(tone.copy(alpha = .08f))
            .semantics { contentDescription = "Nghe riêng âm báo" }
            .clickable(role = Role.Button, onClick = listen)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Glyph(R.drawable.ic_audio, size = 20.dp, tint = tone)
        Label("Nghe bíp", Modifier.clearAndSetSemantics { }, 15, FontWeight.Bold, tone)
    }
}
