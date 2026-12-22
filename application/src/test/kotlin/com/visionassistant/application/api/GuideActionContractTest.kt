package com.visionassistant.application.api

import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.CameraLight
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Match spoken actions to the same permissions, device capabilities and input state as the dock. */
class GuideActionContractTest {
    @Test fun aMessageWithIdenticalTextDoesNotBecomeALifecycleEvent() {
        val ready = Workspace(FeatureMode.VQA, notification = WorkspaceNotice.PhotoReady)
        val message = ready.copy(notification = WorkspaceNotice.Message(ready.notice))
        assertEquals(ready.notice, message.notice)
        assertFalse(ready.interruptsGuidance)
        assertTrue(message.interruptsGuidance)
        assertTrue(ready.copy(notification = WorkspaceNotice.PhotoExpired).interruptsGuidance)
    }

    @Test fun onlyTheCurrentChoiceAndTheGuideItselfCanAdvance() = runTest {
        with(Scenario(this, freshInstall = true)) {
            repeat(FeatureMenu.items.size + 1) {
                val page = checkNotNull(state.currentGuide)
                assertTrue(FeatureMode.entries.none { mode -> state.permitsInput(Action.Open(mode)) })
                assertTrue(state.permitsInput(page.advance()))
                send(page.advance())
            }
            val initial = checkNotNull(state.currentGuide)
            for (mode in FeatureMode.entries) {
                assertEquals(mode == FeatureMode.SCENE, state.permitsInput(Action.Open(mode)))
            }
            assertFalse(state.permitsInput(Action.Settings))
            assertFalse(state.permitsInput(Action.Back))
            assertEquals(Action.CloseHints(initial.address), state.guideBack())
            send(state.guideBack())
            assertEquals(Prompt.SkipGuide, state.prompt)
            assertFalse(state.permitsInput(Action.Open(FeatureMode.SCENE)))
            send(Action.DismissPrompt(state.promptId))
            open(FeatureMode.SCENE)
            assertFalse(state.permitsInput(Action.CloseHints(initial.address)))
            assertEquals(FirstUse.Target.CAPTURE, checkNotNull(state.currentGuide).tip.target)
            assertTrue(state.permitsInput(Action.Capture))
            assertFalse(state.permitsInput(Action.ToggleAutomatic))
            val camera = checkNotNull(state.currentGuide)
            send(Action.NextHint(camera.address))
            assertEquals(FirstUse.Target.HELP, checkNotNull(state.currentGuide).tip.target)
            assertTrue(state.permitsInput(Action.Capture))
            assertFalse(state.permitsInput(Action.ToggleAutomatic))
            send(Action.NextHint(checkNotNull(state.currentGuide).address))
            assertTrue(state.permitsInput(Action.Capture))
            assertTrue(state.permitsInput(Action.ToggleSpeech))
            assertFalse(state.permitsInput(Action.NextHint(camera.address)))
            repeat(2) { send(Action.NextHint(checkNotNull(state.currentGuide).address)) }
            val last = checkNotNull(state.currentGuide)
            assertEquals(FirstUse.Target.LAMP, last.tip.target)
            assertTrue(last.canAdvance)
            assertTrue(state.permitsInput(Action.Capture))
            send(Action.NextHint(last.address))
            assertEquals("shotTone", checkNotNull(state.currentGuide).tip.id)
            assertTrue(state.permitsInput(Action.Capture))
            send(Action.Capture)
            assertFalse(state.permitsInput(Action.Capture))
            assertFalse(state.permitsInput(Action.AskThisImage))
            assertFalse(state.permitsInput(Action.Back))
        }
    }

    @Test fun talkAndTypeAreExclusiveUntilTheDraftCanBeEditedAndSent() = runTest {
        for (mode in listOf(FeatureMode.VQA, FeatureMode.OBJECT_FINDER)) {
            with(Scenario(this, freshInstall = true)) {
                open(mode)
                if (mode == FeatureMode.VQA) send(Action.Capture) else reachGuide("finder")
                val edit = Action.Edit(if (mode == FeatureMode.VQA) "Có vật gì?" else "cốc")
                assertTrue(state.permitsInput(Action.Record))
                assertFalse(state.permitsInput(edit))
                send(Action.NextHint(checkNotNull(state.currentGuide).address))
                assertTrue(state.permitsInput(edit))
                assertFalse(state.permitsInput(Action.Record))
                assertFalse(state.permitsInput(Action.Submit))
                send(edit)
                assertTrue(state.permitsInput(Action.Submit))
                assertTrue(state.permitsInput(Action.Edit("Sửa câu")))
                val draft = reachGuide(if (session.finder) "startFind" else "draft")
                send(Action.ReplayHint(draft.address))
                assertEquals(session.draft, voice.spoken.last())
            }
        }
    }

    @Test fun lastCameraTipAlwaysOffersTheLiveShutter() = runTest {
        for (reader in listOf(false, true)) for (led in listOf(false, true)) {
            with(Scenario(this, initial = Scenario.access.copy(touchExploration = reader), freshInstall = true)) {
                if (!led) camera.torchState.value = CameraLight.UNAVAILABLE
                open(FeatureMode.SCENE)
                var step = checkNotNull(state.currentGuide)
                assertEquals("scene", step.tip.id)
                assertTrue(state.permitsInput(Action.Capture))
                assertTrue(step.tip.body.contains("Chụp", ignoreCase = true))
                assertTrue(step.tip.speech.contains("Chụp ở giữa hàng dưới"))
                assertEquals(reader, step.tip.speech.contains("chạm đúp"))
                while (step.canNext) {
                    send(Action.NextHint(step.address))
                    val next = checkNotNull(state.currentGuide)
                    assertTrue(next.address.index > step.address.index)
                    assertTrue(state.permitsInput(Action.Capture))
                    step = next
                }
                assertTrue(step.last)
                assertTrue(state.permitsInput(Action.Capture))
                assertFalse(step.tip.speech.contains("chọn Hướng dẫn tiếp theo", ignoreCase = true))
                assertTrue(camera.torchCalls.isEmpty())
                send(Action.Capture)
                assertTrue(session.resultPhotoVisible)
                assertTrue(checkNotNull(state.currentGuide).presentsResult)
            }
        }
    }

    @Test fun blockedMicTakesTheSameTypingPathOnFirstAndLaterVisits() = runTest {
        for (reader in listOf(false, true)) for (mode in listOf(FeatureMode.VQA, FeatureMode.OBJECT_FINDER)) {
            val device = Scenario.access.copy(touchExploration = reader, mic = Access.BLOCKED)
            with(Scenario(this, initial = device, freshInstall = true)) {
                open(mode)
                if (mode == FeatureMode.VQA) send(Action.Capture) else reachGuide("fieldFind")
                val step = checkNotNull(state.currentGuide)
                assertEquals(FirstUse.Target.FIELD, step.tip.target)
                val first = Instructions.guide(session, device.mic).first()
                for (copy in listOf(step.tip.body, step.tip.speech, Instructions.help(state, session),
                    first.line, first.shortLine, first.speech)) {
                    assertFalse(copy, "Nói" in copy)
                    assertTrue(copy, copy.contains("gõ", ignoreCase = true))
                }
                send(Action.Edit(if (mode == FeatureMode.VQA) "Có gì?" else "cốc"))
                assertEquals(FirstUse.Target.SUBMIT, state.currentGuide?.tip?.target)
                send(Action.Submit)
                if (session.finder) assertTrue(session.following) else assertEquals(1, session.conversation.transcript.size)
            }
        }
    }

    @Test fun finderDoesNotPromiseTonesWhenMutedOrADirectionWhenScanningOneView() = runTest {
        for (target in listOf("cốc", "bình tưới")) {
            with(Scenario(this, settings = AppPreferences(hapticFeedback = false))) {
                open(FeatureMode.OBJECT_FINDER)
                val quietHelp = Instructions.help(state, session)
                assertTrue(quietHelp.contains("Dừng tìm"))
                assertFalse("bíp" in quietHelp || "rung" in quietHelp)
                ask(target)
                assertTrue(session.following)
                val scan = target == "bình tưới"
                assertEquals(scan, session.search.sonarTargetVi != null)
                val help = Instructions.help(state, session)
                assertFalse("bíp" in help || "rung" in help)
                assertEquals(scan, "xoay nhẹ" in help)
                assertEquals(!scan, "lia máy chậm" in help)
                assertFalse(voice.spoken.any { "bíp" in it })
                send(Action.StopFinding)
            }
        }
    }

    @Test fun expiryNeverSuggestsFollowingAnOldPosition() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            val stale = session.copy(search = session.search.copy(trackingExpired = true))
            val frozen = state.copy(session = stale)
            val tip = checkNotNull(frozen.currentGuide).tip
            assertEquals(FirstUse.Target.STOPFIND, tip.target)
            assertEquals(DailyText.stale, tip.speech)
            assertEquals(DailyText.stale, Instructions.help(frozen, stale))
        }
    }
}
