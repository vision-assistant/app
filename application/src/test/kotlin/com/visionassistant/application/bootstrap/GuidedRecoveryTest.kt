package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.permitsInput
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Exercise actual state transitions. A visible recovery step must leave the required control usable. */
class GuidedRecoveryTest {
    private fun Scenario.activate(action: Action) {
        assertTrue("Blocked $action at ${state.currentGuide?.address}", state.permitsInput(action))
        send(action)
    }

    @Test fun cameraFailureAndRejectedCaptureUseDifferentRecoveryControls() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            feed(Feed.FAILED)
            assertEquals(Route.CAMERA, state.currentGuide?.address?.route)
            assertFalse(state.permitsInput(Action.Capture))
            activate(Action.RestartCamera)
            feed()
            reachGuide("scene")
            camera.quality = IqaIssue.OVEREXPOSED_BACKLIGHT
            activate(Action.Capture)
            val retry = requireNotNull(state.currentGuide)
            assertEquals(Route.RETRY_CAPTURE, retry.address.route)
            assertFalse(retry.automaticNarration)
            assertNull(retainedFrame)
            assertFalse(state.permitsInput(Action.RestartCamera))
            camera.quality = IqaIssue.OK_VALID
            activate(Action.Capture)
            assertNotNull(retainedFrame)
            assertEquals(Route.RESULT, state.currentGuide?.address?.route)
        }
    }

    @Test fun failedReplacementExplainsTheRetainedPhotoBeforeOfferingExit() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            reachGuide("scene")
            activate(Action.Capture)
            val original = requireNotNull(retainedFrame)
            reachGuide("retake")
            activate(Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            activate(Action.Confirm(state.promptId))
            feed()
            assertEquals(Route.REPLACE, state.currentGuide?.address?.route)
            assertTrue(state.permitsInput(Action.Back))
            assertTrue(state.permitsInput(Action.ChangeLight(session.bindGeneration, true)))
            camera.quality = IqaIssue.OVEREXPOSED_BACKLIGHT
            activate(Action.Capture)
            val kept = requireNotNull(state.currentGuide)
            assertEquals(Route.PRESERVED, kept.address.route)
            assertTrue(kept.first)
            assertEquals(Target.RETAKE, kept.tip.target)
            assertTrue(state.permitsInput(Action.Capture))
            assertFalse(state.permitsInput(Action.AskThisImage))
            activate(Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.Dismiss)
            assertEquals(kept.address, state.currentGuide?.address)
            assertFalse(kept.automaticNarration)
            assertSame(original, retainedFrame)
            assertFalse(original.isWiped)
            assertTrue(camera.delivered.last().isWiped)
            reachGuide("qa")
            activate(Action.AskThisImage)
            assertEquals(Prompt.AskPrevious, state.prompt)
            activate(Action.Confirm(state.promptId))
            assertSame(original, retainedFrame)
            assertEquals(Route.ASKING, state.currentGuide?.address?.route)
            reachGuide("askField")
            activate(Action.Edit("Đây là đâu?"))
            activate(Action.Submit)
            assertEquals("Đây là đâu?", session.conversation.transcript.single().userQuestion)
            assertFalse(session.previousResult)
        }
    }

    @Test fun aFailedAnswerDoesNotReplaceTheNextTypedQuestion() = runTest {
        with(Scenario(this, freshInstall = true)) {
            photo()
            reachGuide("askField")
            activate(Action.Edit("Có gì trên bàn?"))
            vlm.reply = ""
            vlm.delayMs = 500
            activate(Action.Submit)
            activate(Action.Edit("Chiếc cốc màu gì?"))
            pass(550)
            assertEquals(Route.RETRY_QUESTION, state.currentGuide?.address?.route)
            assertTrue(session.conversation.transcript.isEmpty())
            assertTrue(state.permitsInput(Action.Submit))
            vlm.reply = "Có một chiếc cốc."
            activate(Action.RetryFailedQuestion)
            pass(550)
            assertEquals("Có gì trên bàn?", session.conversation.transcript.single().userQuestion)
            assertEquals("Chiếc cốc màu gì?", session.draft)
            assertNull(session.conversation.failedQuestion)
            assertEquals(Route.ASKDRAFT, state.currentGuide?.address?.route)
        }
    }

    @Test fun aLostCameraKeepsTheStopReasonForTheViewfinderGuideAndManualReplay() = runTest {
        for (guided in listOf(false, true)) {
            with(Scenario(this, freshInstall = guided)) {
                open(FeatureMode.OBJECT_FINDER)
                if (guided) reachGuide("fieldFind")
                activate(Action.Edit("cốc"))
                if (guided) reachGuide("startFind")
                activate(Action.Submit)
                assertTrue(session.following)
                feed(Feed.FAILED)
                val reason = "Camera đã ngừng cung cấp hình ảnh."
                assertTrue(session.search.finderStopped)
                assertEquals(Tone.ERROR, session.noticeTone)
                assertEquals(reason, Instructions.cameraStatus(session, state.settings.access.camera))
                val recovery = Instructions.help(state, session)
                assertTrue(recovery.startsWith(reason))
                assertTrue("Mở lại" in recovery)
                if (guided) {
                    val guide = requireNotNull(state.currentGuide)
                    assertEquals(Route.STOPPED, guide.address.route)
                    assertEquals(recovery, guide.tip.speech)
                } else {
                    voice.spoken.clear()
                    activate(Action.ToggleSpeech)
                    assertEquals(VietnameseNormalizer.prepareSpeech(recovery).map { it.text }, voice.spoken)
                }
                activate(Action.RestartCamera)
                feed()
                assertEquals("cốc", session.draft)
                assertFalse(session.search.finderStopped)
                assertTrue(Instructions.cameraStatus(session, state.settings.access.camera).isEmpty())
            }
        }
    }

    @Test fun aHotDeviceDeclinesTheScanBeforeItStartsAndRetainsTheTarget() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.OBJECT_FINDER)
            reachGuide("fieldFind")
            activate(Action.Edit("chìa khóa"))
            reachGuide("startFind")
            thermalSevere = true
            activate(Action.Submit)
            assertEquals(Tone.WARNING, session.noticeTone)
            assertTrue("quá nóng" in session.notice)
            assertFalse(session.search.finderStopped)
            assertFalse(session.following)
            assertEquals("chìa khóa", session.draft)
            assertTrue(camera.delivered.isEmpty())
            thermalSevere = false
            activate(Action.Submit)
            assertTrue(session.following)
            assertEquals("chìa khóa", session.search.sonarTargetVi)
            activate(Action.StopFinding)
        }
    }

    @Test fun talkBackRetainsTheFloorUntilTheUserResumesOrStopsTheSearch() = runTest {
        with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = true))) {
            open(FeatureMode.OBJECT_FINDER)
            reachGuide("fieldFind")
            activate(Action.Edit("cốc"))
            reachGuide("startFind")
            activate(Action.Submit)
            assertEquals(Target.STOPFIND, state.currentGuide?.tip?.target)
            activate(Action.HearInstructions)
            val paused = requireNotNull(state.currentGuide)
            assertTrue(state.searchPausedForReader)
            assertEquals(Target.READ, paused.tip.target)
            assertFalse(paused.automaticNarration)
            assertFalse(state.permitsInput(Action.ReplayHint(paused.address)))
            assertFalse(state.permitsInput(Action.HearInstructions))
            assertTrue(state.permitsInput(Action.StopFinding))
            activate(Action.ToggleSpeech)
            assertFalse(state.searchPausedForReader)
            assertEquals(Target.STOPFIND, state.currentGuide?.tip?.target)
            activate(Action.StopFinding)
            assertEquals(Route.STOPPED, state.currentGuide?.address?.route)
            assertTrue(voice.spoken.isEmpty())
        }
    }
}
