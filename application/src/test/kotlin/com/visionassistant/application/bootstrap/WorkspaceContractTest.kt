package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WorkspaceContractTest {
    @Test fun currencyPhotoSurvivesRotationAndUsesAnExactEvidencePrompt() = runTest {
        with(Scenario(this)) {
            currencyHead = BanknoteHead.VND_LEXICAL
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            val original = requireNotNull(retainedFrame)
            val evidence = session.evidence as CurrencyResult
            assertEquals(10_000L, evidence.totalConfirmedVnd)
            controller.background(changingConfiguration = true)
            controller.foreground(Scenario.access)
            send(Action.AskThisImage)
            assertSame(original, retainedFrame)
            assertSame(evidence, session.evidence)
            assertEquals(FeatureMode.VQA, session.mode)
            ask("Bao nhiêu tiền?")
            val expected = "Thông tin nhận diện trước đó trên ảnh này: Ước tính 10.000 đồng. 1 tờ 10.000 đồng. " +
                "Chỉ ước tính mệnh giá tiền Việt, không xác thực tiền thật giả.\nHỏi Bao nhiêu tiền?"
            assertEquals(original.frameSeq to expected, vlm.full.single())
            assertEquals(listOf(original.frameSeq), detectors.tallied)
            assertSame(original, camera.delivered.single())
            assertTrue(original.isUsable)
            controller.dispose()
            assertTrue(original.isWiped)
        }
    }

    @Test fun signPromptsPreserveEvidenceAndPunctuationExactly() = runTest {
        for (standard in listOf(false, true)) with(Scenario(this)) {
            if (!standard) {
                detectors.signs = emptyList()
                vlm.reply = "Thư viện mở cửa lúc tám giờ."
            }
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            val original = requireNotNull(retainedFrame)
            send(Action.AskThisImage)
            ask("Biển ghi gì?")
            val evidence = if (standard) "Dừng lại." else "Nội dung trên ảnh: Thư viện mở cửa lúc tám giờ."
            assertEquals(original.frameSeq to "Thông tin nhận diện trước đó trên ảnh này: $evidence\nHỏi Biển ghi gì?",
                vlm.full.last())
        }
    }

    @Test fun finderLeavesNoFrameOrRotationSubscriberInOcr() = runTest {
        for (target in listOf("cốc", "bình tưới")) with(Scenario(this,
            timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L))) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.delayMs = 800L
            detectors.detectDelayMs = 800L
            ask(target)
            pass(250L)
            assertTrue(session.following)
            if (target == "cốc") {
                assertTrue(camera.frames.subscriptionCount.value > 0)
                camera.frames.emit(camera.sample())
                clock.runCurrent()
            } else {
                assertTrue(camera.rotation.subscriptionCount.value > 0)
            }
            send(Action.Back)
            assertFalse(session.following)
            send(Action.Back)
            assertEquals(Prompt.LeaveDraft, state.prompt)
            send(Action.Confirm(state.promptId))
            assertEquals(Page.HOME, state.page)
            assertEquals(0, camera.frames.subscriptionCount.value)
            assertEquals(0, camera.rotation.subscriptionCount.value)
            vlm.delayMs = 0L
            vlm.reply = "Văn bản mới."
            open(FeatureMode.OCR)
            send(Action.Capture)
            pass(1_500L)
            assertEquals(FeatureMode.OCR, session.mode)
            assertEquals("Văn bản mới.", session.output)
            assertNull(session.search.guidance)
            assertNull(session.search.target)
            assertNull(session.search.sonarTargetVi)
            assertFalse(session.following)
            assertTrue(camera.delivered.dropLast(1).all { it.isWiped })
        }
    }

    @Test fun aCutReplyForcesRebuildAndCancelledDecodeCannotCommitAfterRotation() = runTest {
        with(Scenario(this)) {
            photo()
            val original = requireNotNull(retainedFrame)
            vlm.lastGenerationTruncated = true
            vlm.reply = "Trên bàn có"
            ask("Thấy gì?")
            assertFalse(vlm.isKvCacheClean)
            assertEquals("Kết quả chưa đầy đủ.\nTrên bàn có", session.conversation.transcript.single().assistantAnswer)
            vlm.lastGenerationTruncated = false
            vlm.nonCooperative = true
            vlm.delayMs = 800L
            ask("Câu hủy")
            assertEquals("Hỏi Thấy gì?\nĐáp Trên bàn có\nTiếp Câu hủy", vlm.full.last().second)
            send(Action.StopOperation(session.operationId))
            controller.background(changingConfiguration = true)
            controller.foreground(Scenario.access)
            pass(1_000L)
            assertSame(original, retainedFrame)
            assertTrue(original.isUsable)
            assertEquals(1, session.conversation.transcript.size)
            assertEquals("Câu hủy", session.draft)
            assertFalse(vlm.isKvCacheClean)
            assertFalse(session.busy)
            assertTrue(vlm.continued.isEmpty())
        }
    }
}
