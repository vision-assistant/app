package com.visionassistant.presentation.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.ConfirmationText
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.confirmationText
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.WideButton
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel

private fun Prompt.icon() = when (this) {
    Prompt.ReplacePhoto -> R.drawable.ic_cam
    Prompt.SavePhoto -> R.drawable.ic_download
    Prompt.AskPrevious, Prompt.LeaveConversation -> R.drawable.ic_chat
    Prompt.DisableGuide, Prompt.RestartGuide, Prompt.SkipGuide -> R.drawable.ic_book
    Prompt.LeaveResult, Prompt.LeaveDraft -> R.drawable.ic_back
    Prompt.ReplaceDraft -> R.drawable.ic_mic
    Prompt.MobileData -> R.drawable.ic_wifi
    is Prompt.PortableVision -> R.drawable.ic_download
    is Prompt.ConfirmTarget -> R.drawable.ic_focus
    is Prompt.Permission -> if (sensor == Sensor.MIC) R.drawable.ic_mic else R.drawable.ic_cam
}

@Composable
internal fun ConfirmDialog(prompt: Prompt, state: AssistantState, send: (Action) -> Unit) {
    Dialog(
        onDismissRequest = { send(Action.DismissPrompt(state.promptId)) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color(0x8A05101F)),
            contentAlignment = Alignment.Center,
        ) {
            ConfirmationPanel(prompt, state, send)
        }
    }
}

@Composable
internal fun ConfirmationPanel(prompt: Prompt, state: AssistantState, send: (Action) -> Unit) {
    val copy = state.confirmationText(prompt)
    val colors = palette
    val tone = if (copy.destructive) colors.danger else colors.accent
    val words = copy.announcement
    val cancelFocus = remember { FocusRequester() }
    BoxWithConstraints(
        Modifier.fillMaxWidth().safeDrawingPadding().padding(18.dp),
        contentAlignment = Alignment.Center,
    ) {
        val short = maxHeight < CompactHeight
        val gap = if (short) 8.dp else 13.dp
        val stacked = if (short && maxWidth >= LandscapeActionsWidth) false else largeText || maxWidth < NarrowWidth
        val textScroll = key(state.promptId) { rememberScrollState() }
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().panel(26.dp)
                .semantics {
                    paneTitle = copy.title
                    isTraversalGroup = true
                    customActions = listOf(
                        CustomAccessibilityAction("Đóng") { send(Action.DismissPrompt(state.promptId)); true },
                    )
                }
                .padding(horizontal = if (short) 16.dp else 20.dp, vertical = if (short) 12.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            // BoxWithConstraints composes its children during measurement. Request focus only
            // after the safe Cancel action is part of that same composition.
            LaunchedEffect(state.promptId, state.settings.access.touchExploration) {
                if (!state.settings.access.touchExploration) cancelFocus.requestFocus()
                send(Action.PromptVisible(state.promptId, words))
            }
            // Reserve the two actions before measuring the explanation. The explanation alone scrolls.
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(textScroll),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.size(50.dp).panel(16.dp, colors.tint, if (colors.strong) colors.text else colors.tint), contentAlignment = Alignment.Center) {
                        Glyph(prompt.icon(), tint = tone, size = 27.dp)
                    }
                    // TalkBack reads the dialog pane. The offline reader stays available even with tips off.
                    if ((state.setup.ready || prompt == Prompt.MobileData || prompt is Prompt.PortableVision) && !state.settings.access.touchExploration) Square(
                        if (state.playback.speaking) "Dừng đọc thông báo" else "Nghe lại thông báo",
                        if (state.playback.speaking) R.drawable.ic_stop else R.drawable.ic_audio,
                        { send(Action.PromptVisible(state.promptId, words, manual = true)) },
                        color = colors.accent,
                    )
                }
                Label(copy.title, Modifier.semantics { heading() }, if (largeText) 19 else 22, FontWeight.ExtraBold, tone)
                Label(
                    copy.body,
                    if (copy.spokenBody != copy.body) Modifier.semantics { contentDescription = copy.spokenBody } else Modifier,
                    size = 17,
                )
            }
            DecisionActions(copy, stacked, state.promptId, cancelFocus, send)
        }
    }
}

@Composable
private fun DecisionActions(
    copy: ConfirmationText,
    stacked: Boolean,
    id: Long,
    cancelFocus: FocusRequester,
    send: (Action) -> Unit,
) {
    val cancel = { send(Action.DismissPrompt(id)) }
    val confirm = { send(Action.Confirm(id)) }
    if (stacked) {
        WideButton(copy.cancel, cancel, Modifier.fillMaxWidth().focusRequester(cancelFocus), primary = false)
        WideButton(copy.confirm, confirm, Modifier.fillMaxWidth(), danger = copy.destructive)
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        WideButton(copy.cancel, cancel, Modifier.weight(1f).focusRequester(cancelFocus), primary = false)
        WideButton(copy.confirm, confirm, Modifier.weight(1f), danger = copy.destructive)
    }
}

// Usable size after the outer inset. Wide, short windows need one row for both actions.
private val CompactHeight = 360.dp
private val LandscapeActionsWidth = 400.dp
private val NarrowWidth = 300.dp
