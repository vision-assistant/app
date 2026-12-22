package com.visionassistant.presentation.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.guideBack
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.api.permitsInput
import com.visionassistant.presentation.design.AssistantTheme
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.GuideSurface
import com.visionassistant.presentation.home.HomeScreen
import com.visionassistant.presentation.settings.SettingsScreen
import com.visionassistant.presentation.setup.SetupScreen
import com.visionassistant.presentation.workspace.screen.FeatureScreen

/** The caller supplies the live CameraX surface. No camera, engine, disk or network dependency here. */
@Composable
fun AssistantApp(
    state: AssistantState,
    send: (Action) -> Unit,
    camera: @Composable (Modifier) -> Unit,
) {
    val mode = state.session?.mode?.takeIf { state.page == Page.FEATURE }
    val current by rememberUpdatedState(state)
    val input: (Action) -> Unit = remember(send) {
        { command -> if (current.permitsInput(command)) send(command) }
    }
    AssistantTheme(state.settings.preferences, mode) {
        BackHandler { input(current.guideBack()) }
        val guide = state.guideKey?.takeIf { state.settings.preferences.showGuides && state.currentGuide == null }
        LaunchedEffect(guide) { if (guide != null) input(Action.GuideVisible(guide)) }
        val contentFocus = remember { FocusRequester() }
        var promptOrigin by remember { mutableStateOf<Pair<Page, Boolean>?>(null) }
        LaunchedEffect(state.prompt != null) {
            if (state.prompt != null) {
                promptOrigin = state.page to (state.session?.frozen == true)
            } else {
                val origin = promptOrigin
                promptOrigin = null
                val now = state.page to (state.session?.frozen == true)
                if (origin != null && now != origin) {
                    withFrameNanos { }
                    runCatching { contentFocus.requestFocus() }
                }
            }
        }
        Box(Modifier.fillMaxSize().background(palette.base).safeDrawingPadding().imePadding()) {
            Box(
                Modifier.fillMaxSize()
                    .focusRequester(contentFocus)
                    .focusProperties { canFocus = state.prompt == null }
                    .focusGroup(),
            ) {
                GuideSurface(state, input) {
                    when (if (state.setup.ready) state.page else Page.SETUP) {
                        Page.SETUP -> SetupScreen(state.setup, input, state.message, state.playback.readerCue, state.settings.access.touchExploration)
                        Page.HOME -> HomeScreen(state, input)
                        Page.PERMISSIONS, Page.SETTINGS -> SettingsScreen(state, input)
                        Page.FEATURE -> state.session?.let { FeatureScreen(state, it, input, camera) }
                    }
                }
            }
            state.prompt?.let { ConfirmDialog(it, state, input) }
        }
    }
}
