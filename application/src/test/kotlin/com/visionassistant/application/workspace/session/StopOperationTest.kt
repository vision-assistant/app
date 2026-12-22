package com.visionassistant.application.workspace.session

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StopOperationTest {
    private fun Scenario.retake() {
        send(Action.Capture)
        assertEquals(Prompt.ReplacePhoto, state.prompt)
        send(Action.Confirm(state.promptId))
        feed()
        send(Action.Capture)
    }

    @Test fun staleStopCannotCancelNextShot() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            camera.captureWait = 500
            send(Action.Capture)
            val stop = Action.StopOperation(session.operationId)
            assertTrue(stop.id > 0)
            assertEquals(Operation.CAPTURING, session.operation)
            send(stop, stop)
            assertFalse(session.busy)
            assertTrue(session.requiresPreview)
            send(Action.Capture)
            assertNotEquals(stop.id, session.operationId)
            send(stop)
            pass(550)
            assertTrue(session.resultPhotoVisible)
            assertEquals(1, camera.delivered.size)
        }
    }

    @Test fun stopDuringTorchRetryClosesRejectedFrameAndLight() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            send(Action.Capture)
            assertTrue(camera.torch)
            send(Action.StopOperation(session.operationId))
            pass(1000)
            assertFalse(camera.torch)
            assertFalse(camera.delivered.single().isUsable)
            assertFalse(session.hasPhoto)
            assertFalse(session.busy)
        }
    }

    @Test fun stopBeforeANewPhotoKeepsThePreviousChat() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Trong ảnh có gì?")
            val before = session
            camera.captureWait = 500
            retake()
            send(Action.StopOperation(session.operationId))
            pass(600)
            assertTrue(session.chatVisible)
            assertSame(before.photoId, session.photoId)
            assertSame(before.photoId?.let(controller.photos::resolve), retainedFrame)
            assertEquals(before.conversation.transcript, session.conversation.transcript)
            assertTrue(session.notice.contains("Vẫn giữ ảnh"))
            assertEquals(1, camera.delivered.size)
        }
    }

    @Test fun acceptedReplacementCannotResurrectAPhotoOrAnnounceLateResults() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            val old = requireNotNull(retainedFrame)
            vlm.nonCooperative = true
            vlm.delayMs = 900
            retake()
            assertFalse(old.isUsable)
            assertEquals(Operation.INFERRING, session.operation)
            val spoken = voice.spoken.toList()
            send(Action.StopOperation(session.operationId))
            assertTrue(session.requiresPreview)
            assertFalse(session.busy)
            pass(1000)
            assertTrue(camera.delivered.all { !it.isUsable })
            assertFalse(session.hasPhoto)
            assertTrue(session.output.isEmpty())
            assertEquals(spoken + "Đã dừng xử lý.", voice.spoken)
        }
    }

    @Test fun stopReplyRebuildsOnlyCommittedHistoryAndRestoresQuestion() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Trong ảnh có gì?")
            val before = session
            vlm.delayMs = 1000
            vlm.nonCooperative = true
            ask("Cái cốc màu gì?")
            assertEquals(Operation.ASKING, session.operation)
            val stop = Action.StopOperation(session.operationId)
            send(stop)
            pass(1500)
            assertSame(before.photoId, session.photoId)
            assertSame(before.photoId?.let(controller.photos::resolve), retainedFrame)
            assertTrue(session.chatVisible)
            assertEquals(before.conversation.transcript, session.conversation.transcript)
            assertEquals("Cái cốc màu gì?", session.draft)
            assertNull(session.conversation.pending)
            assertNull(session.conversation.failedQuestion)
            assertFalse(vlm.isKvCacheClean)
            send(Action.Submit)
            send(stop)
            pass(1500)
            assertEquals(2, session.conversation.transcript.size)
            assertEquals(2, vlm.full.size)
            assertEquals(1, vlm.continued.size)
        }
    }

    @Test fun typingAnotherQuestionIsNeverOverwrittenByStopOrRetry() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.delayMs = 900
            ask("Có mấy cái ghế?")
            send(Action.Edit("Bên trái còn gì?"), Action.StopOperation(session.operationId))
            assertEquals("Bên trái còn gì?", session.draft)
            assertEquals("Có mấy cái ghế?", session.conversation.failedQuestion)
            send(Action.RetryFailedQuestion)
            pass(1000)
            assertEquals("Bên trái còn gì?", session.draft)
            assertNull(session.conversation.failedQuestion)
            assertEquals(1, session.conversation.transcript.size)
        }
    }

    @Test fun finderIsIndependentOfOneShotCancellation() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            assertTrue(session.following)
            send(Action.StopOperation(session.operationId))
            assertTrue(session.following)
            send(Action.StopFinding)
            assertFalse(session.following)
        }
    }
}
