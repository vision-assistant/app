package com.visionassistant.application.mode.currency

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Tone
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BanknoteConversationTest {
    @Test fun currencyResultFlowsIntoVqaEvidenceAndWipesOnTheNextAcceptedPhoto() = runTest {
        with(Scenario(this)) {
            currencyHead = BanknoteHead.VND_LEXICAL
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            val first = requireNotNull(retainedFrame)
            assertTrue(session.output.startsWith("Ước tính 10.000 đồng."))
            assertTrue(session.output.contains("Chỉ ước tính mệnh giá tiền Việt"))
            assertEquals(first.frameSeq to true, camera.qualityChecks.last())
            assertSame(first, camera.delivered.single())

            send(Action.AskThisImage)
            assertTrue(session.evidence is CurrencyResult)
            ask("Đó là gì?")
            assertTrue(vlm.full.single().second.contains("Thông tin nhận diện trước đó trên ảnh này"))
            assertTrue(vlm.full.single().second.contains("10.000 đồng"))
            assertEquals(1, detectors.tallied.size)

            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            send(Action.Capture)
            assertTrue(first.isWiped)
            assertNull(session.evidence)
            ask("Có bao nhiêu tờ tiền?")
            assertEquals(2, vlm.full.size)
            assertFalse(vlm.full.last().second.contains("10.000 đồng"))
            assertEquals(1, detectors.tallied.size)
        }
    }

    @Test fun vqaRoutesCurrencyAndAuthenticityQuestionsToVlmWithoutRegexInterception() = runTest {
        with(Scenario(this)) {
            photo()
            val photo = retainedFrame
            listOf(
                "Đây có phải ngoại tệ?",
                "Có phải tiền giả không?",
                "Chiếc áo bao nhiêu tiền?",
                "Đếm tiền giúp tôi.",
                "Đọc chữ USD trên bảng",
            ).forEach { ask(it) }
            assertEquals(5, vlm.full.size + vlm.continued.size)
            assertTrue(detectors.requested.isEmpty())
            assertTrue(detectors.tallied.isEmpty())
            assertTrue(session.conversation.warningTurns.isEmpty())
            assertSame(photo, retainedFrame)
        }
    }

    @Test fun recheckGlareInCurrencyModeRejectsFrameWhileKeepingPreviousAnchorSafe() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.CURRENCY)
            camera.quality = IqaIssue.SPECULAR_GLARE_TILT_SLIGHTLY
            send(Action.Capture)
            assertTrue(camera.qualityChecks.last().second)
            assertTrue(session.notice.contains("lóa"))
            assertEquals(Tone.WARNING, session.noticeTone)
            assertTrue(detectors.requested.isEmpty() && vlm.full.isEmpty() && session.conversation.transcript.isEmpty())
            assertFalse(session.busy)
        }
    }

    @Test fun cancelledVqaTurnDiscardsResultAndPreservesNextDraft() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.delayMs = 400
            ask("dem tien")
            assertEquals("dem tien", session.conversation.pending?.question)
            send(Action.Edit("Góc trái là gì?"))
            controller.background()
            pass(410)
            assertEquals("Góc trái là gì?", session.draft)
            assertTrue(session.conversation.transcript.isEmpty() && detectors.tallied.isEmpty())
            assertFalse(session.busy)
        }
    }
}
