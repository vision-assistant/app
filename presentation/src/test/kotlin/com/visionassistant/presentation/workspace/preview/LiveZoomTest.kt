package com.visionassistant.presentation.workspace.preview

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.*
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.presentation.shell.AssistantApp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w900dp-h980dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveZoomTest {
    @get:Rule val rule = createComposeRule()
    private val actions = mutableListOf<Action>()
    private val touches = mutableListOf<Boolean>()
    private val focus = object : ViewfinderFocus {
        override val state = MutableStateFlow<FocusState>(FocusState.Auto)
        override fun aim(xFraction: Float, yFraction: Float, lock: Boolean): Boolean = touches.add(lock)
        override fun resumeAuto() = Unit
    }
    private val zoom = object : ViewfinderZoom {
        override val level = MutableStateFlow(ZoomLevel.supported(1f, .6f, 5f))
        override fun setRatio(ratio: Float): Boolean {
            level.value = ZoomLevel.supported(ratio.coerceIn(.6f, 5f), .6f, 5f)
            return true
        }
    }
    private val ready = AssistantState(
        page = Page.FEATURE, light = CameraLight.OFF,
        session = Workspace(FeatureMode.SCENE, feed = Feed.READY),
        settings = SettingsState(preferences = AppPreferences(showGuides = true),
            access = DeviceAccess(Access.GRANTED, Access.GRANTED)),
        setup = StartupState(progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS })),
    )
    private var state by mutableStateOf(ready)
    private var width by mutableIntStateOf(390)
    private var height by mutableIntStateOf(844)
    private var font by mutableFloatStateOf(1f)

    private fun host() {
        rule.setContent {
            CompositionLocalProvider(
                LocalViewfinderFocus provides focus, LocalViewfinderZoom provides zoom,
                LocalDensity provides Density(1f, font),
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp).testTag("screen")) {
                    AssistantApp(state, actions::add) { Box(it) }
                }
            }
        }
    }

    private fun pinch() = rule.onNodeWithTag("focus-surface").performTouchInput {
        val y = height * .33f
        val x = width * .5f
        down(0, Offset(x - 35f, y))
        down(1, Offset(x + 35f, y))
        updatePointerTo(0, Offset(x - 70f, y))
        updatePointerTo(1, Offset(x + 70f, y))
        move()
        up(1)
        up(0)
    }

    @Test fun allSixModesPinchAndResetWithoutFocusingOrTakingAPhoto() {
        host()
        for (mode in FeatureMode.entries) {
            rule.runOnIdle { state = ready.copy(session = Workspace(mode, feed = Feed.READY)) }
            pinch()
            assertEquals(mode.name, 2f, zoom.level.value!!.ratio, .01f)
            rule.onNodeWithTag("live-zoom").assertHasClickAction().performTouchInput { click() }
            assertEquals(1f, zoom.level.value!!.ratio, 0f)
        }
        assertTrue(touches.isEmpty())
        assertTrue(actions.none { it is Action.Capture || it is Action.ChangeLight })
    }

    @Test fun explorationReservesTouchAndExposesOnlyAvailableDirectionsOnTheRatioButton() {
        state = ready.copy(settings = ready.settings.copy(access = ready.settings.access.copy(touchExploration = true)))
        host()
        pinch()
        assertEquals(1f, zoom.level.value!!.ratio, 0f)
        val button = rule.onNodeWithContentDescription("Thu phóng camera")
        fun commands() = button.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        fun select(label: String) {
            val action = commands().single { it.label == label }
            rule.runOnIdle { assertTrue(action.action()) }
        }
        select("Phóng to")
        assertEquals(1.5f, zoom.level.value!!.ratio, 0f)
        select("Thu nhỏ")
        select("Thu nhỏ")
        assertEquals(.6f, zoom.level.value!!.ratio, 0f)
        assertEquals(listOf("Phóng to"), commands().map { it.label })
        rule.runOnIdle { zoom.setRatio(5f) }
        assertEquals(listOf("Thu nhỏ"), commands().map { it.label })
        button.performClick()
        assertEquals(1f, zoom.level.value!!.ratio, 0f)
        assertTrue(touches.isEmpty())
    }

    @Test fun fixedFocusStillAllowsZoomAndInactiveSurfacesRevokeBothGesturesAndTheButton() {
        focus.state.value = FocusState.Unavailable
        host()
        pinch()
        assertEquals(2f, zoom.level.value!!.ratio, .01f)
        for (blocked in listOf(
            ready.copy(prompt = Prompt.LeaveResult),
            ready.copy(walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.SCENE)),
            ready.copy(session = ready.session!!.copy(operation = Operation.CAPTURING)),
            ready.copy(session = ready.session!!.copy(feed = Feed.FAILED)),
        )) {
            rule.runOnIdle { state = blocked }
            rule.onNodeWithTag("live-zoom").assertDoesNotExist()
            rule.onNodeWithTag("focus-surface").assertDoesNotExist()
        }
        rule.runOnIdle { state = ready; zoom.level.value = null }
        rule.onNodeWithTag("live-zoom").assertDoesNotExist()
        rule.onNodeWithTag("focus-surface").assertDoesNotExist()
    }

    @Test fun liveRatioHasItsOwnTouchAreaClearOfHelpTorchAndInputInPortraitAndLandscape() {
        host()
        for ((w, h) in listOf(320 to 420, 320 to 568, 390 to 844, 460 to 320, 568 to 320, 844 to 390)) {
            for (scale in listOf(1f, 1.25f, 2f)) for (mode in listOf(FeatureMode.SCENE, FeatureMode.OBJECT_FINDER)) {
                rule.runOnIdle {
                    width = w
                    height = h
                    font = scale
                    state = ready.copy(session = Workspace(mode, feed = Feed.READY))
                    zoom.setRatio(if (scale == 1f) 1f else 1.5f)
                }
                val camera = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
                val button = rule.onNodeWithTag("live-zoom").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val where = "$mode $w × $h font $scale"
                assertTrue("$where $button outside $camera", button.width >= 48 && button.height >= 48 &&
                    camera.intersect(button) == button)
                for (tag in listOf("modeGuide", "rear-light", "result")) {
                    val other = rule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertFalse("$where $button overlaps $tag $other", button.overlaps(other))
                }
            }
        }
    }
}
