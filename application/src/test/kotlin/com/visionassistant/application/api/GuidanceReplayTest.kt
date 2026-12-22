package com.visionassistant.application.api

import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class GuidanceReplayTest {
    private fun Scenario.guide() = requireNotNull(state.currentGuide)

    @Test fun reopeningTheSamePhotoRejectsThePreviousVisitsButtons() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            val original = requireNotNull(retainedFrame)
            fun revisit(): FirstUse.Guide {
                send(requireNotNull(state.modeGuideAction))
                return reachGuide("resultTone")
            }
            val previous = revisit()
            send(Action.CloseHints(previous.address))
            send(Action.Confirm(state.promptId))
            val current = revisit()
            assertSame(original, retainedFrame)
            assertEquals(previous.address.bind, current.address.bind)
            assertNotEquals(previous.address.visit, current.address.visit)
            signals.clear()
            for (late in listOf(previous.advance(), Action.PlayHintSignal(previous.address), Action.CloseHints(previous.address))) {
                assertFalse(state.permitsInput(late))
                send(late)
                assertEquals(current.address, guide().address)
                assertNull(state.prompt)
                assertTrue(signals.isEmpty())
            }
        }
    }

    @Test fun hiddenFoldControlNeverTrapsTheGuideAfterResizing() = runTest {
        with(Scenario(this, freshInstall = true)) {
            photo()
            ask("Trên bàn có gì?")
            reachGuide("fold")
            send(Action.ToggleChat)
            val original = guide()
            assertEquals(FirstUse.Target.FOLD, original.tip.target)
            val compact = FirstUse.Layout(photo = false, resize = false, history = false,
                fold = FirstUse.FoldLocation.NONE)
            send(Action.GuideLayout(session.mode, session.bindGeneration, compact))
            assertEquals(FirstUse.Target.READ, guide().tip.target)
            assertTrue(state.permitsInput(Action.ToggleSpeech))
            assertFalse(state.permitsInput(Action.ToggleChat))
            send(guide().advance())
            assertTrue(state.permitsInput(Action.Edit("Hỏi thêm")))
            send(Action.GuideLayout(session.mode, session.bindGeneration, FirstUse.Layout()))
            assertEquals(original.address, guide().address)
            assertTrue(state.permitsInput(Action.ToggleChat))
        }
    }

    @Test fun greetingAndAllSixLocationsPlayBeforeTheFirstInvitationWithoutOpeningAnyCamera() = runTest {
        with(Scenario(this, freshInstall = true)) {
            val modes = listOf(FeatureMode.SCENE, FeatureMode.VQA, FeatureMode.OCR,
                FeatureMode.CURRENCY, FeatureMode.OBJECT_FINDER, FeatureMode.TRAFFIC_SIGN)
            assertEquals(modes, FeatureMenu.items.map { it.mode })
            assertEquals(FeatureMode.entries.toSet(), modes.toSet())
            assertEquals(modes.size, FeatureMenu.items.map { it.lessonId }.distinct().size)
            val positions = listOf("Hàng đầu tiên, bên trái", "Hàng đầu tiên, bên phải", "Hàng thứ hai, bên trái",
                "Hàng thứ hai, bên phải", "Hàng thứ ba, bên trái", "Hàng thứ ba, bên phải")
            for (index in 0..modes.size) {
                val step = guide()
                assertEquals(index, step.overview)
                assertNull(state.session)
                assertEquals(Page.HOME, state.page)
                if (index > 0) {
                    assertEquals(modes[index - 1], step.open)
                    assertTrue(step.visibleTip(false).body.startsWith(positions[index - 1]))
                    assertTrue(step.visibleTip(true).body.startsWith("Mục "))
                    assertFalse(step.narration(true, false, false).contains("bên trái"))
                } else assertEquals(FirstUse.Target.BRAND, step.tip.target)
                val start = voice.spoken.size
                send(Action.PresentHint(step.address, false, false))
                assertTrue(voice.spoken.size > start)
                pass(640)
                assertEquals(step.address, guide().address)
                pass(20)
                assertNotEquals(step.address, guide().address)
                send(step.advance())
                assertEquals(if (index < modes.size) index + 1 else null, guide().overview)
            }
            val practice = guide()
            assertTrue(practice.tip.body.contains("chức năng đầu tiên"))
            send(Action.PresentHint(practice.address, false, false))
            pass(6_000)
            assertEquals(practice, guide())
            assertTrue(state.permitsInput(Action.Open(FeatureMode.SCENE)))
            assertFalse(state.permitsInput(Action.Open(FeatureMode.VQA)))
            assertTrue(state.settings.preferences.guidedModes.isEmpty())
        }
    }

    @Test fun navigationAndReplayCannotLetAStaleTimerSkipTheNextItem() = runTest {
        with(Scenario(this, freshInstall = true)) {
            val intro = guide()
            send(Action.PresentHint(intro.address, false, false))
            pass(200)
            send(Action.StopHint(intro.address))
            pass(1_000)
            assertEquals(intro, guide())
            send(intro.advance())
            val first = guide()
            send(Action.PresentHint(first.address, false, false))
            send(Action.ReplayHint(first.address))
            pass(3_000)
            assertEquals(first, guide())
            send(first.advance(previous = true))
            assertNotEquals(intro.address, guide().address)
            send(intro.advance())
            assertEquals(0, guide().overview)
            voice.speakingMs = 3_000
            val start = guide()
            send(Action.PresentHint(start.address, false, false))
            pass(1_000)
            assertEquals(start, guide())
            send(Action.CloseHints(start.address))
            pass(20_000)
            assertEquals(Prompt.SkipGuide, state.prompt)
            send(Action.DismissPrompt(state.promptId))
            assertEquals(start, guide())
        }
    }

    @Test fun anAudioInterruptionDuringThePauseDoesNotAdvanceTheTourOrStartAnotherVoice() = runTest {
        for (alert in listOf(SpeechAudioAlert.AUDIO_BECOMING_NOISY, SpeechAudioAlert.AUDIO_FOCUS_LOST)) {
            with(Scenario(this, freshInstall = true)) {
                val step = guide()
                send(Action.PresentHint(step.address, false, false))
                pass(200)
                val heard = voice.spoken.toList()
                assertTrue(heard.isNotEmpty())
                voice.alerts.emit(alert)
                pass(2_000)
                assertEquals(alert.name, step.address, guide().address)
                assertEquals(heard, voice.spoken)
                send(Action.ReplayHint(step.address))
                assertTrue(voice.spoken.size > heard.size)
                send(step.advance())
                assertEquals(1, guide().overview)
            }
        }
    }

    @Test fun unpluggingHeadphonesBetweenTheResultAndItsGuideLeavesReplayToTheUser() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            pass(100)
            val step = guide()
            assertTrue(step.presentsResult)
            assertTrue(session.canReadResult)
            val heard = voice.spoken.toList()
            voice.alerts.emit(SpeechAudioAlert.AUDIO_BECOMING_NOISY)
            pass(2_000)
            assertEquals(heard, voice.spoken)
            assertEquals(Tone.WARNING, session.noticeTone)
            assertTrue(session.notice.contains("tai nghe"))
            assertTrue(session.canReadResult)
            send(Action.ToggleSpeech)
            assertTrue(voice.spoken.size > heard.size)
            assertEquals(session.replayText.trimEnd('.'), voice.spoken.last().trimEnd('.'))
        }
    }

    @Test fun talkBackAndUnavailablePiperLeaveTheUserInControl() = runTest {
        for (reader in listOf(true, false)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = reader))) {
                // Exclude the provisioning cue emitted by the constructor before Piper is marked unavailable.
                if (reader) assertTrue(voice.spoken.isEmpty())
                voice.spoken.clear()
                voice.isTtsReady = reader
                val initial = guide()
                send(Action.PresentHint(initial.address, true, false))
                pass(30_000)
                assertTrue("TalkBack=$reader after=${voice.spoken}", voice.spoken.isEmpty())
                assertEquals(initial, guide())
                if (reader) assertTrue(checkNotNull(state.playback.readerCue).words.contains("mục đầu tiên"))
                send(initial.advance())
                assertEquals(1, guide().overview)
            }
        }
    }

    @Test fun explicitGuideOffersOnlyTheCurrentModeAndLeavesPersonalSettingsUnchanged() = runTest {
        for (mode in FeatureMode.entries) {
            with(Scenario(this, settings = AppPreferences(showGuides = false), freshInstall = true)) {
                open(mode)
                val before = session
                val prefsBefore = state.settings.preferences
                val launch = requireNotNull(state.modeGuideAction)
                send(launch.copy(bind = launch.bind + 1))
                assertFalse(state.walk.enabled)
                send(launch)
                assertTrue(state.walk.local)
                assertNull(state.modeGuideAction)
                assertEquals(mode, guide().address.mode)
                assertEquals(FirstUse.Target.TITLE, guide().tip.target)
                send(guide().advance())
                assertEquals(before, session)
                assertEquals(mode, state.walk.chapter)
                assertEquals(if (session.finder) FirstUse.Target.HELP else FirstUse.Target.CAPTURE, guide().tip.target)
                reachGuide(FeatureMenu[mode].lessonId)
                assertEquals(if (session.finder) FirstUse.Target.TALK else FirstUse.Target.CAPTURE, guide().tip.target)
                val selected = guide()
                send(Action.CloseHints(selected.address))
                assertEquals(Prompt.SkipGuide, state.prompt)
                send(Action.DismissPrompt(state.promptId))
                assertEquals(selected, guide())
                send(Action.CloseHints(selected.address))
                send(Action.Confirm(state.promptId))
                assertFalse(state.walk.enabled)
                assertEquals(prefsBefore, state.settings.preferences)
                assertEquals(before, session)
                assertEquals(launch, state.modeGuideAction)
            }
        }
    }

    @Test fun erasingTheWholeDraftDoesNotHandFocusBackToTheMicrophone() = runTest {
        for (mode in listOf(FeatureMode.VQA, FeatureMode.OBJECT_FINDER)) {
            with(Scenario(this, freshInstall = true)) {
                open(mode)
                if (session.asking) send(Action.Capture) else reachGuide("finder")
                send(guide().advance())
                send(Action.Edit("ghế"))
                assertEquals(FirstUse.Target.SUBMIT, guide().tip.target)
                send(Action.Edit(""))
                assertEquals(FirstUse.Target.FIELD, guide().tip.target)
                assertTrue(state.permitsInput(Action.Edit("bàn")))
                assertFalse(state.permitsInput(Action.Record))
                send(Action.Edit("bàn"))
                assertEquals("bàn", session.draft)
            }
        }
    }

    @Test fun blockedAccessAndTypedDraftNeverLeaveInvisibleHelpOrSuggestAnUnavailableMicrophone() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(mic = Access.BLOCKED))) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("chìa khóa"))
            send(requireNotNull(state.modeGuideAction))
            if (guide().tip.id == "book") send(guide().advance())
            repeat(2) {
                assertFalse(guide().tip.speech.contains("Nói"))
                send(guide().advance())
            }
            assertEquals(FirstUse.Target.SUBMIT, guide().tip.target)
            assertEquals("chìa khóa", session.draft)
        }
        with(Scenario(this, initial = Scenario.access.copy(camera = Access.BLOCKED))) {
            send(Action.Open(FeatureMode.SCENE))
            send(requireNotNull(state.modeGuideAction))
            assertTrue(guide().tip.speech.contains("quyền camera"))
            assertTrue(guide().tip.speech.contains("Cài đặt"))
            assertFalse(guide().tip.speech.contains("chọn Chụp", ignoreCase = true))
            send(guide().advance())
            assertFalse(state.walk.enabled)
            assertNotNull(state.modeGuideAction)
            assertTrue(state.permitsInput(Action.Permission(Sensor.CAMERA)))
            send(requireNotNull(state.modeGuideAction))
            send(Action.CloseHints(guide().address))
            assertFalse(state.walk.enabled)
            assertNull(state.prompt)
        }
    }

    @Test fun openingAndClosingTheGuideKeepsThePhotographEveryTurnAndTheUnsentQuestion() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Có gì ở bên trái?")
            ask("Cái ghế màu gì?")
            send(Action.Edit("Còn bên phải thì sao?"))
            val before = session
            val bytes = requireNotNull(retainedFrame)
            send(requireNotNull(state.modeGuideAction))
            for (step in listOf("help-vqa", "review-framing-vqa", "review-asking")) {
                assertEquals(step, guide().tip.id)
                assertFalse(state.permitsInput(Action.Capture))
                send(guide().advance())
            }
            assertEquals(FirstUse.Target.SUBMIT, guide().tip.target)
            assertEquals(before, session)
            send(Action.CloseHints(guide().address))
            send(Action.Confirm(state.promptId))
            assertSame(bytes, retainedFrame)
            assertEquals(before, session)
            send(Action.Edit(""))
            send(requireNotNull(state.modeGuideAction))
            repeat(3) { send(guide().advance()) }
            assertEquals(FirstUse.Route.CHAT, guide().address.route)
            while (guide().canNext) send(guide().advance())
            assertTrue(guide().finishesHere)
            send(Action.CloseHints(guide().address))
            assertNull(state.currentGuide)
            assertNull(state.prompt)
            assertSame(bytes, retainedFrame)
            assertEquals(before.conversation.transcript, session.conversation.transcript)
            assertEquals(Page.FEATURE, state.page)
        }
    }

    @Test fun manualResultReviewFollowsActualPhotoAndResizeAvailabilityWithoutReplayingOtherModes() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Trên bàn có gì?")
            for (mode in FeatureMode.entries.filterNot { it == FeatureMode.OBJECT_FINDER }) {
                val result = if (mode == FeatureMode.VQA) session else session.copy(mode = mode, output = "Kết quả")
                for (reader in listOf(false, true)) {
                    val review = state.copy(
                        session = result,
                        settings = state.settings.copy(access = state.settings.access.copy(touchExploration = reader)),
                        walk = FirstUse.Walk(enabled = true, chapter = mode, replay = true, local = true),
                    )
                    fun choices(model: AssistantState): List<FirstUse.Guide> =
                        (0 until checkNotNull(model.currentGuide).count).map { index ->
                            checkNotNull(model.copy(walk = model.walk.copy(index = index)).currentGuide)
                        }
                    val visible = choices(review)
                    assertTrue(visible.all { it.address.mode == mode && it.local })
                    assertEquals(1, visible.count { it.tip.target == FirstUse.Target.PHOTO })
                    assertEquals(1, visible.count { it.tip.target == FirstUse.Target.RESIZE })
                    assertTrue(visible.last().finishesHere)
                    val photo = visible.single { it.tip.target == FirstUse.Target.PHOTO }
                    assertEquals(reader, photo.tip.speech.contains("chạm đúp"))
                    val compact = review.withGuideLayout(Action.GuideLayout(mode, result.bindGeneration,
                        FirstUse.Layout(photo = false, resize = false, fold = FirstUse.FoldLocation.NONE)))
                    assertTrue(choices(compact).none { it.tip.target in setOf(
                        FirstUse.Target.PHOTO, FirstUse.Target.RESIZE, FirstUse.Target.FOLD,
                    ) })
                    assertTrue(choices(compact).last().finishesHere)
                }
            }
        }
    }
}
