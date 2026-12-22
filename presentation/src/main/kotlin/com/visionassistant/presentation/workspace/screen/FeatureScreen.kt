package com.visionassistant.presentation.workspace.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.modeGuideAction
import com.visionassistant.presentation.design.CameraBackdrop
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.textLineHeight
import com.visionassistant.presentation.design.type
import com.visionassistant.presentation.workspace.photo.FullPhoto
import com.visionassistant.presentation.workspace.photo.PhotoState
import com.visionassistant.presentation.workspace.photo.rememberPhoto
import com.visionassistant.presentation.workspace.preview.ViewfinderPlan

@Composable
internal fun FeatureScreen(
    state: AssistantState,
    session: Workspace,
    send: (Action) -> Unit,
    camera: @Composable (Modifier) -> Unit,
) {
    val colors = palette
    val photo = if (session.frozen) rememberPhoto(requireNotNull(session.photoId)) else null
    if (session.zoomed && photo != null) {
        FullPhoto(photo, state, send)
        return
    }
    val dock = dockControls(state, session)
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.base), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth > maxHeight * 1.25f
        val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val limit = if (wide) 1080.dp else (maxHeight * .88f).coerceIn(560.dp, 960.dp)
        val width = minOf(maxWidth, limit)
        val compact = maxHeight < 660.dp || width < 340.dp
        val small = maxHeight < 570.dp || keyboard
        // The bottom controls keep their own reach margin, independent of the camera.
        val gutter = when {
            width < 350.dp || maxHeight < 650.dp -> 12.dp
            width < 380.dp -> 14.dp
            else -> 16.dp
        }
        val dockInset = (width * .0615f).coerceIn(if (width < 300.dp) 12.dp else 20.dp, 24.dp)
        val minimumHead = when {
            wide || keyboard -> 54.dp
            width < 350.dp || maxHeight < 650.dp -> 60.dp
            else -> (maxHeight * .098f).coerceIn(66.dp, 80.dp)
        }
        val minDock = if (small) 60.dp else (maxHeight * .103f).coerceIn(66.dp, 86.dp)
        val dockHeight = if (largeText) {
            // Android font scaling is nonlinear. Use the real two-line button metrics
            // so swapping the stop and retake actions cannot resize the camera.
            val text = rememberTextMeasurer()
            val style = type(if (width < 370.dp) 13 else 14, FontWeight.Bold, colors.text).copy(lineHeight = 1.28.em)
            val twoLines = remember(text, style) { text.measure("Chụp\nlại", style).size.height }
            val padding = if (compact) 8.dp else 14.dp
            maxOf(minDock, with(LocalDensity.current) { twoLines.toDp() } + padding)
        } else minDock
        val gap = if (keyboard) 4.dp else if (compact) 8.dp else 14.dp
        val help = state.modeGuideAction?.takeUnless { keyboard }
        val headerInset = gutter - 7.dp
        val heading = rememberFeatureHeading(width, headerInset, minimumHead)
        val editing = keyboard && (session.chatVisible || session.finder)
        val minimumFrame = if (editing) with(LocalDensity.current) {
            ViewfinderPlan.editorHeight(textLineHeight(16).toDp().value).dp
        } else 0.dp
        // In a shallow IME window allow the title to scroll out first. The editor and
        // primary action stay together. Opening the IME never replaces the camera node.
        val required = heading.height + dockHeight + gap * 2 + minimumFrame
        val overflow = if (editing && maxHeight < required) {
            Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true).height(required)
        } else Modifier
        Column(Modifier.width(width).fillMaxHeight().then(overflow).semantics { isTraversalGroup = true }) {
            Box(Modifier.padding(horizontal = headerInset)) {
                FeatureHeader(state, dock, heading, send, help)
            }
            Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = gutter)) {
                val hasPixels = if (session.frozen) photo is PhotoState.Ready else state.previewWanted
                CameraBackdrop(enabled = hasPixels) {
                    Stage(state, session, keyboard, send, camera, photo)
                }
            }
            Spacer(Modifier.height(gap))
            Box(Modifier.padding(horizontal = dockInset)) {
                FeatureDock(state, session, dock, dockHeight, compact, width, send)
            }
            Spacer(Modifier.height(gap))
        }
    }
}
