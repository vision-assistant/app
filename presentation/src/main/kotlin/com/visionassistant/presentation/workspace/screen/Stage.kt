package com.visionassistant.presentation.workspace.screen

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Workspace
import com.visionassistant.presentation.accessibility.CameraReadOrder
import com.visionassistant.presentation.accessibility.directEntry
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.textLineHeight
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.ReportGuideLayout
import com.visionassistant.presentation.workspace.conversation.Conversation
import com.visionassistant.presentation.workspace.photo.PhotoState
import com.visionassistant.presentation.workspace.photo.ResultPhoto
import com.visionassistant.presentation.workspace.preview.CameraToolLayout
import com.visionassistant.presentation.workspace.preview.LightSwitch
import com.visionassistant.presentation.workspace.preview.LiveView
import com.visionassistant.presentation.workspace.preview.ViewfinderPlan
import com.visionassistant.presentation.workspace.preview.ZoomButton
import com.visionassistant.presentation.workspace.preview.LocalViewfinderFocus
import com.visionassistant.presentation.workspace.preview.supportedZoom
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.visionassistant.application.api.FocusState
import com.visionassistant.application.api.canAimCamera
import com.visionassistant.presentation.workspace.result.PanelHeight
import com.visionassistant.presentation.workspace.result.ResultPanel
import com.visionassistant.presentation.workspace.result.gripHeight
import com.visionassistant.presentation.workspace.result.guidedPanelLimit
import com.visionassistant.presentation.workspace.result.resultBottom
import com.visionassistant.presentation.workspace.result.resultSize
import com.visionassistant.presentation.workspace.result.resultTop

@Composable
internal fun Stage(
    state: AssistantState,
    session: Workspace,
    keyboard: Boolean,
    send: (Action) -> Unit,
    camera: @Composable (Modifier) -> Unit,
    photo: PhotoState?,
) {
    val coach = LocalCurrentTip.current
    val showingLight = coach?.tip?.tip?.target == FirstUse.Target.LAMP && !coach.tucked
    BoxWithConstraints(Modifier.fillMaxSize().semantics {
        // A guide may prioritize its switch without moving the passive camera status ahead of the shutter.
        isTraversalGroup = !showingLight && !state.directEntry(session)
        traversalIndex = CameraReadOrder.Default
    }) {
        val plan = ViewfinderPlan.measure(maxWidth.value, maxHeight.value, largeText, keyboard)
        val landscape = plan.glassWidth < 1f
        val lens = if (keyboard || session.frozen) null else supportedZoom(state)
        val zoom = if (state.canAimCamera) lens else null
        if (coach != null && session.requiresPreview && !keyboard && !session.replacement) {
            val focus = LocalViewfinderFocus.current?.state?.collectAsStateWithLifecycle()?.value
            ReportGuideLayout(state, session, FirstUse.Layout(
                focus = focus != null && focus != FocusState.Unavailable, zoom = lens != null,
            ), send)
        }
        val frozen = session.resultPhotoVisible
        val showLight = state.lightAvailable && !frozen && !session.chatVisible && !keyboard
        val tools = CameraToolLayout(maxHeight, landscape, showLight, zoom != null, LocalDensity.current.fontScale)
        if (session.chatVisible) {
            Conversation(state, session, plan, keyboard, send, photo)
            return@BoxWithConstraints
        }
        if (frozen) ResultPhoto(photo, plan, send, enabled = !session.busy && !state.recording)
        else LiveView(state, session, Modifier.fillMaxSize(), camera, zoom)
        val inset = plan.glassInset.dp
        val bodyWidth = (maxWidth - inset * 2).coerceAtLeast(0.dp)
        val capWidth = (maxWidth - inset - tools.clearance).coerceAtLeast(0.dp)
        val panelWidth = minOf(bodyWidth * plan.glassWidth, capWidth)
        val reserve = when {
            landscape || tools.side -> 0.dp
            tools.topReserve > 0.dp -> tools.topReserve
            frozen && maxHeight >= 182.dp -> 56.dp
            else -> 0.dp
        }
        val available = (maxHeight - plan.glassInset.dp * 2 - reserve).coerceAtLeast(0.dp)
        // Measure inside the scroll container, where the full text is laid out even
        // when the visible part is shorter. Never use the previous dragged height.
        val body = remember { mutableIntStateOf(0) }
        val density = LocalDensity.current
        val ceiling = guidedPanelLimit(available, frozen, landscape, LocalCurrentTip.current?.tucked == false, editor = false)
        val range = if (frozen) with(density) {
            val chrome = resultTop + gripHeight + resultBottom
            val readable = maxOf(48.dp, textLineHeight(resultSize(plan.compact)).toDp() * 2)
            val full = if (body.intValue > 0) body.intValue.toDp() + chrome else available
            val cap = minOf(ceiling, full)
            val low = if (maxHeight < 318.dp) cap else chrome + readable
            PanelHeight(low, cap, plan.panelHeight.dp, session.panelPosition, minTravel = 2.dp)
        } else null
        if (frozen && body.intValue > 0) ReportGuideLayout(state, session, FirstUse.Layout(
            photo = landscape || maxHeight >= 182.dp, resize = range?.enabled == true), send)
        val height = Modifier.heightIn(max = range?.current ?: minOf(available, plan.panelHeight.dp))
        ResultPanel(state, session, send, plan.compact, keyboard, range,
            onBodyHeight = if (frozen) ({ pixels -> body.intValue = pixels }) else null,
            modifier = Modifier.align(Alignment.BottomStart).padding(inset).width(panelWidth).then(height))
        if (zoom != null) ZoomButton(zoom, Modifier.align(Alignment.TopEnd)
            .padding(end = tools.zoomEnd, top = tools.zoomTop))
        if (showLight) LightSwitch(state, session, send, Modifier.align(Alignment.TopEnd)
            .padding(end = CameraToolLayout.lightEnd, top = tools.lightTop))
    }
}
