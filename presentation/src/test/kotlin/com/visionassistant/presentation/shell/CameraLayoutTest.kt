package com.visionassistant.presentation.shell

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FeatureMenu
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.TurnInFlight
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.CameraLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

class CameraLayoutTest : ScreenContract() {
    @Test fun waitingHasOneVisualSignalAndKeepsCancellationInPlace() {
        host()
        val live = Workspace(FeatureMode.SCENE, feed = Feed.READY)
        val base = home.copy(page = Page.FEATURE, session = live)
        fun pulse() = rule.onNodeWithTag("workPulse", useUnmergedTree = true).assertIsDisplayed()
        render("starting", AssistantState())
        pulse()
        render("opening", base.copy(session = live.copy(feed = Feed.OPENING)))
        pulse()
        for (work in listOf(Operation.CAPTURING, Operation.INFERRING, Operation.ASKING)) {
            val active = if (work == Operation.ASKING) chat.copy(
                conversation = chat.conversation.copy(pending = TurnInFlight("Màu gì?", 500L))) else live
            render("processing-${work.name}", base.copy(session = active.copy(operation = work, operationId = 88)))
            pulse()
            rule.onNodeWithContentDescription("Dừng ", substring = true).assertIsDisplayed().assertIsEnabled().performClick()
            assertEquals(Action.StopOperation(88), events.last())
        }
        render("transcribe", base.copy(session = chat, playback = base.playback.copy(voice = Voice.FINISHING)))
        pulse()
        render("writing", base.copy(session = chat.copy(zoomed = true, saving = Saving.WRITING)))
        pulse()
        render("idle", base)
        rule.onNodeWithTag("workPulse", useUnmergedTree = true).assertDoesNotExist()
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun sixLiveViewfindersShareBoundsAtNonstandardSizesAndLargeType() {
        host()
        for ((width, height, font) in listOf(Triple(302,549,2f), Triple(353,721,1.55f), Triple(602,341,1.35f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            var first: androidx.compose.ui.geometry.Rect? = null
            for (mode in FeatureMode.entries) {
                val live = Workspace(mode, feed = Feed.READY)
                render("frame-${mode.name}", home.copy(page = Page.FEATURE, session = live, light = CameraLight.OFF))
                val frame = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
                val title = FeatureMenu.items.single { it.mode == mode }.title
                val heading = rule.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("centered title $mode at $width", frame.center.x, heading.center.x, 1f)
                assertTrue("heading overlaps camera", heading.bottom <= frame.top)
                assertTrue("frame width $mode at $width", frame.width >= .85f * width)
                assertTrue("frame height $mode at $height", frame.height >= .39f * height)
                if (first == null) first = frame
                else assertEquals("frame moved for $mode at $width", first, frame)
                rule.onNodeWithTag("rear-light").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            }
            render("settings-header", home.copy(page = Page.SETTINGS))
            val header = rule.onNodeWithText("Cài đặt").fetchSemanticsNode().boundsInRoot
            val canvas = rule.onNodeWithTag("canvas").fetchSemanticsNode().boundsInRoot
            assertEquals(canvas.center.x, header.center.x, 1f)
        }
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun theLightUsesOneCornerAndOnlyAppearsOnASupportedLiveCamera() {
        host()
        for ((width, height, font) in listOf(Triple(320, 420, 1.18f), Triple(320, 568, 2f),
                Triple(390, 844, 1f), Triple(568, 320, 1f), Triple(844, 390, 1.4f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            for (mode in FeatureMode.entries) {
                val live = Workspace(mode, feed = Feed.READY, bindGeneration = 11L)
                val ready = home.copy(page = Page.FEATURE, session = live, light = CameraLight.OFF)
                rule.runOnIdle { screen = ready }
                val control = rule.onNodeWithContentDescription("Đèn trợ sáng").assertIsDisplayed().assertIsOff()
                val switch = control.fetchSemanticsNode().boundsInRoot
                val lens = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
                val body = rule.onNodeWithTag("result").fetchSemanticsNode().boundsInRoot
                assertTrue(switch.width >= 48f && switch.height >= 48f)
                assertEquals(12f, lens.right - switch.right, 1f)
                assertEquals(12f, switch.top - lens.top, 1f)
                val gap = maxOf(switch.left - body.right, body.top - switch.bottom)
                assertTrue("Light covers $mode @ $width x $height", gap >= 0f)
                control.performClick()
                assertTrue(events.contains(Action.ChangeLight(11L, true)))
                rule.runOnIdle { screen = ready.copy(light = CameraLight.ON) }
                rule.onNodeWithTag("rear-light").assertIsOn()
                if (width == 390 && mode == FeatureMode.SCENE) checkScreen("light-on")
                rule.runOnIdle { screen = ready.copy(session = live.copy(lightBusy = true)) }
                rule.onNodeWithTag("rear-light").assertIsNotEnabled()
                rule.runOnIdle { screen = ready.copy(light = CameraLight.UNAVAILABLE) }
                rule.onNodeWithTag("rear-light").assertDoesNotExist()
            }
        }
        val frozen = Workspace(FeatureMode.SCENE, feed = Feed.READY, photoId = frame, output = "Cửa sổ")
        rule.runOnIdle { screen = home.copy(page = Page.FEATURE, light = CameraLight.ON, session = frozen) }
        rule.onNodeWithTag("rear-light").assertDoesNotExist()
        rule.runOnIdle { screen = home.copy(page = Page.FEATURE, light = CameraLight.ON, session = chat) }
        rule.onNodeWithTag("rear-light").assertDoesNotExist()
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun firstQuestionOccupiesTheSameSpaceWhileWaitingAndAfterTheAnswer() {
        host()
        val question = "Trên bàn có gì?"
        val pending = chat.copy(operation = Operation.ASKING, operationId = 1L, output = "",
            conversation = chat.conversation.copy(transcript = emptyList(), pending = TurnInFlight(question, 0)))
        val reply = chat.copy(conversation = chat.conversation.copy(
            transcript = listOf(ConversationTurn(1, question, "Trên bàn có một bình hoa."))))
        fun show(session: Workspace) = render("first", home.copy(page = Page.FEATURE, session = session))
        fun panel() = rule.onNodeWithTag("conversation").fetchSemanticsNode().boundsInRoot
        fun field() = rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        for ((width, height, font) in listOf(Triple(390, 844, 1f), Triple(320, 568, 2f), Triple(740, 360, 1.35f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            show(pending)
            val before = panel()
            val editor = field()
            val bubble = rule.onNodeWithText(question).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("empty space above the first bubble on $width", bubble.top - before.top < before.height / 3)
            rule.onNodeWithText("Đang trả lời…").assertIsDisplayed()
            show(reply)
            val after = panel()
            assertEquals(before.left, after.left, 1f)
            assertEquals(before.right, after.right, 1f)
            assertEquals(before.bottom, after.bottom, 1f)
            assertEquals(before.top, after.top, 8f)
            assertEquals("composer moved on $width", editor.bottom, field().bottom, 1f)
        }
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun sendingKeepsThePhotoAndPanelStationaryAndLongDraftsLeaveRoomForActions() {
        host()
        val question = "Ghế có màu gì?"
        val draft = "Đồvật".repeat(60)
        val pending = chat.copy(operation = Operation.ASKING, operationId = 8L,
            conversation = chat.conversation.copy(pending = TurnInFlight(question, 100L)))
        val replied = chat.copy(conversation = chat.conversation.copy(
            transcript = chat.conversation.transcript + ConversationTurn(4, question, "Ghế màu be.")))
        fun show(session: Workspace) = render("composer", home.copy(page = Page.FEATURE, session = session))
        fun rect(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        for ((width, height, font) in listOf(Triple(320, 568, 1f), Triple(390, 844, 1f),
            Triple(302, 549, 2f), Triple(568, 320, 1.35f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            show(pending)
            val panel = rect("conversation")
            val photo = rect("captured-image")
            show(replied)
            assertEquals("panel moved at $width", panel, rect("conversation"))
            assertEquals("photo moved at $width", photo, rect("captured-image"))
            show(replied.copy(draft = draft))
            val text = rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val clear = rule.onNodeWithContentDescription("Xóa câu hỏi").assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val send = rule.onNodeWithText("Gửi").assertIsEnabled().assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            val button = send.fetchSemanticsNode().boundsInRoot
            assertTrue("draft covers actions at $width", text.right <= clear.left && clear.right <= button.left)
            assertTrue("submit outside $panel at $width", button.right <= panel.right && button.bottom <= panel.bottom)
            send.performClick()
            assertEquals(Action.Submit, events.last())
            show(Workspace(FeatureMode.OBJECT_FINDER, feed = Feed.READY, draft = draft))
            rule.onNodeWithContentDescription("Xóa tên vật").assertIsDisplayed().assertWidthIsAtLeast(48.dp)
            rule.onNodeWithContentDescription("Tìm").assertIsEnabled().assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
            assertEquals(Action.Submit, events.last())
        }
    }

    @Test fun rendersAndroidAtThreePhoneSizes() {
        host()
        for ((width, height) in listOf(390 to 844, 320 to 568, 360 to 800)) {
            rule.runOnIdle { w = width; h = height }
            render("home", home)
            rule.onNodeWithContentDescription("Cài đặt").performClick()
            assertEquals(Action.Settings, events.last())
            render("settings", home.copy(page = Page.SETTINGS))
            render("start", AssistantState(setup = StartupState(ProvisionProgress(ProvisionStatus.DOWNLOADING, 64))))
            val bounds = mutableSetOf<String>()
            FeatureMode.entries.forEach { mode ->
                render(mode.routeKey, home.copy(page = Page.FEATURE, light = CameraLight.OFF, session = Workspace(mode, feed = Feed.READY)))
                val frame = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
                val pos = listOf(frame.left, frame.top, frame.width, frame.height).joinToString("\t")
                bounds += pos
                assertTrue(frame.width >= width * .77f)
                val gutter = when (width) { 320 -> 12f; 360 -> 14f; else -> 16f }
                assertEquals("camera margins at $width", width - 2 * gutter, frame.width, 1f)
                val guide = rule.onNodeWithTag("result").fetchSemanticsNode().boundsInRoot
                assertTrue("floating guide in $mode", guide.left > frame.left && guide.right < frame.right &&
                    guide.bottom < frame.bottom && guide.top > frame.top + .54f * frame.height)
                rule.onNodeWithContentDescription("Bước 1.", substring = true).assertIsDisplayed()
            }
            assertEquals(1, bounds.size)
            val qa = home.copy(page = Page.FEATURE, session = chat)
            render("chat", qa)
            val lens = rule.onNodeWithTag("captured-image").fetchSemanticsNode().boundsInRoot
            val panel = rule.onNodeWithTag("conversation").fetchSemanticsNode().boundsInRoot
            val chatLens = listOf(lens.left, lens.top, lens.width, lens.height).joinToString("\t")
            assertEquals("captured/live share a single viewport", bounds.single(), chatLens)
            assertTrue(panel.left > lens.left && panel.right < lens.right && panel.bottom < lens.bottom)
            assertTrue(panel.top > lens.top + .28f * lens.height)
            rule.onNodeWithContentDescription("Thu gọn hội thoại").performClick()
            assertEquals(Action.ToggleChat, events.last())
            render("fold", qa.copy(session = chat.copy(collapsed = true)))
            render("dark", qa.copy(
                settings = qa.settings.copy(
                    preferences = home.settings.preferences.copy(themeMode = ThemeMode.DARK),
                ),
            ))
            if (width != 390) {
                val answer = Workspace(FeatureMode.SCENE, feed = Feed.READY, photoId = frame,
                    output = "Một chiếc bàn gỗ nằm trước ghế sofa. Cửa sổ ở bên phải.")
                render("scene-result", qa.copy(session = answer))
                rule.onNodeWithContentDescription("Hỏi ảnh này").assertIsDisplayed().performClick()
                assertEquals(Action.AskThisImage, events.last())
                render("ask-scene", qa.copy(session = Workspace(FeatureMode.VQA, photoId = frame, feed = Feed.READY)))
            }
        }
        rule.runOnIdle { scale = 2f; w = 320; h = 568 }
        render("large-home", home)
        render("large-settings", home.copy(page = Page.SETTINGS))
        render("large-scene", home.copy(page = Page.FEATURE, session = Workspace(FeatureMode.SCENE, feed = Feed.READY)))
        render("large-chat", home.copy(page = Page.FEATURE, session = chat))
        rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed()
    }

    @Test fun largeTextPagesTheHintsWithoutTakingAPhotoOrChangingTheViewport() {
        host()
        rule.runOnIdle { w = 302; h = 420; scale = 2f }
        render("large-hints", home.copy(page = Page.FEATURE, light = CameraLight.OFF,
            session = Workspace(FeatureMode.SCENE, feed = Feed.READY)))
        val camera = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
        for (step in listOf(1, 2, 3)) {
            rule.onNodeWithContentDescription("Bước $step.", substring = true)
                .assertHasClickAction().assertHeightIsAtLeast(48.dp).performClick()
            assertEquals(camera, rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot)
        }
        rule.onNodeWithContentDescription("Bước 1. Hướng máy về phía trước.", substring = true).assertIsDisplayed()
        assertTrue(events.none { it == Action.Capture })
    }

    @Test fun smallAvailableWindowUsesSameFrameAndAccessibleTargets() {
        host()
        for ((width, height) in listOf(320 to 496, 360 to 592, 411 to 810)) {
            rule.runOnIdle { w = width; h = height }
            val bounds = mutableSetOf<androidx.compose.ui.geometry.Rect>()
            for (mode in FeatureMode.entries) {
                val s = Workspace(mode, feed = Feed.READY)
                render("insets-" + mode.routeKey, home.copy(page = Page.FEATURE, session = s))
                bounds.add(rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot)
                val controls = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes()
                assertTrue(controls.size >= 5)
                for (node in controls) {
                    val box = node.boundsInRoot
                    assertTrue("$width $mode control $box", box.width >= 48 && box.height >= 48)
                }
            }
            assertEquals(1, bounds.size)
            render("insets-chat", home.copy(page = Page.FEATURE, session = chat))
            rule.onNodeWithText(chat.output).assertIsDisplayed()
        }
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w920dp-h440dp-land-mdpi", application = android.app.Application::class)
    @Test fun landscapeStillOffersPhotoAndHistory() {
        host()
        rule.runOnIdle { w = 844; h = 390 }
        render("chat", home.copy(page = Page.FEATURE, session = chat))
        rule.onNodeWithText(chat.output).assertIsDisplayed()
        val view = rule.onNodeWithContentDescription("Xem toàn bộ ảnh").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val conversation = rule.onNodeWithTag("conversation").fetchSemanticsNode().boundsInRoot
        assertTrue("View photo belongs to the right of the history", view.left > conversation.right)
        for (mode in FeatureMode.entries) {
            render(mode.routeKey, home.copy(page = Page.FEATURE, session = Workspace(mode, feed = Feed.READY)))
            val image = rule.onNodeWithTag("viewfinder").fetchSemanticsNode().boundsInRoot
            val sheet = rule.onNodeWithTag("result").fetchSemanticsNode().boundsInRoot
            assertTrue("overlay at the left on landscape", sheet.right < image.right - image.width * .43f &&
                sheet.left > image.left && sheet.bottom < image.bottom)
        }
    }

    // The host must encompass all requiredSize surfaces, including the width of the landscape fixtures.
    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun actionsAtScrollEdgesRecoverFullSizeAndSmallLandscapeKeepsTheViewer() {
        host()
        val qa = home.copy(page = Page.FEATURE, session = chat)
        fun measure(tag: String, label: String, node: SemanticsNodeInteraction) {
            assertTrue("$w x $h scale=$scale $tag $label", node.isDisplayed())
            val lens = node.fetchSemanticsNode()
            val b = lens.boundsInRoot
            assertTrue("$w x $h $label $b", b.width >= 47.99f && b.height >= 47.99f &&
                b.width + .5f >= lens.size.width && b.height + .5f >= lens.size.height)
        }
        fun page(width: Int, height: Int, font: Float, state: AssistantState) {
            rule.runOnIdle {
                w = width
                h = height
                scale = font
                screen = state
            }
            rule.waitForIdle()
        }
        fun answer(tag: String, turn: Int, reduced: Boolean = false) {
            rule.onNodeWithTag("transcript").performScrollToIndex(2 * turn - 1 + if (reduced) 1 else 0)
            val label = "Nghe câu trả lời thứ $turn"
            val item = rule.onNodeWithContentDescription(label)
            measure(tag, label, item)
            item.performClick()
            assertEquals(Action.ReadAnswer(turn), events.last())
        }
        page(320,568,2f,home)
        measure("home", "Đọc biển báo", rule.onNodeWithText("Đọc biển báo").performScrollTo())
        for ((height, font, label) in listOf(Triple(640,1.3f,"Tương phản cao"),Triple(800,1f,"Quyền ứng dụng"))) {
            page(360,height,font,home.copy(page = Page.SETTINGS))
            measure("settings",label,rule.onNodeWithText(label).performScrollTo())
        }
        for ((width,height) in listOf(568 to 320,320 to 568,320 to 496,360 to 592,390 to 844,412 to 915,844 to 390)) {
            page(width,height,1f,qa)
            measure("chat","Xem toàn bộ ảnh",rule.onNodeWithContentDescription("Xem toàn bộ ảnh"))
            for (index in 1..3) answer("chat",index)
            if (width == 568) render("small-landscape", qa)
        }
        val many = (1..16).map { ConversationTurn(it, "Câu hỏi $it", "Câu trả lời $it") }
        page(390,844,1f,qa.copy(session = chat.copy(conversation = chat.conversation.copy(transcript = many, reducedContext = true))))
        for (index in listOf(1, 14, 15, 16)) answer("long",index,true)
        for ((width,height,font) in listOf(Triple(320,568,2f), Triple(390,844,1f),Triple(412,915,1f))) {
            val fail = chat.copy(
                notification = WorkspaceNotice.Message("Chưa nhận được kết quả."),
                noticeTone = Tone.ERROR,
                conversation = chat.conversation.copy(failedQuestion = "Đây là phòng nào?"),
                draft = "Bên trái có ai không?",
                output = "",
            )
            page(width,height,font,qa.copy(session = fail))
            answer("retry", 2)
        }
    }

}
