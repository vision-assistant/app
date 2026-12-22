package com.visionassistant.presentation.workspace.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.needsCameraRecovery
import com.visionassistant.application.api.permitsInput
import com.visionassistant.presentation.accessibility.directEntry
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.type
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun FeatureDock(
    state: AssistantState, session: Workspace, dock: DockControls, height: Dp,
    compact: Boolean, width: Dp, send: (Action) -> Unit,
) {
    val colors = palette
    val large = largeText
    val narrow = width < 370.dp
    val buttons = listOf(dock.listen, dock.center, dock.right)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).guideRow(GuideRow.DOCK).semantics {
        isTraversalGroup = !state.directEntry(session)
        traversalIndex = DockReadOrder.dock(state, session)
    },
        horizontalArrangement = Arrangement.spacedBy(when {
            large && narrow -> 4.dp
            compact -> 6.dp
            else -> 10.dp
        })) {
        buttons.forEachIndexed { i, button ->
            val longRead = button.action == Action.ToggleSpeech && state.permitsInput(Action.HearInstructions)
            val filled = button.primary && button.enabled
            val background = when {
                filled -> colors.filled
                button.enabled -> colors.panel
                else -> colors.faint
            }
            val ink = when {
                filled -> colors.onFilled
                button.enabled -> colors.accent
                else -> colors.secondary
            }
            val radius = if (compact) 16.dp else 21.dp
            val outline = dockOutline(filled, button.enabled)
            Column(Modifier.weight(if (button === dock.center) 1.18f else 1f).fillMaxHeight().heightIn(min = height)
                .hintAnchor(when (button.action) {
                    Action.Capture -> if (session.frozen) FirstUse.Target.RETAKE else FirstUse.Target.CAPTURE
                    Action.ToggleSpeech -> FirstUse.Target.READ
                    Action.Back -> FirstUse.Target.BACK
                    Action.RestartCamera -> FirstUse.Target.RESTART
                    Action.Record -> FirstUse.Target.TALK
                    Action.FinishVoice -> FirstUse.Target.FINISH_VOICE
                    Action.CancelVoice -> FirstUse.Target.CANCEL_VOICE
                    is Action.Permission -> FirstUse.Target.CAMERAACCESS
                    Action.StopFinding -> FirstUse.Target.STOPFIND
                    Action.AskThisImage -> FirstUse.Target.TRANSFER
                    Action.Submit -> FirstUse.Target.SUBMIT
                    else -> null
                }, corner = radius)
                .shadow(if (filled) 4.dp else 1.dp, RoundedCornerShape(radius))
                .panel(radius, background, outline)
                .readerPlayback(if (button.action == Action.ToggleSpeech) state.playback.readerCue?.takeUnless { it.viaCoach || it.turn != null } else null)
                .semantics {
                    contentDescription = button.description
                    traversalIndex = DockReadOrder.action(state, session, button, i)
                    if (!button.enabled) {
                        disabled()
                        button.disabledReason?.let { stateDescription = it }
                    }
                }
                .combinedClickable(enabled = button.enabled && state.permitsInput(button.action), role = Role.Button,
                    hapticFeedbackEnabled = state.settings.preferences.hapticFeedback && !state.settings.access.touchExploration,
                    onLongClickLabel = if (longRead) "Nghe hướng dẫn đầy đủ" else null,
                    onLongClick = if (longRead) ({ send(Action.HearInstructions) }) else null,
                    onClick = { send(button.action) })
                .padding(horizontal = 4.dp, vertical = if (compact) 4.dp else 7.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                if (!large) {
                    Glyph(button.icon, tint = ink, size = if (compact) 22.dp else 27.dp)
                    Spacer(Modifier.height(3.dp))
                }
                val ask = button.action == Action.AskThisImage
                val speaking = button === dock.listen && state.playback.speakerStopsSpeech()
                val text = if (ask && (large || compact || width < 380.dp)) "Hỏi ảnh" else button.label
                val size = when {
                    large && narrow || speaking && width < 350.dp -> 13
                    large || width < 300.dp || ask || speaking && (compact || narrow) -> 14
                    compact || narrow -> 15
                    else -> 16
                }
                val tracking = if (ask || speaking) (-.028).em else (-.018).em
                Text(text, Modifier.clearAndSetSemantics { testTag = "dock-label" },
                    style = type(size, FontWeight.Bold, ink, TextAlign.Center)
                        .copy(lineHeight = 1.28.em, letterSpacing = tracking))
            }
        }
    }
}

@Composable
private fun dockOutline(primary: Boolean, enabled: Boolean) = with(palette) {
    when {
        primary -> filled
        strong -> text
        enabled -> lerp(panel, accent, .24f)
        else -> line
    }
}

internal object DockReadOrder {
    const val Title = -3f
    private const val ActionFirst = -2f
    private const val ActionAfterContent = -.5f

    fun dock(state: AssistantState, session: Workspace): Float {
        if (session.busy && !session.following) return ActionFirst
        val needsCamera = state.needsCameraRecovery
        val checkQuestion = session.chatVisible && session.draft.isNotBlank() && !state.recording
        val offerTyping = (session.finder || session.chatVisible) && !state.recording && !session.following &&
            (state.currentGuide?.tip?.target == FirstUse.Target.FIELD ||
                state.settings.access.mic == Access.UNAVAILABLE && session.draft.isBlank())
        return if (needsCamera || checkQuestion || offerTyping) ActionAfterContent else ActionFirst
    }

    fun action(state: AssistantState, session: Workspace, button: DockButton, position: Int): Float {
        val preferred = when {
            session.busy && !session.following -> button.action is Action.StopOperation
            state.searchPausedForReader -> button.action == Action.ToggleSpeech
            state.playback.speakerStopsSpeech() -> button.action == Action.ToggleSpeech
            state.recording -> button.action == Action.FinishVoice
            session.following -> button.action == Action.StopFinding
            session.chatVisible && session.draft.isBlank() && !session.busy -> button.action == Action.Record
            session.canReadResult -> button.action == Action.ToggleSpeech
            else -> button.primary
        }
        if (state.directEntry(session)) {
            val fieldFirst = state.currentGuide?.tip?.target == FirstUse.Target.FIELD ||
                session.chatVisible && session.hasDraft
            // Title, voice or find, editable row, then secondary actions.
            if (!fieldFirst && preferred && button.enabled) return ActionFirst
            return when (button.action) {
                Action.ToggleSpeech -> -1.25f
                Action.Record -> -1.15f
                else -> -1.05f
            }
        }
        return when {
            preferred && button.enabled -> -1f
            !button.enabled -> 3f + position
            else -> position.toFloat()
        }
    }
}
