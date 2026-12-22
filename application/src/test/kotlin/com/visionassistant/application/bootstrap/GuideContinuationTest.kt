package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.guideBack
import com.visionassistant.application.api.permitsInput
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.finder.FinderRequest
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.FeatureMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class GuideContinuationTest {
    private fun Scenario.tip() = checkNotNull(state.currentGuide)

    private fun Scenario.activate(action: Action) {
        assertTrue("${tip().tip.id} did not accept $action", state.permitsInput(action))
        send(action)
    }

    private fun Scenario.toControl(target: FirstUse.Target) {
        val visited = mutableSetOf<FirstUse.Address>()
        while (tip().tip.target != target) {
            val step = tip()
            assertTrue("Unreachable $target from ${step.tip.id}", step.canAdvance && visited.add(step.address))
            activate(step.advance())
        }
    }

    private fun Scenario.type(question: String) {
        toControl(FirstUse.Target.FIELD)
        activate(Action.Edit(question))
        activate(Action.Submit)
    }

    @Test fun anotherAnswerContinuesTowardsExitWithoutRestartingTheConversationLesson() = runTest {
        for (reader in listOf(true, false)) for (microphone in listOf(Access.BLOCKED, Access.GRANTED)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = reader, mic = microphone))) {
                photo()
                type("Trên bàn có gì?")
                val first = tip()
                assertEquals("chat", first.tip.id)
                if (!reader) {
                    toControl(FirstUse.Target.FOLD)
                    activate(Action.ToggleChat)
                    assertEquals("openChat", tip().tip.id)
                    activate(Action.ToggleChat)
                    assertEquals(if (microphone == Access.GRANTED) "follow" else "askField", tip().tip.id)
                }
                toControl(FirstUse.Target.FIELD)
                val next = tip().tip
                assertTrue(next.body.contains("đã hỏi xong"))
                assertTrue(next.speech.contains("đổi ảnh"))
                assertEquals(reader, next.speech.contains("Chạm đúp"))
                type("Vật đó màu gì?")
                assertEquals("answeredAgain", tip().tip.id)
                assertFalse(state.permitsInput(first.advance()))
                assertEquals(2, session.conversation.transcript.size)
                assertEquals(FirstUse.Target.READ, tip().tip.target)
                activate(tip().advance())
                assertEquals("retakeChat", tip().tip.id)
                activate(Action.Capture)
                assertEquals(Prompt.ReplacePhoto, state.prompt)
                send(Action.Dismiss)
                assertEquals("retakeChat", tip().tip.id)
                activate(tip().advance())
                assertEquals("exitChat", tip().tip.id)
                activate(Action.Back)
                assertEquals(Prompt.LeaveConversation, state.prompt)
                send(Action.Confirm(state.promptId))
                assertTrue("VQA" in state.walk.completed)
                if (reader) assertTrue(voice.spoken.isEmpty())
            }
        }
    }

    @Test fun cancellingTheMicrophoneDuringAFollowUpKeepsTheOriginalAnswerAndStep() = runTest {
        with(Scenario(this, freshInstall = true)) {
            photo()
            type("Đây là gì?")
            toControl(FirstUse.Target.TALK)
            val follow = tip()
            activate(Action.Record)
            assertTrue(state.recording)
            val listening = tip()
            assertEquals(FirstUse.Route.RECORD, listening.address.route)
            assertFalse(listening.automaticNarration)
            assertFalse(state.permitsInput(Action.ReplayHint(listening.address)))
            assertTrue(state.permitsInput(Action.FinishVoice))
            assertEquals(Action.Back, state.guideBack())
            activate(Action.CancelVoice)
            assertEquals(follow.address, tip().address)
            assertEquals(1, session.conversation.transcript.size)
        }
    }

    @Test fun decliningTheMicrophoneOffersTypingWithoutReopeningThePermissionPrompt() = runTest {
        for (reader in listOf(false, true)) for (mode in listOf(FeatureMode.VQA, FeatureMode.OBJECT_FINDER)) {
            val access = Scenario.access.copy(touchExploration = reader, mic = Access.REQUEST)
            with(Scenario(this, freshInstall = true, initial = access)) {
                if (mode == FeatureMode.VQA) photo() else open(mode)
                toControl(FirstUse.Target.TALK)
                activate(Action.Record)
                assertEquals(Prompt.Permission(Sensor.MIC), state.prompt)
                send(Action.DismissPrompt(state.promptId))
                assertNull(state.prompt)
                assertEquals(FirstUse.Target.FIELD, tip().tip.target)
                assertFalse(state.permitsInput(Action.Record))
                val draft = if (mode == FeatureMode.VQA) "Đây là gì?" else "cốc"
                activate(Action.Edit(draft))
                assertEquals(draft, session.draft)
                assertNull(state.prompt)
            }
        }
    }

    @Test fun dismissingSaveOffersCloseOrAnExplicitRetryWithNoWriteInBetween() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            reachGuide("scene")
            activate(Action.Capture)
            val photo = requireNotNull(retainedFrame)
            toControl(FirstUse.Target.PHOTO)
            activate(Action.TogglePhoto)
            toControl(FirstUse.Target.SAVE)
            activate(Action.SavePhoto)
            val promptId = state.promptId
            send(Action.DismissPrompt(promptId))
            assertNull(state.prompt)
            assertNull(session.saveRequestId)
            assertEquals(Saving.CANCELLED, session.saving)
            assertEquals(FirstUse.Target.BACK, tip().tip.target)
            assertTrue(state.permitsInput(Action.TogglePhoto))
            activate(Action.SavePhoto)
            assertEquals(Prompt.SavePhoto, state.prompt)
            send(Action.Confirm(promptId))
            assertEquals(Prompt.SavePhoto, state.prompt)
            send(Action.Confirm(state.promptId))
            assertEquals(Saving.WRITING, session.saving)
            controller.photoSaved(pendingSave(), Saving.SAVED)
            assertFalse(state.permitsInput(Action.SavePhoto))
            activate(Action.TogglePhoto)
            assertEquals("qa", tip().tip.id)
            assertSame(photo, retainedFrame)
        }
    }

    @Test fun theReaderUsesHeadingActionsAndTheResultSignalHighlightsTheResultItself() = runTest {
        val access = Scenario.access.copy(touchExploration = true)
        with(Scenario(this, freshInstall = true, initial = access)) {
            open(FeatureMode.SCENE)
            reachGuide("touchReader")
            assertEquals(FirstUse.Target.TITLE, tip().tip.target)
            assertTrue(state.permitsInput(Action.HearInstructions))
            assertTrue(state.permitsInput(Action.Capture))
            activate(Action.Capture)
            reachGuide("resultTone")
            assertEquals(FirstUse.Target.PANEL, tip().tip.target)
            assertEquals(HapticSignal.RESULT_READY, tip().tip.signal)
            assertTrue(state.permitsInput(Action.PlayHintSignal(tip().address)))
            assertFalse(state.permitsInput(Action.ToggleSpeech))
            activate(tip().advance())
            assertEquals(FirstUse.Target.READ, tip().tip.target)
        }
    }

    @Test fun closingTheViewerContinuesAfterThePhotoControlAcrossEverySaveOutcome() = runTest {
        for (outcome in Saving.entries.filterNot { it == Saving.WRITING }) {
            with(Scenario(this, freshInstall = true)) {
                open(FeatureMode.SCENE)
                reachGuide("scene")
                activate(Action.Capture)
                val photo = retainedFrame
                toControl(FirstUse.Target.PHOTO)
                activate(Action.TogglePhoto)
                assertEquals("zoomPhoto", tip().tip.id)
                assertFalse(state.permitsInput(Action.SavePhoto))
                val zoom = tip()
                reportViewer(FirstUse.Viewer.MAGNIFIED)
                assertEquals("dragPhoto", tip().tip.id)
                assertFalse(state.permitsInput(zoom.advance()))
                reportViewer(FirstUse.Viewer.FIT)
                assertEquals("save", tip().tip.id)
                if (outcome != Saving.NONE) {
                    activate(Action.SavePhoto)
                    assertEquals(Prompt.SavePhoto, state.prompt)
                    send(Action.Confirm(state.promptId))
                    assertNull(state.currentGuide)
                    controller.photoSaved(pendingSave(), outcome)
                    assertEquals(outcome, session.saving)
                    assertEquals(outcome != Saving.SAVED, state.permitsInput(Action.SavePhoto))
                }
                toControl(FirstUse.Target.BACK)
                activate(Action.TogglePhoto)
                assertEquals("qa", tip().tip.id)
                assertSame(photo, retainedFrame)
                assertTrue(state.permitsInput(Action.AskThisImage))
            }
        }
    }
    private fun Scenario.reportViewer(viewer: FirstUse.Viewer) {
        activate(Action.GuideLayout(session.mode, session.bindGeneration, state.walk.layout.copy(viewer = viewer)))
    }

    @Test fun unavailableBitmapHasOnlyCloseAndStaleViewerEventsCannotRestoreItsLayout() = runTest {
        for (reader in listOf(false, true)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = reader))) {
                photo()
                type("Đây là gì?")
                toControl(FirstUse.Target.PHOTO)
                activate(Action.TogglePhoto)
                val stale = Action.GuideLayout(session.mode, session.bindGeneration,
                    state.walk.layout.copy(viewer = FirstUse.Viewer.MAGNIFIED))
                reportViewer(FirstUse.Viewer.UNAVAILABLE)
                assertEquals("photoClose", tip().tip.id)
                assertEquals(1, tip().count)
                assertFalse(state.permitsInput(Action.SavePhoto))
                assertEquals(Action.Back, state.guideBack())
                activate(state.guideBack())
                assertFalse(session.zoomed)
                assertEquals("fold", tip().tip.id)
                val resumed = tip().address
                send(stale)
                assertNull(state.walk.layout.viewer)
                assertEquals(resumed, tip().address)
                assertEquals(1, session.conversation.latestTurn)
            }
        }
    }
    @Test fun onlyALegibleCurrencyResultPromisesATotalAndABreakdown() = runTest {
        for (hasNotes in listOf(true, false)) with(Scenario(this, freshInstall = true)) {
            if (!hasNotes) detectors.notes = emptyList()
            open(FeatureMode.CURRENCY)
            reachGuide("currency")
            activate(Action.Capture)
            val step = tip().tip
            assertEquals(FirstUse.Target.PANEL, step.target)
            assertEquals(hasNotes, step.body.contains("Tổng ở trên"))
            assertEquals(hasNotes, step.speech.contains("từng mệnh giá"))
            assertTrue(step.speech.contains("tiền thật giả"))
        }
    }

    @Test fun finderCompletionFollowsTheStopOutcomeEvenWhenPlaybackChangesTheNotice() {
        val mode = FeatureMode.OBJECT_FINDER
        val walk = FirstUse.Walk(enabled = true, chapter = mode)
        val live = Workspace(mode)
        assertFalse(walk.earned(live))
        val stopped = live.copy(search = live.search.copy(stopTone = Tone.NORMAL))
        assertTrue(walk.earned(stopped.copy(noticeTone = Tone.ERROR)))
        val failed = live.copy(search = live.search.copy(stopTone = Tone.ERROR))
        assertFalse(walk.earned(failed.copy(noticeTone = Tone.NORMAL)))
        assertFalse(walk.earned(stopped.copy(search = stopped.search.copy(stopTone = null))))
    }

    @Test fun finderTeachesOnlyTheSignalsForTheSubmittedRequest() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.OBJECT_FINDER)
            reachGuide("fieldFind")
            activate(Action.Edit("cốc đỏ"))
            assertTrue(session.search.request is FinderRequest.Confirm)
            assertNull(tip().tip.signal)
            activate(Action.Edit("cốc và bò"))
            assertEquals(FinderRequest.Multiple, session.search.request)
            assertNull(tip().tip.signal)
            activate(Action.Edit("chìa khóa"))
            assertTrue(session.search.request is FinderRequest.Scan)
            assertEquals("scanTip", tip().tip.id)
            assertEquals(HapticSignal.CAPTURE_CONFIRM, tip().tip.signal)
            activate(Action.Edit("ly"))
            assertEquals("cốc", session.search.exactTargetName)
            assertEquals(HapticSignal.TARGET_CENTERED_PULSE, tip().tip.signal)
            activate(tip().advance())
            assertEquals(HapticSignal.WARNING_DOUBLE_PULSE, tip().tip.signal)
            activate(tip().advance())
            assertEquals("startFind", tip().tip.id)
            assertTrue(tip().tip.body.contains("lia máy chậm"))
            assertFalse(tip().tip.speech.contains("Giữ máy yên"))
            assertFalse(session.following)
            activate(Action.Submit)
            assertTrue(session.following)
            assertEquals("cốc", session.search.target?.canonicalVi)
            send(Action.StopFinding)
        }
    }

    @Test fun editingAFinderTargetRestartsOnlyTheSignalSequenceThatChanged() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.OBJECT_FINDER)
            reachGuide("fieldFind")
            activate(Action.Edit("cốc"))
            assertEquals("centerTone", tip().tip.id)
            activate(tip().advance())
            val sameSignal = tip()
            assertEquals("slowTone", sameSignal.tip.id)
            activate(Action.Edit("ly"))
            assertEquals(sameSignal.address, tip().address)

            activate(Action.Edit("chìa khóa"))
            assertEquals("scanTip", tip().tip.id)
            assertFalse(state.permitsInput(sameSignal.advance()))
            activate(tip().advance())
            assertTrue(tip().readsDraft)
            assertTrue(tip().tip.speech.contains("Giữ máy yên"))
            assertFalse(tip().tip.body.contains("lia máy chậm"))

            activate(Action.Edit("cốc"))
            assertEquals("centerTone", tip().tip.id)
            assertFalse(tip().readsDraft)
            assertFalse(session.following)
        }
    }

    @Test fun anIsolatedSignalNeitherRepeatsTheInstructionNorTriggersTheShutter() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            val example = Action.PlayHintSignal(reachGuide("shotTone").address)
            val spoken = voice.spoken.toList()
            signals.clear()
            activate(example)
            assertEquals(listOf(HapticSignal.CAPTURE_CONFIRM), signals)
            assertEquals(spoken, voice.spoken)
            assertTrue(camera.delivered.isEmpty())
            activate(tip().advance())
            assertFalse(state.permitsInput(example))
            send(example)
            assertEquals(listOf(HapticSignal.CAPTURE_CONFIRM), signals)
        }
    }

    @Test fun signalFollowsCompletedSpeechAndIsExplicitWithTouchExploration() = runTest {
        for (reader in listOf(false, true)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = reader))) {
                open(FeatureMode.SCENE)
                val step = reachGuide("shotTone")
                voice.speakingMs = 200
                signals.clear()
                val cue = Action.PresentHint(step.address, false, false)
                activate(cue)
                assertTrue(signals.isEmpty())
                if (reader) {
                    assertTrue(voice.spoken.isEmpty())
                    assertTrue(requireNotNull(state.playback.readerCue).viaCoach)
                    activate(Action.ReplayHint(step.address))
                } else {
                    pass(5_000)
                }
                assertEquals(listOf(HapticSignal.CAPTURE_CONFIRM), signals)
                activate(cue)
                if (!reader) activate(Action.ReplayHint(step.address))
                activate(if (step.canNext) step.advance() else step.advance(previous = true))
                pass(5_000)
                assertEquals(listOf(HapticSignal.CAPTURE_CONFIRM), signals)
                assertTrue(camera.delivered.isEmpty())
            }
        }
    }
}
