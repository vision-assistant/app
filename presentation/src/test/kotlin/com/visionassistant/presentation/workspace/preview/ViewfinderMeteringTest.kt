package com.visionassistant.presentation.workspace.preview

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
@Config(sdk = [35], qualifiers = "vi-rVN-w440dp-h980dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewfinderMeteringTest {
    @get:Rule val rule = createComposeRule()
    private val touches = mutableListOf<Triple<Float, Float, Boolean>>()
    private val actions = mutableListOf<Action>()
    private val focus = object : ViewfinderFocus {
        override val state = MutableStateFlow<FocusState>(FocusState.Auto)
        override fun aim(xFraction: Float, yFraction: Float, lock: Boolean): Boolean {
            touches += Triple(xFraction, yFraction, lock)
            val phase = if (lock) FocusState.Phase.LOCKED else FocusState.Phase.FOCUSED
            state.value = FocusState.Point(xFraction, yFraction, phase)
            return true
        }
        override fun resumeAuto() { state.value = FocusState.Auto }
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

    private fun host() {
        rule.setContent {
            CompositionLocalProvider(LocalViewfinderFocus provides focus) {
                Box(Modifier.requiredSize(390.dp, 844.dp).testTag("screen")) {
                    AssistantApp(state, actions::add) { Box(it) }
                }
            }
        }
    }

    @Test fun onlyTheLiveImageAcceptsPointsInEveryModeAndNeverTakesAPicture() {
        host()
        for (mode in FeatureMode.entries) {
            rule.runOnIdle {
                focus.resumeAuto()
                touches.clear()
                state = ready.copy(session = Workspace(mode, feed = Feed.READY))
            }
            val surface = rule.onNodeWithTag("focus-surface")
            surface.performTouchInput { click(Offset(width * .72f, height * .32f)) }
            val (x, y, held) = touches.single()
            assertEquals(.72f, x, .005f)
            assertEquals(.32f, y, .005f)
            assertFalse(held)
            surface.performTouchInput { longClick(Offset(width * .38f, height * .36f)) }
            assertEquals(2, touches.size)
            assertTrue(touches.last().third)
            rule.onNodeWithTag("focus-mark").assertIsDisplayed()
            rule.onNodeWithTag("result").performTouchInput { click(Offset(9f, 9f)) }
            rule.onNodeWithTag("rear-light").performTouchInput { click() }
            assertEquals("A floating control refocused $mode", 2, touches.size)
            assertTrue(actions.any { it is Action.ChangeLight })
            assertTrue(actions.none { it is Action.Capture })
            actions.clear()
        }
    }

    @Test fun dragsMultitouchAndGesturesBehindTheTourOrADialogAreIgnored() {
        host()
        val image = rule.onNodeWithTag("focus-surface")
        image.performTouchInput { swipe(Offset(100f, 120f), Offset(180f, 150f), 150) }
        image.performTouchInput {
            down(0, Offset(100f, 120f))
            down(1, Offset(150f, 120f))
            up(1)
            up(0)
        }
        assertTrue(touches.isEmpty())
        rule.runOnIdle { state = ready.copy(prompt = Prompt.LeaveResult) }
        image.assertDoesNotExist()
        rule.runOnIdle { state = ready.copy(walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.SCENE)) }
        image.assertDoesNotExist()
        rule.runOnIdle { state = ready.copy(session = ready.session!!.copy(operation = Operation.CAPTURING)) }
        image.assertDoesNotExist()
        rule.runOnIdle { state = ready.copy(session = ready.session!!.copy(feed = Feed.FAILED)) }
        image.assertDoesNotExist()
        rule.runOnIdle { state = ready; focus.state.value = FocusState.Unavailable }
        image.assertDoesNotExist()
    }

    @Test fun explorationKeepsTheExistingCameraLandmarkWithExplicitActionsOnly() {
        state = ready.copy(settings = ready.settings.copy(access = ready.settings.access.copy(touchExploration = true)))
        host()
        rule.onNodeWithTag("focus-surface").performTouchInput { click() }
        assertTrue(touches.isEmpty())
        fun commands() = rule.onNodeWithContentDescription("Camera sẵn sàng")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        val lock = commands().single { it.label == "Khóa nét ở giữa" }
        rule.runOnIdle { assertTrue(lock.action()) }
        assertEquals(Triple(.5f, .5f, true), touches.single())
        val release = commands().single()
        assertEquals("Bỏ khóa nét", release.label)
        rule.runOnIdle { assertTrue(release.action()) }
        rule.onNodeWithTag("focus-mark").assertDoesNotExist()
    }
}
