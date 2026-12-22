package com.visionassistant.presentation.shell

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.TurnInFlight
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationAndPhotoTest : ScreenContract() {
    @Test fun preservesBottomControlsAndSupportsMultipleTurns() {
        host()
        val qa = home.copy(page = Page.FEATURE, session = chat)
        render("empty", qa.copy(session = chat.copy(conversation = chat.conversation.copy(transcript = emptyList()), output = "")))
        rule.onNodeWithContentDescription("Câu hỏi về ảnh").performTextInput("Đây là gì?")
        assertEquals(Action.Edit("Đây là gì?"), events.last())
        val typed = chat.copy(draft = "Còn gì trên bàn?")
        render("typed", qa.copy(session = typed))
        rule.onNodeWithText("Gửi").performClick()
        assertEquals(Action.Submit, events.last())
        val pending = chat.copy(
            conversation = chat.conversation.copy(pending = TurnInFlight(typed.draft, 0L)),
            operation = Operation.ASKING,
            operationId = 5L,
        )
        render("asking", qa.copy(session = pending))
        rule.onNodeWithText(typed.draft).assertIsDisplayed()
        rule.onNodeWithContentDescription("Chụp lại").assertDoesNotExist()
        rule.onNodeWithContentDescription("Dừng trả lời").assertIsEnabled().performClick()
        assertEquals(Action.StopOperation(5L), events.last())
        rule.onNodeWithContentDescription("Nói câu hỏi").assertIsNotEnabled()
        val many = (1..14).map { ConversationTurn(it, "Câu hỏi $it", "Câu trả lời $it") } +
            listOf(ConversationTurn(15, "Ghế màu gì?", "Ghế có màu be nhạt."), chat.conversation.transcript.last().copy(turnIndex = 16))
        render("long-chat", qa.copy(session = chat.copy(conversation = chat.conversation.copy(transcript = many, reducedContext = true))))
        rule.onNodeWithText(chat.output).assertIsDisplayed()
        rule.onNodeWithTag("transcript").performScrollToIndex(0)
        rule.onNodeWithText("Câu hỏi 1").assertIsDisplayed()
        rule.onNodeWithTag("transcript").performScrollToIndex(31)
        rule.onNodeWithText(chat.output).assertIsDisplayed()
        rule.onNodeWithContentDescription("Chụp lại").performClick()
        assertEquals(Action.Capture, events.last())
        render("full-photo", qa.copy(session = chat.copy(zoomed = true)))
        rule.onNodeWithContentDescription("Đóng ảnh").performClick()
        assertEquals(Action.TogglePhoto, events.last())
        render("contrast", qa.copy(
            settings = qa.settings.copy(
                preferences = home.settings.preferences.copy(highContrast = true),
            ),
        ))
        render("voice", qa.copy(playback = qa.playback.copy(voice = Voice.LISTENING)))
        rule.onNodeWithContentDescription("Hủy thu âm").performClick()
        assertEquals(Action.CancelVoice, events.last())
        render("switch", qa.copy(setup = StartupState(ProvisionProgress(ProvisionStatus.DOWNLOADING, 33),
            switching = true)))
        render("retry-switch", qa.copy(setup = StartupState(ProvisionProgress(ProvisionStatus.NETWORK_ERROR),
            switching = true, canRestore = true)))
        rule.onNodeWithText("Quay lại bản đã cài").performClick()
        assertEquals(Action.KeepInstalled, events.last())

        for ((prompt, yes) in listOf(
            Prompt.ReplacePhoto to "Mở camera", Prompt.LeaveConversation to "Rời đi", Prompt.ReplaceDraft to "Nói",
            Prompt.PortableVision(2_951_255_968L) to "Tải về", Prompt.MobileData to "Tiếp tục",
        )) {
            rule.runOnIdle { screen = qa.copy(prompt = prompt) }
            rule.onNode(isDialog()).assertExists()
            rule.onNode(hasText(yes) and hasAnyAncestor(isDialog())).performClick()
            assertTrue(events.last() is Action.Confirm)
            rule.runOnIdle { screen = qa }
            rule.waitForIdle()
        }
    }

    @Test fun photoActionsRequirePixelsAndRecoverOnNewFrame() {
        val gate = CompletableDeferred<Unit>()
        host { source ->
            if (source === frame) {
                gate.await()
                throw OutOfMemoryError("Simulated bitmap allocation failure")
            }
            decodeFixture(source)
        }
        val viewport = home.copy(page = Page.FEATURE, session = chat.copy(zoomed = true))
        rule.runOnIdle { screen = viewport }
        fun noPhotoActions() {
            rule.onNodeWithTag("photo-viewport").assertDoesNotExist()
            rule.onNodeWithContentDescription("Lưu ảnh vào thiết bị").assertDoesNotExist()
            rule.onNodeWithContentDescription("Phóng to ảnh").assertDoesNotExist()
            rule.onNodeWithText("100%").assertDoesNotExist()
            rule.onNodeWithContentDescription("Đóng ảnh").assertIsEnabled()
        }
        rule.onNodeWithTag("photo-loading").assertIsDisplayed()
        noPhotoActions()
        checkScreen("open-pending")
        gate.complete(Unit)
        rule.waitUntil(5000) { rule.onAllNodesWithTag("photo-load-error").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        noPhotoActions()
        checkScreen("open-error")
        rule.onNodeWithContentDescription("Đóng ảnh").performClick()
        assertEquals(Action.TogglePhoto, events.last())
        rule.runOnIdle { screen = viewport.copy(session = chat) }
        rule.onNodeWithText("Phía trước ghế có một chiếc bàn gỗ.").assertExists()
        assertTrue(frame.isValid)
        val next = chat.copy(zoomed = true, photoId = photo(bitmap("desk")))
        render("open-recovered", viewport.copy(session = next))
        rule.onNodeWithTag("photo-load-error").assertDoesNotExist()
        rule.onNodeWithContentDescription("Lưu ảnh vào thiết bị").assertIsEnabled()
        rule.onNodeWithContentDescription("Phóng to ảnh").assertIsEnabled()
    }

    @Test fun pinchAlternativeDragAndShrinkUseTheSamePixelBounds() {
        host()
        val model = home.copy(
            page = Page.FEATURE,
            session = chat,
            settings = home.settings.copy(
                access = home.settings.access.copy(touchExploration = false),
            ),
        )
        render("before-viewer", model)
        val viewport = model.copy(session = chat.copy(zoomed = true))
        render("viewer", viewport)
        val surface = rule.onNodeWithTag("photo-viewport")
        rule.onNodeWithContentDescription("Lưu ảnh vào thiết bị").performClick()
        assertEquals(Action.SavePhoto, events.last())
        repeat(8) { rule.onNodeWithContentDescription("Phóng to ảnh").performClick() }
        rule.onNodeWithText("500%").assertExists()
        repeat(4) { surface.performTouchInput {
            swipe(start = androidx.compose.ui.geometry.Offset(20f, height * .48f),
                end = androidx.compose.ui.geometry.Offset(width - 12f, height * .48f), durationMillis = 330)
        } }
        render("pan", viewport)
        rule.onNodeWithContentDescription("Xem phần bên trái").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Xem phần bên phải").assertIsEnabled()
        repeat(5) { rule.onNodeWithContentDescription("Thu nhỏ ảnh").performClick() }
        render("unpan", viewport)
        rule.onNodeWithText("250%").assertExists()
        rule.onNodeWithContentDescription("Xem phần bên phải").performClick()
        rule.onNodeWithContentDescription("Xem phần bên trái").assertIsEnabled()
        rule.onNodeWithContentDescription("Đặt lại kích thước và vị trí ảnh").performClick()
        render("normal", viewport)
        rule.onNodeWithText("100%").assertExists()
        rule.onNodeWithContentDescription("Xem phần bên trái").assertDoesNotExist()
        surface.performTouchInput { doubleClick() }
        rule.onNodeWithText("200%").assertExists()
        render("saved", viewport.copy(session = chat.copy(zoomed = true, saving = Saving.SAVED)))
        rule.onNodeWithText("Đã lưu ảnh.").assertIsDisplayed()
        render("save-failed", viewport.copy(session = chat.copy(zoomed = true, saving = Saving.FAILED)))
        rule.onNodeWithContentDescription("Thử lưu lại").performClick()
        assertEquals(Action.SavePhoto, events.last())
        render("reader-photo", viewport.copy(settings = viewport.settings.copy(access = home.settings.access)))
        surface.performTouchInput { doubleClick() }
        rule.onNodeWithText("200%").assertExists()
        val actions = surface.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertTrue(actions.any { it.label == "Xem phần bên phải" })
    }

    @Test fun resizeHoldsAnOlderTurnAndFollowsAReplacedHistoryWindow() {
        host()
        fun turn(i: Int) = ConversationTurn(i, "Câu hỏi $i", "Trả lời lượt $i")
        val history = chat.copy(
            conversation = chat.conversation.copy(transcript = (1..18).map(::turn)),
            output = "Trả lời lượt 18",
        )
        val model = home.copy(page = Page.FEATURE, session = history)
        rule.runOnIdle { screen = model }
        awaitPhoto()
        rule.onNodeWithText(history.output).assertIsDisplayed()
        rule.onNodeWithTag("transcript").performScrollToIndex(4)
        rule.onNodeWithText("Câu hỏi 3").assertIsDisplayed()
        rule.runOnIdle { screen = model.copy(session = history.copy(panelPosition = 1f)) }
        rule.onNodeWithText("Câu hỏi 3").assertIsDisplayed()
        rule.onNodeWithText(history.output).assertDoesNotExist()
        val next = history.copy(
            conversation = history.conversation.copy(transcript = (2..19).map(::turn)),
            output = "Trả lời lượt 19",
            panelPosition = 1f,
        )
        rule.runOnIdle { screen = model.copy(session = next) }
        rule.onNodeWithText(next.output).assertIsDisplayed()
        rule.runOnIdle { screen = model.copy(session = next.copy(panelPosition = 0f)) }
        rule.onNodeWithText(next.output).assertIsDisplayed()
        rule.onNodeWithContentDescription("Nghe câu trả lời thứ 19").performClick()
        assertEquals(Action.ReadAnswer(19), events.last())
    }

    @Test fun resizeIsDifferentFromFoldingAndDoesNotMoveCameraOrDock() {
        host()
        val model = home.copy(page = Page.FEATURE, session = chat)
        render("expanded", model)
        fun area(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val canvas = area("captured-image")
        val initial = area("conversation")
        val button = rule.onNodeWithContentDescription("Chụp lại").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("resize-panel").performTouchInput {
            swipe(center, center.copy(y = center.y - 127f), durationMillis = 290)
        }
        val value = (events.last() as Action.ResizePanel).fraction
        assertTrue(value > 0)
        val raised = model.copy(session = chat.copy(panelPosition = value))
        render("resized", raised)
        assertTrue(area("conversation").height > initial.height)
        assertEquals(canvas, area("captured-image"))
        assertEquals(button, rule.onNodeWithContentDescription("Chụp lại").fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithTag("resize-panel").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        assertEquals(Action.ResizePanel(1f), events.last())
        render("resized-max", model.copy(session = chat.copy(panelPosition = 1f)))
        val photoAction = rule.onNodeWithContentDescription("Xem toàn bộ ảnh").fetchSemanticsNode()
        assertTrue(area("conversation").top >= photoAction.boundsInRoot.bottom)
        rule.onNodeWithContentDescription("Nghe câu trả lời thứ 3").performClick()
        assertEquals(Action.ReadAnswer(3), events.last())
        rule.onNodeWithContentDescription("Thu gọn hội thoại").performClick()
        assertEquals(Action.ToggleChat, events.last())
        render("collapsed", model.copy(session = chat.copy(collapsed = true, panelPosition = value)))
        rule.onNodeWithTag("resize-panel").assertDoesNotExist()
        rule.onNodeWithContentDescription("Mở hội thoại").assertIsDisplayed()
        render("mic", model.copy(playback = model.playback.copy(voice = Voice.LISTENING)))
        rule.onNodeWithContentDescription("Xem toàn bộ ảnh").assertDoesNotExist()
        rule.onNodeWithContentDescription("Hủy thu âm").assertIsDisplayed()
        rule.onNodeWithContentDescription("Kết thúc thu âm").assertIsDisplayed()
    }

    @Test fun resultRailsFollowRealTextAndLeaveNoBlankSheet() {
        host()
        fun area(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val scene = "Bên trái có một chiếc ghế sofa. Phía trước là bàn gỗ, trên bàn có một bình hoa."
        val cases = listOf("scene" to scene, "single" to "Cấm đi ngược chiều.", "long" to (scene+"\n").repeat(19).trim())
        for ((width, height, font) in listOf(Triple(390,844,1f), Triple(320,568,1f), Triple(320,568,2f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            for ((key, text) in cases) {
                val workspace = Workspace(FeatureMode.SCENE, feed = Feed.READY, photoId = frame, output = text)
                fun model(level: Float) = home.copy(page = Page.FEATURE, session = workspace.copy(panelPosition = level))
                render("panel-$key-$font", model(1f))
                val photo = area("result-image")
                val button = rule.onNodeWithContentDescription("Chụp lại").fetchSemanticsNode().boundsInRoot
                val full = area("result")
                for (level in listOf(1f, 0f, .5f, 1f)) {
                    rule.runOnIdle { screen = model(level) }
                    rule.waitForIdle()
                    val card = area("result")
                    val rail = rule.onAllNodesWithTag("resize-panel").fetchSemanticsNodes().singleOrNull()?.boundsInRoot
                    val output = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                    val top = output.top - (rail?.bottom ?: card.top)
                    val bottom = card.bottom - output.bottom
                    val inset = (rail?.top ?: card.top) - card.top
                    val row = listOf(width, height, font, key, level, card.height, output.height, rail?.height ?: 0f,
                        inset, top, bottom).joinToString("\t")
                    assertEquals(photo, area("result-image"))
                    assertEquals(button, rule.onNodeWithContentDescription("Chụp lại").fetchSemanticsNode().boundsInRoot)
                    assertEquals(full.bottom, card.bottom, 1f)
                    assertTrue(row, card.height <= full.height + 1f && top in -1f..15f && bottom in -1f..15f)
                    assertTrue(row, output.height >= 20f * font)
                    if (rail != null) assertTrue(row, inset in 0f..8f && rail.height >= 47.99f)
                    if (key == "long") {
                        assertTrue(row, rail != null)
                        if (level == 0f) assertTrue(row, card.height < full.height)
                    }
                    if (width == 390 && key == "single") assertTrue(row, rail == null)
                }
            }
        }
    }

}
