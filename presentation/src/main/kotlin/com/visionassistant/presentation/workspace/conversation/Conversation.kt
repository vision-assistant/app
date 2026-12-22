package com.visionassistant.presentation.workspace.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.cameraCard
import com.visionassistant.presentation.design.cameraCardRadius
import com.visionassistant.presentation.design.ink
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.ReportGuideLayout
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor
import com.visionassistant.presentation.input.QueryField
import com.visionassistant.presentation.workspace.photo.CapturedPixels
import com.visionassistant.presentation.workspace.photo.PhotoButton
import com.visionassistant.presentation.workspace.photo.PhotoState
import com.visionassistant.presentation.workspace.preview.ViewfinderPlan
import com.visionassistant.presentation.workspace.result.DragHandle
import com.visionassistant.presentation.workspace.result.Guide
import com.visionassistant.presentation.workspace.result.PanelHeight
import com.visionassistant.presentation.workspace.result.guidedPanelLimit

@Composable
internal fun Conversation(
    state: AssistantState, session: Workspace, plan: ViewfinderPlan, keyboard: Boolean, send: (Action) -> Unit, photo: PhotoState?,
) {
    val colors = palette
    val inset = plan.glassInset.dp
    val hasHistory = session.conversation.transcript.isNotEmpty() || session.conversation.pending != null ||
        session.conversation.failedQuestion != null
    val compact = plan.compact || keyboard
    BoxWithConstraints(Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp))
        .background(Color(0xFF12253D)).testTag("captured-image")) {
        CapturedPixels(photo, plan)
        val landscape = plan.glassWidth < 1f
        // The picture owns its space throughout a request, even while its control is disabled.
        val roomForPhoto = !keyboard && (landscape || maxHeight >= 258.dp)
        val canView = roomForPhoto && !session.busy && !state.recording
        if (canView) PhotoButton(landscape, inset, compact, send)
        val reserved = if (roomForPhoto && !landscape) 56.dp else 0.dp
        val available = (maxHeight - inset * 2 - reserved).coerceAtLeast(0.dp)
        val tight = keyboard || available < 153.dp
        // Leave the cue its own strip above the transcript. The drag handle and the
        // displayed percentage must describe exactly the available space, even at 200%.
        val guided = LocalCurrentTip.current?.tucked == false && !keyboard
        val explainPanel = guided && !roomForPhoto && state.currentGuide?.tip?.target == FirstUse.Target.PANEL
        // On the shortest portrait screens the transcript fills the camera. Put
        // its lesson below it, over the locked dock. Leave the title, fold button,
        // one answer with its speaker and the editor within reach.
        val compactHistory = 48.dp + 48.dp + 56.dp + 11.dp
        val ceiling = if (explainPanel) minOf(available, compactHistory)
            else guidedPanelLimit(available, roomForPhoto, landscape, guided, editor = true)
        val density = LocalDensity.current
        val minimum = maxOf(222.dp, 152.dp + 48.dp * density.fontScale)
        val range = PanelHeight(minimum, ceiling, plan.chatHeight.dp, session.panelPosition, minTravel = 2.dp)
        var measured by remember(session.photoId, plan, density) { mutableIntStateOf(0) }
        val edge = when {
            landscape -> Alignment.BottomStart
            explainPanel -> Alignment.TopCenter
            else -> Alignment.BottomCenter
        }
        val retry = session.conversation.failedQuestion != null && !session.busy && !state.recording
        // On narrow screens the recovery message belongs to the scrollable transcript.
        // Keep the next draft visible and allow access to every earlier answer.
        val expanded = hasHistory && !session.collapsed && !tight
        // Until the first drag the history wraps its contents. Its size is only an upper
        // bound. Report the visible height to the handle so the first drag cannot jump.
        val resized = expanded && range.enabled && session.panelPosition != null
        val sizing = when {
            resized -> Modifier.height(range.current)
            expanded -> Modifier.heightIn(max = range.current).onSizeChanged { measured = it.height }
            else -> Modifier.heightIn(max = ceiling)
        }
        val visibleRange = if (resized || measured == 0) range else
            PanelHeight(minimum, ceiling, with(density) { measured.toDp() }, null, minTravel = 2.dp)
        val canFold = hasHistory && !tight && !state.recording
        val floating = canFold && ceiling < 225.dp && roomForPhoto
        val showHeader = canFold && !floating
        val controlsEnabled = !session.busy
        if (floating) {
            val name = if (session.collapsed) "Mở hội thoại" else "Thu gọn hội thoại"
            val alignment = if (landscape) Alignment.BottomEnd else Alignment.TopStart
            Box(Modifier.align(alignment).padding(inset)
                .size(48.dp).guideRow(GuideRow.FOLD).hintAnchor(FirstUse.Target.FOLD, corner = 14.dp)
                .clip(RoundedCornerShape(14.dp)).background(Color(0xEE0D233F))
                .semantics { contentDescription = name }
                .clickable(enabled = controlsEnabled, role = Role.Button) { send(Action.ToggleChat) }, contentAlignment = Alignment.Center) {
                Glyph(if (session.collapsed) R.drawable.ic_chat else R.drawable.ic_down, tint = Color.White)
            }
        }
        ReportGuideLayout(state, session, FirstUse.Layout(
            photo = canView, resize = showHeader && expanded && range.enabled && controlsEnabled, history = expanded,
            fold = when {
                floating && landscape -> FirstUse.FoldLocation.IMAGE_BOTTOM
                floating -> FirstUse.FoldLocation.IMAGE_TOP
                showHeader -> FirstUse.FoldLocation.HEADER
                else -> FirstUse.FoldLocation.NONE
            }), send)
        val status = Instructions.status(session, state.playback.voice)
        val pendingStatus = status.takeIf {
            expanded && session.conversation.pending != null && !state.recording && it.isNotBlank()
        }
        val notice = if (pendingStatus == null) status else ""
        val compactReply = !expanded && session.output.isNotBlank() && !session.busy && !state.recording && state.playback.resultLive
        Column(Modifier.align(edge).padding(inset).fillMaxWidth(plan.glassWidth).then(sizing)
            .guideRow(GuideRow.PANEL).testTag("conversation").hintAnchor(FirstUse.Target.PANEL, corner = cameraCardRadius(compact)).cameraCard(compact)
            .padding(horizontal = if (compact) 10.dp else 13.dp, vertical = if (compact || tight) 5.dp else 9.dp)) {
            if (showHeader) ChatHeader(session.collapsed, state, visibleRange, controlsEnabled, send)
            if (expanded) {
                if (showHeader) HorizontalDivider(color = colors.secondary.copy(alpha = .28f))
                Transcript(state, session, send, Modifier.weight(1f, fill = resized), pendingStatus, compact)
            }
            val showHelp = !tight && notice.isEmpty() && !hasHistory && state.settings.preferences.showGuides && state.currentGuide == null && session.draft.isBlank()
            if (!(expanded && retry) && (notice.isNotBlank() || showHelp || compactReply || retry)) {
                val inputSpace = if (state.recording) 0.dp else if (largeText) 86.dp else 68.dp
                val limit = when {
                    expanded && !state.recording -> (range.current - inputSpace - 72.dp).coerceIn(38.dp, 118.dp)
                    state.recording -> (available - 18.dp).coerceAtLeast(40.dp)
                    else -> (ceiling - inputSpace - if (showHeader) 66.dp else 14.dp).coerceAtLeast(0.dp)
                }
                val tip = if (expanded) Modifier.heightIn(max = limit) else Modifier.weight(1f, fill = false)
                if (showHelp) {
                    Guide(session, compact, state.settings, 5.dp, tip.heightIn(max = limit).padding(vertical = 4.dp))
                } else Column(tip.fillMaxWidth().heightIn(max = limit).verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (notice.isNotBlank()) StatusText(
                        if (retry) "Câu trước chưa gửi được." else notice, session.noticeTone,
                        live = !compactReply, compact = compact,
                        working = !retry && (session.busy || state.playback.voice != Voice.QUIET),
                    )
                    if (compactReply) Label(session.output, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, 16, color = if (session.conversation.transcript.lastOrNull()?.turnIndex in session.conversation.warningTurns) colors.ink(Tone.WARNING) else colors.text)
                    if (retry) RetryBubble(session, send)
                }
            }
            if (session.collapsed && !tight) Spacer(Modifier.height(3.dp))
            if (!state.recording) QueryField(session, send, enabled = true, compact = compact)
        }
    }
}

@Composable
private fun ChatHeader(
    collapsed: Boolean, state: AssistantState, range: PanelHeight, controlsEnabled: Boolean, send: (Action) -> Unit,
) {
    val colors = palette
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        if (!largeText) Label(if (collapsed) "Ảnh đã chụp" else "Hội thoại",
            Modifier.weight(1f).semantics { heading() }, 17, FontWeight.Bold)
        if (!collapsed && range.enabled) {
            if (controlsEnabled) DragHandle(state, range, send) else Spacer(Modifier.size(58.dp, 48.dp))
        }
        if (largeText) Spacer(Modifier.weight(1f))
        val name = if (collapsed) "Mở hội thoại" else "Thu gọn hội thoại"
        val tint = if (controlsEnabled) colors.accent else colors.secondary
        Row(Modifier.sizeIn(minHeight = 48.dp, minWidth = 48.dp).hintAnchor(FirstUse.Target.FOLD, corner = 12.dp).clip(RoundedCornerShape(12.dp))
            .semantics { contentDescription = name }
            .clickable(enabled = controlsEnabled, role = Role.Button) { send(Action.ToggleChat) }.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Glyph(if (collapsed) R.drawable.ic_chat else R.drawable.ic_down, size = 22.dp, tint = tint)
            if (!largeText) {
                Spacer(Modifier.width(4.dp))
                Label(if (collapsed) "Hội thoại" else "Thu gọn", Modifier.clearAndSetSemantics {},
                    16, FontWeight.Bold, tint)
            }
        }
    }
}
