package com.visionassistant.presentation.shell

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ReaderCue
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.domain.task.FeatureMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenInteractionTest : ScreenContract() {
    @Test fun livePromptsKeepTheirOwnChoiceLabelsAndGeneration() {
        host()
        val prompts = listOf(
            Triple(Prompt.SkipGuide, "Bỏ qua hướng dẫn?", "Tiếp tục" to "Bỏ qua"),
            Triple(Prompt.LeaveResult, "Ảnh và kết quả hiện tại sẽ bị xóa.", "Ở lại" to "Rời đi"),
            Triple(Prompt.LeaveDraft, "Tên vật bạn vừa nhập sẽ bị xóa.", "Ở lại" to "Rời đi"),
            Triple(Prompt.LeaveConversation, "Ảnh và cuộc trò chuyện hiện tại sẽ bị xóa.", "Ở lại" to "Rời đi"),
        )
        for ((index, values) in prompts.withIndex()) {
            val (prompt, words, labels) = values
            val id = index.toLong()+21
            rule.runOnIdle { screen = guided(chat).copy(prompt = prompt, promptId = id) }
            rule.onNodeWithText(words).assertIsDisplayed()
            val cue = events.filterIsInstance<Action.PromptVisible>().last { it.id == id }
            assertTrue(cue.words.contains(words))
            assertTrue(cue.words.endsWith("Chọn ${labels.first} hoặc ${labels.second}."))
            val dialog = hasAnyAncestor(isDialog())
            rule.onNode(dialog and hasText(labels.first)).assertHasClickAction().performClick()
            assertEquals(Action.DismissPrompt(id), events.last())
            rule.onNode(dialog and hasText(labels.second)).assertHasClickAction().performClick()
            assertEquals(Action.Confirm(id), events.last())
        }
    }

    @Test fun replacementPromptExposesTwoClearActionsAndNoTurnCount() {
        host()
        rule.runOnIdle {
            screen = home.copy(page = Page.FEATURE, session = chat, prompt = Prompt.ReplacePhoto)
        }
        rule.onNodeWithText("Chụp ảnh mới?").assertExists()
        rule.onNodeWithText("Ảnh và cuộc trò chuyện hiện tại sẽ bị xóa khi chụp thành công.").assertExists()
        rule.onNodeWithText("Giữ ảnh").performClick()
        assertEquals(Action.DismissPrompt(screen.promptId), events.last())
        rule.onNodeWithText("Mở camera").performClick()
        assertTrue(events.last() is Action.Confirm)
    }

    @Test fun actionMenuAndLongPressUseLiveControlsOnly() {
        host()
        fun actions(name: String, model: AssistantState, command: Action, forbidden: String = "") {
            rule.runOnIdle { screen = model }
            rule.waitForIdle()
            val title = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
            val menu = title.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            val labels = menu.map { it.label }
            assertEquals(labels.distinct(), labels)
            if (forbidden.isNotEmpty()) assertTrue(labels.none { it.startsWith(forbidden) })
            rule.runOnIdle {
                events.clear()
                for (item in menu) assertTrue(item.action())
                assertTrue("$name $events", command in events)
            }
        }
        for (mode in FeatureMode.entries) {
            val finder = mode == FeatureMode.OBJECT_FINDER
            val s = Workspace(mode, feed = Feed.READY)
            val active = home.copy(page = Page.FEATURE, session = s)
            actions(mode.name, active, if (finder) Action.Record else Action.Capture)
            actions(mode.name + "_blocked", active.copy(
                settings = active.settings.copy(
                    access = active.settings.access.copy(camera = Access.BLOCKED),
                ),
            ),
                Action.Permission(Sensor.CAMERA), "Chụp")
            val busy = s.copy(operation = Operation.CAPTURING, operationId = 42L)
            actions(mode.name + "_busy", active.copy(session = busy), Action.StopOperation(42L), "Chụp")
        }
        val reading = home.copy(page = Page.FEATURE, session = chat.copy(draft = "Cửa sổ ở đâu?"))
        actions("draft", reading, Action.Submit, "Chụp")
        actions("recording", reading.copy(playback = reading.playback.copy(voice = Voice.LISTENING)), Action.FinishVoice, "Chụp")
        actions("finishing", reading.copy(playback = reading.playback.copy(voice = Voice.FINISHING)), Action.CancelVoice, "Kết thúc")
        actions("help", reading, Action.HearInstructions)
        actions("settings", reading, Action.Settings)
        fun hold(description: String, expected: Action) {
            val node = rule.onNodeWithContentDescription(description)
            node.assertIsDisplayed()
            val have = node.fetchSemanticsNode().config[SemanticsActions.OnLongClick]
            assertTrue(!have.label.isNullOrBlank())
            events.clear()
            node.performSemanticsAction(SemanticsActions.OnLongClick)
            assertEquals(listOf(expected), events.filterNot { it is Action.GuideLayout })
        }
        hold("Tự đọc kết quả", Action.Settings)
        hold("Nghe câu hỏi đang soạn", Action.HearInstructions)
        hold("Nghe câu trả lời thứ 3", Action.ReadAnswer(3, includeQuestion = true))
        rule.runOnIdle { screen = home.copy(page = Page.SETTINGS) }
        rule.waitForIdle()
        rule.onNodeWithText("Phím âm lượng").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(events.contains(Action.ToggleVolumeShortcuts))
    }

    @Test fun aRealLongTouchNeverAlsoTogglesAutomaticReadingOrSpeaksTheWrongText() {
        host()
        rule.runOnIdle {
            screen = home.copy(
                page = Page.FEATURE,
                settings = home.settings.copy(
                    access = home.settings.access.copy(touchExploration = false),
                ),
                session = Workspace(FeatureMode.SCENE, feed = Feed.READY),
            )
        }
        rule.waitForIdle()
        events.clear()
        rule.onNodeWithContentDescription("Tự đọc kết quả").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals(listOf(Action.Settings), events)
        events.clear()
        rule.onNodeWithContentDescription("Nghe lại hướng dẫn").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals(listOf(Action.HearInstructions), events)
    }

    @Test fun aBriefAnnouncementLeavesTheSpeakerAvailableForTheDraft() {
        host()
        rule.runOnIdle {
            screen = home.copy(
                page = Page.FEATURE,
                session = chat.copy(draft = "Trên bàn có gì?"),
                playback = home.playback.copy(speaking = true, speechPurpose = SpeechPurpose.FEEDBACK),
            )
        }
        rule.onNodeWithContentDescription("Dừng đọc").assertDoesNotExist()
        events.clear()
        rule.onNodeWithContentDescription("Nghe câu hỏi đang soạn").assertIsDisplayed().performClick()
        assertEquals(listOf(Action.ToggleSpeech), events.filterIsInstance<Action.Playback>())
    }

    @Test fun releasingTheSpeakerAfterTheLabelChangesDoesNotSendAnotherClick() {
        host()
        for (mode in FeatureMode.entries) {
            rule.runOnIdle {
                screen = home.copy(
                    page = Page.FEATURE,
                    settings = home.settings.copy(access = home.settings.access.copy(touchExploration = false)),
                    session = Workspace(mode, feed = Feed.READY),
                )
            }
            rule.waitForIdle()
            events.clear()
            val speaker = rule.onNodeWithContentDescription("Nghe lại hướng dẫn")
            speaker.performTouchInput { down(center) }
            rule.mainClock.advanceTimeBy(900L)
            rule.runOnIdle {
                assertEquals(mode.name, listOf(Action.HearInstructions), events.filterIsInstance<Action.Playback>())
                screen = screen.copy(playback = screen.playback.copy(speaking = true, speechPurpose = SpeechPurpose.FEATURE))
            }
            val stop = rule.onNodeWithContentDescription("Dừng đọc").assertIsDisplayed()
            stop.performTouchInput { up() }
            rule.waitForIdle()
            assertEquals(mode.name, listOf(Action.HearInstructions), events.filterIsInstance<Action.Playback>())
            stop.performTouchInput { click() }
            rule.waitForIdle()
            assertEquals(mode.name, listOf(Action.HearInstructions, Action.ToggleSpeech), events.filterIsInstance<Action.Playback>())
        }
    }

    @Test fun theReaderCanResumeTheSameSearchAtTheOriginalSpeakerWithoutASecondVoice() {
        host()
        val find = home.copy(page = Page.FEATURE, session = Workspace(
            FeatureMode.OBJECT_FINDER, feed = Feed.READY, operation = Operation.FINDING,
        ))
        val words = "Đã tạm dừng tìm. Nghe xong, chạm đúp để tiếp tục."
        rule.runOnIdle { screen = find }
        val before = rule.onNodeWithContentDescription("Nghe trạng thái tìm vật").fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            screen = find.copy(playback = find.playback.copy(readerCue = ReaderCue(7, words, holdsSearch = true)))
        }
        rule.waitForIdle()
        rule.onNodeWithText("Đã tạm dừng tìm").assertIsDisplayed()
        val resume = rule.onNodeWithContentDescription("Tiếp tục tìm").assertIsDisplayed().assertIsEnabled()
        val node = resume.fetchSemanticsNode()
        assertEquals(before.center, node.boundsInRoot.center)
        assertEquals(words, node.config[SemanticsProperties.StateDescription])
        assertNull(node.config.getOrNull(SemanticsActions.OnLongClick))
        rule.onNodeWithContentDescription("Dừng tìm").assertIsEnabled()
        events.clear()
        resume.performClick()
        assertEquals(listOf(Action.ToggleSpeech), events.filterIsInstance<Action.Playback>())
    }

    @Test fun dialogSpeakerIsASeparateTouchTargetWithOnlyTheCurrentDecision() {
        host()
        val view = home.copy(page = Page.FEATURE, session = chat, prompt = Prompt.ReplacePhoto, promptId = 97)
        rule.runOnIdle { screen = view.copy(
            settings = view.settings.copy(
                access = view.settings.access.copy(touchExploration = false),
            ),
        ) }
        val button = rule.onNodeWithContentDescription("Nghe lại thông báo").assertIsDisplayed()
        button.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        val cue = events.last() as Action.PromptVisible
        assertTrue(cue.manual && cue.id == 97L && cue.words.contains("Chọn Giữ ảnh hoặc Mở camera."))
        rule.runOnIdle { screen = view.copy(
            settings = view.settings.copy(
                access = view.settings.access.copy(touchExploration = true),
            ),
        ) }
        rule.onNodeWithContentDescription("Nghe lại thông báo").assertDoesNotExist()
        rule.onNodeWithText("Giữ ảnh").assertHasClickAction()
    }
}
