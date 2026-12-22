package com.visionassistant.application.workspace.capture.control

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CameraLightTest {
    private fun Scenario.command(on: Boolean) = Action.ChangeLight(session.bindGeneration, on)

    @Test fun aGuidedSwitchIsOptionalAndFeedbackHasOneOwner() = runTest {
        for (talkBack in listOf(false, true)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = talkBack))) {
                voice.spoken.clear()
                open(FeatureMode.SCENE)
                repeat(4) {
                    val cur = requireNotNull(state.currentGuide)
                    send(Action.NextHint(cur.address))
                }
                val guide = requireNotNull(state.currentGuide)
                assertEquals("lamp", guide.tip.id)
                assertEquals(FirstUse.Target.LAMP, guide.tip.target)
                assertFalse(guide.first)
                assertTrue(guide.canPrevious)
                assertTrue(guide.tip.speech.contains("góc trên bên phải"))
                assertEquals(talkBack, guide.tip.speech.contains("chạm đúp"))
                val previous = voice.spoken.size
                send(Action.PresentHint(guide.address, false, false))
                if (talkBack) assertEquals(guide.tip.speech, requireNotNull(state.playback.readerCue).words)
                else {
                    // The voice port receives the normalized clauses individually.
                    val words = voice.spoken.drop(previous).joinToString(" ")
                    assertEquals(guide.tip.speech.replace("camera", "ca mê ra"), words)
                }
                assertTrue(camera.torchCalls.isEmpty())
                send(command(true))
                assertTrue(camera.torch)
                assertEquals(guide.address, state.currentGuide?.address)
                send(command(false))
                assertFalse(camera.torch)
                assertEquals(guide.address, state.currentGuide?.address)
                assertEquals(listOf(true, false), camera.torchCalls)
                if (talkBack) assertTrue(voice.spoken.isEmpty())
                else {
                    assertEquals(1, voice.spoken.count { it == DailyText.lit })
                    assertEquals(1, voice.spoken.count { it == DailyText.unlit })
                }
                send(Action.NextHint(guide.address, previous = true))
                assertEquals("auto", state.currentGuide?.tip?.id)
                send(Action.NextHint(guide.address, previous = true))
                assertEquals("auto", state.currentGuide?.tip?.id)
            }
        }
    }

    @Test fun noFlashMeansNoExtraStepAndNoCommand() = runTest {
        for (supported in listOf(false, true)) {
            with(Scenario(this, freshInstall = true)) {
                if (!supported) camera.torchState.value = CameraLight.UNAVAILABLE
                open(FeatureMode.SCENE)
                val steps = mutableListOf<String>()
                while (true) {
                    val guide = requireNotNull(state.currentGuide)
                    steps.add(guide.tip.id)
                    assertTrue(steps.size <= 7)
                    if (!guide.canNext) break
                    send(Action.NextHint(guide.address))
                }
                val optional = if (supported) listOf("lamp") else emptyList()
                assertEquals(listOf("scene", "book", "speakHelp", "auto") + optional + listOf("shotTone", "keys"), steps)
                assertTrue(camera.torchCalls.isEmpty())
                send(Action.Capture)
                assertTrue(session.resultPhotoVisible)
                assertTrue(camera.torchCalls.isEmpty())
                assertFalse(state.lightAvailable)
            }
        }
    }

    @Test fun lampFailureKeepsAReadyCameraAndLetsTheReaderRetryOrMoveOn() = runTest {
        for (talkBack in listOf(false, true)) for (retry in listOf(false, true)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = talkBack))) {
                voice.spoken.clear()
                open(FeatureMode.SCENE)
                repeat(4) {
                    send(Action.NextHint(requireNotNull(state.currentGuide).address))
                }
                val original = requireNotNull(state.currentGuide)
                assertEquals("lamp", original.tip.id)
                camera.failTorch = true
                send(command(true))
                val warning = requireNotNull(state.currentGuide)
                assertEquals(original.address, warning.address)
                assertEquals(DailyText.ledFailed, warning.tip.body)
                assertEquals(DailyText.ledFailed, warning.tip.speech)
                assertTrue(state.canChangeLight)
                assertFalse(camera.torch)
                if (talkBack) {
                    assertTrue(voice.spoken.isEmpty())
                    assertEquals(DailyText.ledFailed, state.playback.readerCue?.words)
                } else assertEquals(DailyText.ledFailed, voice.spoken.joinToString(" "))
                if (retry) {
                    camera.failTorch = false
                    send(command(true))
                    assertTrue(camera.torch)
                    assertEquals(original, state.currentGuide)
                }
                send(Action.NextHint(original.address, previous = true))
                assertEquals("auto", state.currentGuide?.tip?.id)
                assertTrue(session.notice.isEmpty())
                assertEquals(LightingAlert.NONE, session.lightingAlert)
                send(Action.Capture)
                assertTrue(session.resultPhotoVisible)
            }
        }
    }

    @Test fun aSlowSwitchDoesNotChangeTheGuideOrActivateItTwice() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            val start = requireNotNull(state.currentGuide)
            camera.torchWait = 500L
            send(command(true), command(true))
            assertTrue(session.lightBusy)
            assertEquals(start, state.currentGuide)
            send(Action.NextHint(start.address))
            assertEquals("book", state.currentGuide?.tip?.id)
            pass(700)
            assertTrue(camera.torch)
            assertEquals(listOf(true), camera.torchCalls)
            assertEquals("book", state.currentGuide?.tip?.id)
        }
    }

    @Test fun aDarkCaptureRetriesExactlyOnceAndRejectsAnotherDarkFrame() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            send(Action.Capture)
            assertTrue(camera.torch)
            assertFalse(state.canChangeLight)
            send(command(false))
            pass(500)
            assertEquals(listOf(true, false), camera.torchCalls)
            assertEquals(2, camera.delivered.size)
            assertTrue(camera.delivered.all { it.isWiped })
            assertTrue(session.notice.contains("vẫn tối"))
            assertTrue(voice.spoken.any { it.contains("vẫn tối") })
            assertTrue(vlm.full.isEmpty())
            assertFalse(camera.torch)
        }
    }

    @Test fun userOffForbidsAutomaticReactivationAndExplicitRetryWorks() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OCR)
            send(command(true))
            assertTrue(state.light == CameraLight.ON && camera.torch)
            send(command(false))
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            send(Action.Capture)
            assertEquals(listOf(true, false), camera.torchCalls)
            assertEquals(1, camera.delivered.size)
            assertTrue(session.notice.contains("trên bên phải"))
            send(command(true))
            assertTrue(session.notice.isBlank())
            send(Action.Capture)
            assertTrue(camera.torch)
            assertEquals(2, camera.delivered.size)
            assertTrue(session.notice.contains("vẫn tối"))
            camera.quality = IqaIssue.OK_VALID
            send(Action.Capture)
            assertTrue(camera.torch)
            assertTrue(session.frozen)
            assertFalse(state.lightAvailable)
            send(command(true))
            assertTrue(camera.torch)
            assertEquals(listOf(true, false, true), camera.torchCalls)
        }
    }

    @Test fun unavailableLightCannotBeRequestedAndWarningsHaveOnlyOneSpeechOwner() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(touchExploration = true))) {
            camera.torchState.value = CameraLight.UNAVAILABLE
            open(FeatureMode.VQA)
            camera.quality = IqaIssue.TOO_DARK_NO_TORCH
            assertFalse(state.lightAvailable)
            send(command(true), Action.Capture)
            pass(600)
            assertTrue(camera.torchCalls.isEmpty())
            assertTrue(voice.spoken.isEmpty())
            assertTrue(session.notice.contains("sáng hơn"))
            assertFalse(session.notice.contains("Bật đèn"))
            assertEquals(1, camera.delivered.size)
            assertNull(session.photoId)
            assertNull(retainedFrame)
        }
    }

    @Test fun aFailedDriverDoesNotClaimSuccessOrTakeAnUnlitSecondPhoto() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.CURRENCY)
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            camera.failTorch = true
            send(Action.Capture)
            assertEquals(1, camera.delivered.size)
            assertTrue(session.notice.startsWith("Chưa bật được đèn"))
            send(command(true))
            assertFalse(session.lightBusy)
            assertEquals(CameraLight.OFF, state.light)
            assertTrue(voice.spoken.none { "Đã bật đèn" in it })
            assertTrue(detectors.requested.isEmpty())
        }
    }

    @Test fun darkReplacementNeverDirectsTheUserToAnInvisibleLight() = runTest {
        for (mode in listOf(FeatureMode.SCENE, FeatureMode.VQA)) {
            with(Scenario(this)) {
                open(mode)
                send(Action.Capture)
                val first = requireNotNull(retainedFrame)
                send(Action.Capture)
                send(Action.Confirm(state.promptId))
                feed()
                val before = session.bindGeneration
                send(command(true))
                send(command(false))
                camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
                send(Action.Capture)
                assertEquals(listOf(true, false), camera.torchCalls)
                assertNotEquals(before, session.bindGeneration)
                assertSame(first, retainedFrame)
                assertFalse(first.isWiped)
                assertTrue(camera.delivered.last().isWiped)
                assertTrue(session.previousResult && session.frozen)
                assertFalse(state.lightAvailable)
                assertTrue("Vẫn giữ ảnh trước" in session.notice)
                assertFalse("Bật đèn" in session.notice)
                assertFalse("góc trên" in Instructions.help(state, session))
                send(Action.ChangeLight(before, true))
                assertFalse(camera.torch)
            }
        }
    }

    @Test fun delayedManualCommandCannotRaceTheShutterOrSurviveLeaving() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.TRAFFIC_SIGN)
            camera.torchWait = 500
            val action = command(true)
            send(action, action, Action.Capture)
            assertTrue(session.lightBusy)
            assertTrue(camera.delivered.isEmpty())
            assertEquals(listOf(true), camera.torchCalls)
            controller.background()
            pass(1000)
            assertFalse(camera.torch)
            assertFalse(session.lightBusy)
            controller.foreground(Scenario.access)
            feed()
            send(action)
            assertFalse(camera.torch)
            camera.torchWait = 0L
            send(command(true))
            assertTrue(camera.torch)
            controller.foreground(Scenario.access.copy(camera = Access.BLOCKED))
            pass(1)
            assertFalse(camera.torch)
            assertFalse(state.lightAvailable)
        }
    }

    @Test fun acceptedConversationAnchorKeepsUserLedOnWithoutClearingTheChat() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.VQA)
            send(command(true))
            assertTrue(camera.torch)
            send(Action.Capture)
            assertTrue(camera.torch)
            assertTrue(session.chatVisible)
            assertFalse(state.lightAvailable)
            ask("Có gì trên bàn?")
            assertEquals(1, session.conversation.transcript.size)
        }
    }

    @Test fun finderRequiresRepeatedEvidenceAndNeverFiresFlashOrSpeaksAShutterCue() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            detectors.objects = emptyList()
            send(Action.Edit("cốc"), Action.Submit)
            assertTrue(session.following)
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            suspend fun sample(seq: Long) {
                val frame = FrameBuffer(4, 4, ByteArray(48), clock.currentTime, seq, qualityMetrics = FloatArray(6))
                camera.frames.emit(frame)
                pass(100)
                assertTrue(frame.isWiped)
            }
            sample(1)
            assertFalse(session.output.contains("Thiếu sáng"))
            sample(2)
            assertTrue(session.output.contains("Thiếu sáng"))
            assertFalse(session.output.contains("chụp"))
            assertTrue(camera.torchCalls.isEmpty())
            sample(3)
            assertEquals(1, voice.spoken.count { it.contains("Thiếu sáng") })
            send(command(true))
            assertTrue(camera.torch)
            camera.quality = IqaIssue.OK_VALID
            detectors.objects = listOf(DetectionBox(0, "cup", .99f, detectors.box))
            for (seq in 4L..8L) sample(seq)
            assertNotNull(session.search.guidance?.bestBoxNorm)
            assertFalse(session.output.contains("Thiếu sáng"))
            send(Action.StopFinding)
            assertFalse(camera.torch)
        }
    }
}
