package com.visionassistant.application.mode.vqa.control

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ConversationTest {
    @Test
    fun onlySuccessfulTurnsCanExtendTheSamePrefix() = runTest {
        with(Scenario(this, timing = SessionTimingPolicy(vqaMaxRetainedTurnsBeforeCompact = 2))) {
            photo()
            val anchor = requireNotNull(retainedFrame)
            assertFalse(state.previewWanted)
            ask("Đây là gì?")
            ask("Có màu gì?")
            assertEquals(2, session.conversation.transcript.size)
            assertEquals(listOf("Có màu gì?"), vlm.continued)
            assertEquals(1, vlm.full.size)
            assertTrue(session.conversation.reducedContext)
            ask("Nằm ở đâu?")
            assertEquals(3, session.conversation.transcript.size)
            val (frame, prompt) = vlm.full.last()
            assertEquals(anchor.frameSeq, frame)
            assertFalse(prompt.contains("Đây là gì?"))
            assertTrue(prompt.contains("Có màu gì?"))
            assertTrue(prompt.contains("Nằm ở đâu?"))
            assertEquals(2, vlm.full.size)
            send(Action.ToggleChat)
            assertTrue(session.collapsed)
            send(Action.TogglePhoto, Action.Back)
            assertTrue(session.chatVisible && !session.zoomed)
            assertSame(anchor, retainedFrame)
            send(Action.Back)
            assertSame(Prompt.LeaveConversation, state.prompt)
            send(Action.Dismiss)
            assertSame(anchor, retainedFrame)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertEquals(Page.HOME, state.page)
            assertTrue(anchor.isWiped && anchor.rgbBytes.all { it == 0.toByte() })
            assertNull(state.session)
        }
    }

    @Test
    fun retakeIsTransactionalAcrossRejectionAndCancellation() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Ảnh có gì?")
            send(Action.Edit("Câu đang gõ"))
            val original = requireNotNull(retainedFrame)
            val turns = session.conversation.transcript
            send(Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.Confirm(state.promptId))
            assertTrue(state.previewWanted)
            feed()
            camera.quality = IqaIssue.LOW_DETAIL
            send(Action.Capture)
            assertTrue(camera.delivered.last().isWiped)
            assertFalse(original.isWiped)
            assertSame(original, retainedFrame)
            assertEquals(turns, session.conversation.transcript)
            assertEquals("Câu đang gõ", session.draft)
            assertTrue(session.chatVisible)
            send(Action.Capture)
            send(Action.Confirm(state.promptId), Action.Back)
            assertSame(original, retainedFrame)
            assertEquals(turns, session.conversation.transcript)
            camera.quality = IqaIssue.OK_VALID
            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            send(Action.Capture)
            assertTrue(original.isWiped)
            assertNotSame(original, retainedFrame)
            assertTrue(session.conversation.transcript.isEmpty() && session.draft.isBlank())
            ask("Vật mới là gì?")
            assertTrue(vlm.continued.isEmpty())
            assertEquals(2, vlm.full.size)
            assertFalse(vlm.full.last().second.contains("Ảnh có gì?"))
        }
    }

    @Test
    fun backgroundDuringContinuationKeepsDraftAndAnchorAndEvictsOnlyGraphs() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Đây là gì?")
            val old = requireNotNull(retainedFrame)
            vlm.delayMs = 500
            ask("Còn gì nữa?")
            assertTrue(session.busy)
            controller.background()
            controller.trimMemory()
            pass(700)
            assertEquals(1, voice.releases)
            assertFalse(vlm.isLoaded)
            assertFalse(session.busy)
            assertNull(session.conversation.pending)
            assertTrue(old.isUsable)
            assertEquals("Còn gì nữa?", session.draft)
            assertEquals(1, session.conversation.transcript.size)
            controller.foreground(Scenario.access)
            send(Action.Submit)
            pass(500)
            assertEquals(2, session.conversation.transcript.size)
            assertEquals(2, vlm.full.size)
            assertTrue(vlm.full.last().second.contains("Đây là gì?"))
            controller.dispose()
            assertTrue(old.isWiped)
        }
    }

    @Test
    fun oldFrameEventCannotStealNewAnchor() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.VQA)
            val generation = session.bindGeneration
            camera.captureWait = 300
            send(Action.Capture)
            feed(Feed.FAILED)
            pass(350)
            assertFalse(session.busy || session.hasPhoto)
            send(Action.RestartCamera)
            feed()
            send(Action.CameraState(generation, Feed.FAILED))
            assertEquals(Feed.READY, session.feed)
            send(Action.Capture)
            pass(350)
            assertTrue(session.chatVisible)
            assertEquals(1, camera.delivered.size)
        }
    }

    @Test
    fun deadlineDoesNotPermitAnotherGraphWhileNativeIsDraining() = runTest {
        val timing = SessionTimingPolicy(singleShotHardTimeoutMs = 300, generationStartAllowanceMs = 0L,
            generationPerTokenAllowanceMs = 0L)
        with(Scenario(this, timing = timing)) {
            photo()
            vlm.delayMs = 900
            vlm.nonCooperative = true
            ask("Vật gì?")
            pass(301)
            assertFalse(session.busy)
            assertTrue(session.notice.contains("thời gian"))
            assertTrue(session.conversation.transcript.isEmpty())
            assertEquals("Vật gì?", session.draft)
            send(Action.Submit)
            assertEquals(1, vlm.full.size)
            assertTrue(session.notice.contains("tác vụ cũ"))
            pass(700)
            assertTrue(session.conversation.transcript.isEmpty())
            assertFalse(vlm.isLoaded)
            vlm.delayMs = 0
            send(Action.Submit)
            assertEquals(1, session.conversation.transcript.size)
            assertEquals(2, vlm.full.size)
        }
    }

    @Test
    fun userCanDraftTheNextQuestionWithoutModifyingPendingContent() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.delayMs = 350
            ask("Có ghế không?")
            assertEquals("Có ghế không?", session.conversation.pending?.question)
            assertEquals("", session.draft)
            send(Action.Edit("Ghế màu gì?"))
            pass(351)
            assertEquals("Có ghế không?", session.conversation.transcript.single().userQuestion)
            assertEquals("Ghế màu gì?", session.draft)
            vlm.failing = true
            send(Action.Submit, Action.Edit("Nội dung khác"))
            pass(351)
            assertEquals("Nội dung khác", session.draft)
            assertEquals(1, session.conversation.transcript.size)
        }
    }

    @Test
    fun incompleteGenerationIsVisibleRetainedInHistoryAndResetsKvCache() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Trong ảnh có gì?")
            vlm.lastGenerationTruncated = true
            vlm.reply = "Màu x"
            ask("Màu gì?")
            assertTrue(session.conversation.transcript.last().assistantAnswer.contains("chưa đầy đủ"))
            assertEquals("", session.draft)
            vlm.lastGenerationTruncated = false
            vlm.reply = "Màu xanh"
            ask("Chi tiết hơn?")
            assertEquals(3, session.conversation.transcript.size)
            assertEquals(2, vlm.full.size)
            assertTrue(vlm.full.last().second.contains("Màu x"))
            assertTrue(vlm.full.last().second.contains("Trong ảnh có gì?"))
        }
    }

    @Test
    fun incompleteAnswersKeepTheirWarningEvenWhenTheNextAnswerSucceeds() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.lastGenerationTruncated = true
            vlm.reply = "Một phần"
            ask("Có gì?")
            assertEquals(setOf(1), session.conversation.warningTurns)
            vlm.lastGenerationTruncated = false
            vlm.reply = "Có một chiếc ghế."
            ask("Có ghế không?")
            assertEquals(Tone.NORMAL, session.noticeTone)
            assertEquals(setOf(1), session.conversation.warningTurns)
            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            send(Action.Capture)
            assertTrue(session.conversation.warningTurns.isEmpty())
            assertTrue(session.conversation.transcript.isEmpty())
        }
    }

    @Test
    fun clearingFailedDraftRestoresLatestAnswerWithNoFailedTextInHistory() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.reply = "Bên phải."
            ask("Cốc ở đâu?")
            vlm.reply = ""
            ask("Câu thứ hai")
            assertEquals("Câu thứ hai", session.draft)
            send(Action.Edit(""))
            assertTrue(session.canReadResult)
            assertEquals("Bên phải.", session.replayText)
            voice.spoken.clear()
            send(Action.ToggleSpeech)
            assertEquals("Bên phải.", voice.spoken.last())
            assertEquals(1, session.conversation.transcript.size)
        }
    }
}
