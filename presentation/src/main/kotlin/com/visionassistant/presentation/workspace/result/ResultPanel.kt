package com.visionassistant.presentation.workspace.result

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.cameraCard
import com.visionassistant.presentation.design.cameraCardRadius
import com.visionassistant.presentation.design.ink
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor
import com.visionassistant.presentation.input.QueryField

internal val resultTop = 6.dp
internal val resultBottom = 12.dp
internal val gripHeight = 48.dp
internal fun resultSize(compact: Boolean) = if (compact) 17 else 18

@Composable
internal fun ResultPanel(
    state: AssistantState, session: Workspace, send: (Action) -> Unit, compact: Boolean, keyboard: Boolean,
    range: PanelHeight?, onBodyHeight: ((Int) -> Unit)?, modifier: Modifier,
) {
    val camera = Instructions.cameraStatus(session, state.settings.access.camera)
    val help = Instructions.cameraHelp(session, state.settings.access.camera)
    // Permission recovery is already present in the viewfinder and primary action.
    if (!session.frozen && state.settings.access.camera != Access.GRANTED) return
    val lightAdvice = Instructions.lightAdvice(state)
    val status = when {
        help.isNotEmpty() && !state.recording -> help
        state.searchPausedForReader -> "Đã tạm dừng tìm"
        session.lightingAlert == LightingAlert.SWITCH && state.currentGuide?.tip?.target == FirstUse.Target.LAMP &&
            LocalCurrentTip.current?.tucked == false -> ""
        lightAdvice != null -> lightAdvice
        else -> Instructions.status(session, state.playback.voice)
    }
    val targetHint = if (session.finder && !session.following && !state.recording && status.isBlank())
        session.search.exactTargetName?.let { "Sẽ tìm $it." } else null
    val showSteps = !keyboard && session.draft.isBlank() && status.isEmpty() && camera.isEmpty() && session.output.isEmpty() && state.settings.preferences.showGuides && state.currentGuide == null
    val input = session.finder && !state.recording && !session.busy && help.isEmpty()
    val colors = palette
    if (!showSteps && !input && status.isEmpty() && session.output.isEmpty()) return
    val side = if (compact) 11.dp else 15.dp
    val inset = when {
        range?.enabled == true -> PaddingValues(side, resultTop, side, resultBottom)
        range != null -> PaddingValues(horizontal = side, vertical = (resultTop + resultBottom) / 2)
        else -> PaddingValues(horizontal = side, vertical = if (keyboard || compact && (input || showSteps)) 6.dp else side)
    }
    val panel = if (range != null || session.following || state.recording || session.interruptsGuidance) {
        modifier.guideRow(GuideRow.PANEL)
    } else modifier
    Column(panel.heightIn(min = 48.dp).testTag("result").hintAnchor(FirstUse.Target.PANEL, corner = cameraCardRadius(compact)).cameraCard(compact)
        // Include the glass margins in hit testing so taps cannot reach the camera behind the panel.
        .pointerInput(Unit) { }
        .padding(inset),
        verticalArrangement = if (range?.enabled == false) Arrangement.Center else Arrangement.Top) {
        if (range != null) DragHandle(state, range, send, Modifier.fillMaxWidth().height(gripHeight))
        val spacing = if (compact && largeText && !input) 4.dp else if (compact) 7.dp else 10.dp
        if (showSteps) {
            Guide(session, compact, state.settings, spacing, Modifier.weight(1f, fill = false))
        } else if (status.isNotBlank() || session.output.isNotBlank() && !session.replacement) {
            val content = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            val measured = if (onBodyHeight == null) content else content.onSizeChanged { onBodyHeight(it.height) }
            Column(measured.semantics { isTraversalGroup = true },
                verticalArrangement = Arrangement.spacedBy(spacing)) {
                if (status.isNotEmpty()) {
                    val severity = when {
                        session.search.finderStopped -> session.noticeTone
                        session.feed == Feed.FAILED || state.settings.access.camera == Access.UNAVAILABLE && !session.frozen -> Tone.ERROR
                        lightAdvice != null || help.isNotEmpty() || session.previousResult && !session.replacement -> Tone.WARNING
                        else -> session.noticeTone
                    }
                    StatusText(status, severity,
                        live = !state.searchPausedForReader && help.isEmpty() && (!state.playback.resultLive || session.noticeTone != Tone.NORMAL),
                        compact = compact,
                        working = !state.searchPausedForReader && (session.busy || state.playback.voice != Voice.QUIET),
                    )
                }
                if (session.previousResult && !session.replacement && status.isBlank())
                    StatusText("Kết quả ảnh trước", Tone.WARNING, live = false)
                if (session.output.isNotBlank() && !session.replacement) {
                    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                        if (state.playback.resultLive && !state.recording) liveRegion = LiveRegionMode.Polite
                    }, verticalAlignment = Alignment.CenterVertically) {
                        if (session.following && !largeText && session.search.guidance?.bestBoxNorm != null) {
                            DirectionIcon(session)
                            Spacer(Modifier.width(11.dp))
                        }
                        Label(session.output, Modifier.weight(1f),
                            if (session.following) 20 else resultSize(compact),
                            if (session.following) FontWeight.SemiBold else FontWeight.Medium,
                            if (!session.previousResult && session.noticeTone != Tone.NORMAL) colors.ink(session.noticeTone)
                            else if (session.following) colors.accent else colors.text)
                    }
                }
            }
        }
        if (input) {
            if (targetHint != null && !keyboard && !largeText) {
                Label(targetHint, Modifier.fillMaxWidth(), if (compact) 16 else 17, FontWeight.SemiBold, colors.accent)
            }
            if (showSteps || status.isNotBlank() || targetHint != null && !keyboard && !largeText) {
                Spacer(Modifier.height(if (compact) 5.dp else 7.dp))
            }
            QueryField(session, send, enabled = true, compact = compact)
        }
    }
}
