package com.visionassistant.application.workspace.photo

import com.visionassistant.application.api.Action
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.SignResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PhotoInteractionTest {
    @Test fun signEvidenceInjectsStructuredContextIntoVqaAndClearsOnRetake() = runTest {
        with(Scenario(this)) {
            detectors.signs = emptyList()
            vlm.reply = "Chưa thấy biển báo nào trong ảnh."
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            val saved = session.output
            assertEquals("Chưa thấy biển báo nào trong ảnh.", saved)
            val count = vlm.full.size
            vlm.reply = "Không có biển nào khác trong ảnh."
            send(Action.AskThisImage)
            assertEquals(SignResult.PublicSignDescription("Chưa thấy biển báo nào trong ảnh."), session.evidence)

            ask("Bên trái có cây không?")
            assertEquals(count + 1, vlm.full.size)
            assertTrue(vlm.full.last().second.contains("Chưa thấy biển báo nào trong ảnh."))
            ask("Đây là biển gì?")
            assertEquals(1, vlm.continued.size)

            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            send(Action.Capture)
            assertNull(session.evidence)
            ask("Biển này ghi gì?")
            assertFalse(vlm.full.last().second.contains("Chưa thấy biển báo nào trong ảnh."))
        }
    }

    @Test fun positiveSignAndPublicPlacardInjectAnchoredEvidenceIntoVqa() = runTest {
        for (publicText in listOf(false, true)) with(Scenario(this)) {
            if (publicText) {
                detectors.signs = emptyList()
                vlm.reply = "Thư viện mở cửa từ tám giờ."
            }
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            val saved = session.output
            if (publicText) {
                assertEquals("Thư viện mở cửa từ tám giờ.", saved)
            } else {
                assertTrue(saved.contains("Dừng lại"))
            }
            val count = vlm.full.size
            send(Action.AskThisImage)
            vlm.reply = "Phía trước là vỉa hè."
            ask("Đọc lại biển báo")
            assertEquals(count + 1, vlm.full.size)
            assertTrue(vlm.full.last().second.contains(if (publicText) "Thư viện" else "Dừng lại"))
            ask("Bên phải có gì?")
            assertEquals(1, vlm.continued.size)
        }
    }

    @Test fun currencyEvidenceInjectsVndTotalIntoVqaForBothHeadsAndClearsOnRetake() = runTest {
        for (head in BanknoteHead.entries) with(Scenario(this)) {
            currencyHead = head
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            val saved = session.output
            assertTrue(saved.contains("10.000"))
            send(Action.AskThisImage)
            assertTrue(session.evidence is CurrencyResult)
            vlm.reply = "Bên trái là mặt bàn gỗ."
            ask("Bên trái có gì?")
            assertTrue(vlm.full.single().second.contains("10.000 đồng"))
            assertTrue(vlm.full.single().second.contains("1 tờ 10.000 đồng"))
            ask("Tiền thật hay giả?")
            assertEquals(1, vlm.continued.size)

            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            send(Action.Capture)
            assertNull(session.evidence)
            assertTrue(session.conversation.transcript.isEmpty())
            ask("Tổng bao nhiêu tiền?")
            assertEquals(2, vlm.full.size)
            assertFalse(vlm.full.last().second.contains("10.000"))
        }
    }

    @Test fun fitUsesActualContentNotTheWholeViewport() {
        val portrait = PhotoViewport(320, 568, 800, 600)
        val far = portrait.move(PhotoPose(), 2f, -800f, 900f)
        assertEquals(PhotoPose(2f, -160f, 0f), far)
        val horizontal = PhotoViewport(640, 320, 480, 640)
        assertEquals(PhotoPose(2f, 0f, -160f), horizontal.move(PhotoPose(), 2f, 500f, -500f))
        assertEquals(PhotoPose(), horizontal.move(far, 1f))
    }
    @Test fun pivotPanAndRepeatedButtonZoomCannotLoseAllPixels() {
        val frame = PhotoViewport(390, 600, 390, 600)
        val twice = frame.move(PhotoPose(), 2f, pivotX = 97.5f, pivotY = 150f)
        assertEquals(PhotoPose(2f, 97.5f, 150f), twice)
        var pose = frame.move(twice, 5f)
        repeat(9) { pose = frame.move(pose, panX = 400f, panY = 400f) }
        repeat(8) {
            pose = frame.move(pose, pose.scale - .5f)
            assertTrue(kotlin.math.abs(pose.x) <= (pose.scale - 1f) * 195f + .01f)
            assertTrue(kotlin.math.abs(pose.y) <= (pose.scale - 1f) * 300f + .01f)
        }
        assertEquals(PhotoPose(), pose)
        assertEquals(PhotoPose(), frame.clamp(PhotoPose(Float.NaN, Float.NaN, Float.POSITIVE_INFINITY)))
    }
    @Test fun countWithNoConfirmedNotesNeverBecomesAZeroTotalAndInjectsUncertainEvidence() = runTest {
        with(Scenario(this)) {
            detectors.notes = emptyList()
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            assertTrue(session.output.contains("Chưa xác định"))
            assertFalse(session.output.contains("0 đồng"))
            send(Action.AskThisImage)
            vlm.reply = "Trên bàn có một tờ giấy trắng."
            ask("Tổng cộng là bao nhiêu?")
            assertTrue(vlm.full.single().second.contains("Chưa xác định được tờ tiền Việt rõ ràng trên ảnh."))
            assertFalse(vlm.full.single().second.contains("0 đồng"))
        }
    }
    @Test fun documentPickerKeepsOnlyTheActiveFrameAndReturnsToTheViewer() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OCR)
            send(Action.Capture)
            val original = requireNotNull(retainedFrame)
            send(Action.TogglePhoto, Action.SavePhoto)
            send(Action.Confirm(state.promptId))
            controller.background(documentPicker = true)
            assertTrue(original.isUsable)
            controller.foreground(Scenario.access)
            val request = pendingSave()
            assertSame(original, controller.photos.resolve(request.photoId))
            controller.photoSaved(request, Saving.CANCELLED)
            assertEquals(Saving.CANCELLED, session.saving)
            assertTrue(session.zoomed)
            send(Action.TogglePhoto)
            controller.background()
            assertTrue(original.isWiped)
            assertNull(session.photoId)
            assertNull(retainedFrame)
        }
    }

    @Test fun delayedSaveDoesNotCompleteANewerAttemptOnTheSameImage() = runTest {
        with(Scenario(this)) {
            photo()
            send(Action.TogglePhoto, Action.SavePhoto)
            send(Action.Confirm(state.promptId))
            val first = pendingSave()
            controller.photoSaved(first, Saving.CANCELLED)
            send(Action.SavePhoto)
            send(Action.Confirm(state.promptId))
            val next = pendingSave()
            assertSame(first.photoId, next.photoId)
            assertNotEquals(first.requestId, next.requestId)

            controller.photoSaved(first, Saving.SAVED)
            assertTrue(session.accepts(next))
            assertEquals(Saving.WRITING, session.saving)
            controller.photoSaved(next, Saving.SAVED)
            assertEquals(Saving.SAVED, session.saving)
            assertNull(session.saveRequestId)
        }
    }
}
