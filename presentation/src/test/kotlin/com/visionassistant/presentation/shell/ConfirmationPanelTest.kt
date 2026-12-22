package com.visionassistant.presentation.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Prompt
import com.visionassistant.presentation.design.AssistantTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w900dp-h940dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConfirmationPanelTest {
    @get:Rule val rule = createComposeRule()

    @Test fun bothActionsStayVisibleWithoutScrollingTheDecisionAtTwoHundredPercent() {
        val actions = mutableListOf<Action>()
        var width by mutableStateOf(568)
        var height by mutableStateOf(320)
        var scale by mutableStateOf(2f)
        var state by mutableStateOf(AssistantState(prompt = Prompt.SavePhoto, promptId = 1L))
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                AssistantTheme(state.settings.preferences, null) {
                    Box(Modifier.requiredSize(width.dp, height.dp).testTag("viewport")) {
                        ConfirmationPanel(requireNotNull(state.prompt), state, actions::add)
                    }
                }
            }
        }
        val cases = listOf(
            Triple(Prompt.SavePhoto, "Hủy", "Lưu ảnh"),
            Triple(Prompt.ReplacePhoto, "Giữ ảnh", "Mở camera"),
            Triple(Prompt.AskPrevious, "Hủy", "Dùng ảnh trước"),
            Triple(Prompt.DisableGuide, "Giữ lại", "Tắt hướng dẫn"),
            Triple(Prompt.PortableVision(2_951_255_968L), "Để sau", "Tải về"),
            Triple(Prompt.SkipGuide, "Tiếp tục", "Bỏ qua"),
        )
        for ((w, h) in listOf(568 to 320, 320 to 568, 844 to 390, 390 to 844)) {
            for (font in listOf(2f, 1.35f, 1f)) {
                for ((prompt, cancel, confirm) in cases) {
                    rule.runOnIdle {
                        width = w
                        height = h
                        scale = font
                        state = state.copy(prompt = prompt, promptId = state.promptId + 1)
                    }
                    val viewport = rule.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
                    val targets = listOf(cancel, confirm).map { label ->
                        val button = rule.onNodeWithText(label).assertHasClickAction()
                        val rect = button.fetchSemanticsNode().boundsInRoot
                        assertTrue("$label at $w x $h / $font has bounds $rect in $viewport",
                            rect.height >= 48 && rect.width >= 48 && viewport.contains(rect.center))
                        button.assertIsDisplayed()
                        rect
                    }
                    assertTrue(!targets[0].overlaps(targets[1]))
                    rule.onNodeWithText(cancel).performClick()
                    assertEquals(Action.DismissPrompt(state.promptId), actions.last())
                    rule.onNodeWithText(confirm).performClick()
                    assertEquals(Action.Confirm(state.promptId), actions.last())
                }
            }
        }
    }
}
