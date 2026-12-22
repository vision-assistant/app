package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.FeatureMenu
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.currentGuide
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ThemeMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Uses controller actions and fake engine ports. Never pre-populate a result to advance a trip. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GuidedJourneyTest {
    private fun Scenario.tip() = requireNotNull(state.currentGuide) { "No guide on " + state.page + " " + state.session?.mode }
    private fun Scenario.next() = send(Action.NextHint(tip().address))
    private fun Scenario.leave() {
        send(Action.Back)
        check(state.prompt != null)
        send(Action.Confirm(state.promptId))
    }

    @Test fun shutterRemainsUsableWhileItsExplanationIsPlaying() = runTest {
        for (explore in listOf(false, true)) {
            with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = explore))) {
                voice.speakingMs = 4_000
                open(FeatureMode.SCENE)
                val start = reachGuide("scene")
                assertEquals("scene", start.tip.id)
                assertEquals(FirstUse.Target.CAPTURE, start.tip.target)
                send(Action.PresentHint(start.address, false, false))
                assertEquals(explore, state.playback.readerCue?.viaCoach == true)
                assertEquals(!explore, state.readingHint)
                send(Action.Capture)
                assertTrue(session.resultPhotoVisible)
                assertTrue(tip().presentsResult)
                assertTrue(session.output.isNotEmpty())
                if (explore) {
                    assertTrue(voice.spoken.isEmpty())
                    assertTrue(requireNotNull(state.playback.readerCue).words.contains(session.output))
                }
                send(Action.StopHint(start.address))
                assertTrue(session.resultPhotoVisible)
                assertEquals(!explore, state.playback.speaking)
            }
        }
    }

    @Test fun onlyTheOwnerStopsPlaybackAndAStaleStopCannotInterruptTheNextStep() = runTest {
        with(Scenario(this, freshInstall = true)) {
            voice.speakingMs = 5_000
            open(FeatureMode.SCENE)
            val first = tip().address
            send(Action.PresentHint(first, false, false))
            assertTrue(state.readingHint)
            val n = voice.spoken.size
            send(Action.StopHint(first))
            assertFalse(state.playback.speaking)
            assertEquals(n, voice.spoken.size)
            send(Action.ReplayHint(first))
            assertTrue(state.readingHint)
            next()
            val second = tip().address
            send(Action.PresentHint(second, false, false), Action.StopHint(first))
            assertTrue(state.readingHint)
            send(Action.ToggleSpeech)
            assertTrue(state.playback.speaking)
            assertEquals(SpeechPurpose.FEATURE, state.playback.speechPurpose)
            send(Action.StopHint(second))
            assertTrue(state.playback.speaking)
            send(Action.ToggleSpeech)
            assertFalse(state.playback.speaking)
            assertEquals(SpeechPurpose.NONE, state.playback.speechPurpose)
        }
    }

    @Test fun settingsExplainTheScreenReaderSpeedWithoutOfferingAnUnavailableSample() = runTest {
        with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = true))) {
            send(Action.Settings)
            repeat(tip().count) {
                val hint = tip()
                if (hint.tip.id == "settingsSpeed") {
                    assertFalse(hint.tip.body.contains("Nghe thử"))
                    send(Action.PresentHint(hint.address, false, false))
                    assertTrue(requireNotNull(state.playback.readerCue).words.contains("tốc độ riêng"))
                    assertTrue(voice.spoken.isEmpty())
                    return@runTest
                }
                next()
            }
            fail("Missing speed control")
        }
    }

    @Test fun speechCanBeCorrectedWithoutLosingTheGuideOrSendingAQuestion() = runTest {
        val seen = listOf("SCENE", "VQA", "OCR", "CURRENCY")
        for (explore in listOf(false,true)) for (finding in listOf(true,false)) {
            val settings = AppPreferences(guidedModes=seen.take(if (finding) 4 else 1).toSet())
            with(Scenario(this, freshInstall=true, settings=settings,
                initial=Scenario.access.copy(touchExploration=explore))) {
                open(if (finding) FeatureMode.OBJECT_FINDER else FeatureMode.VQA)
                if (!finding) send(Action.Capture)
                voice.spoken.clear()
                voice.transcript = if (finding) "Ok rồi" else "Bình hoa có màu gì?"
                send(Action.Record,Action.FinishVoice)
                pass(130)
                assertFalse(state.recording)
                assertEquals(voice.transcript,session.draft)
                assertFalse(session.following)
                assertTrue(session.conversation.transcript.isEmpty())
                assertEquals(if (finding) "scanTip" else "draft", tip().tip.id)
                val phrase = if (explore) requireNotNull(state.playback.readerCue).words else voice.spoken.joinToString(" ")
                assertTrue(phrase, phrase.contains(if (finding) "Ok rồi" else "Bình hoa có màu gì", true))
                assertTrue(phrase, phrase.contains(if (finding) "Chọn Tìm" else "Chọn Gửi", true))
                if (explore) {
                    assertTrue(voice.spoken.isEmpty())
                    assertTrue(requireNotNull(state.playback.readerCue).viaCoach)
                } else assertNull(state.playback.readerCue)
                if (finding) assertEquals("startFind", reachGuide("startFind").tip.id)
                send(Action.Edit(if (finding) "cốc" else "Trên bàn có gì?"))
                assertNull(state.playback.readerCue)
                send(Action.Submit)
                if (finding) {
                    assertTrue(session.following)
                    assertEquals("cốc",session.search.target?.canonicalVi)
                    send(Action.StopFinding)
                } else {
                    assertEquals("Trên bàn có gì?",session.conversation.transcript.single().userQuestion)
                }
                leave()
            }
        }
    }

    @Test fun completeSixRealActionsAndSettingsBeforePersistingDone() = runTest {
        with(Scenario(this, freshInstall = true)) {
            while (tip().overview != null) send(tip().advance())
            val order = listOf(FeatureMode.SCENE, FeatureMode.VQA, FeatureMode.OCR, FeatureMode.CURRENCY,
                FeatureMode.OBJECT_FINDER, FeatureMode.TRAFFIC_SIGN)
            order.forEachIndexed { index, mode ->
                assertEquals(mode, tip().open)
                assertEquals(index, tip().address.index)
                assertFalse(tip().canNext)
                next()
                assertEquals(Page.HOME,state.page)
                open(mode)
                if (mode == FeatureMode.OBJECT_FINDER) {
                    assertEquals("book", tip().tip.id)
                    reachGuide("fieldFind")
                    send(Action.Edit("cốc"))
                    assertEquals("centerTone", tip().tip.id)
                    next()
                    assertEquals("slowTone", tip().tip.id)
                    next()
                    assertEquals("startFind",tip().tip.id)
                    assertFalse(tip().canNext)
                    send(Action.Submit)
                    assertTrue(session.following)
                    send(Action.StopFinding)
                    assertEquals("nextFind",tip().tip.id)
                } else {
                    val shutter = tip()
                    assertEquals(FeatureMenu[mode].lessonId, shutter.tip.id)
                    assertEquals(FirstUse.Target.CAPTURE, shutter.tip.target)
                    next()
                    assertEquals("book", tip().tip.id)
                    assertEquals(FirstUse.Target.HELP, tip().tip.target)
                    if (mode == FeatureMode.SCENE) {
                        next()
                        for (id in listOf("speakHelp", "auto", "lamp", "shotTone", "keys")) {
                            assertEquals(id, tip().tip.id)
                            if (id == "lamp") assertEquals(FirstUse.Target.LAMP, tip().tip.target)
                            if (tip().canNext) next()
                        }
                    }
                    val last = tip()
                    assertFalse(last.canNext)
                    next()
                    assertEquals(last, tip())
                    send(Action.Capture)
                    if (mode == FeatureMode.VQA) {
                        assertTrue(session.conversation.transcript.isEmpty())
                        send(Action.Edit("Mặt bàn có gì?"))
                        assertEquals("draft",tip().tip.id)
                        next()
                        assertTrue(session.conversation.transcript.isEmpty())
                        send(Action.Submit)
                        assertEquals("Mặt bàn có gì?",session.conversation.transcript.single().userQuestion)
                    } else assertTrue(session.resultPhotoVisible)
                    assertTrue(tip().presentsResult)
                }
                leave()
                assertFalse(state.settings.preferences.hasSeenIntro)
                assertEquals(order.take(index+1).map { it.name }.toSet(), state.settings.preferences.guidedModes)
            }
            assertEquals("settingsHome",tip().tip.id)
            send(Action.Settings)
            assertEquals(13,tip().count)
            val seen = mutableSetOf<String>()
            while (true) {
                val current = tip()
                assertTrue(seen.add(current.tip.id))
                if (current.tip.id == "settingsPermissions") {
                    send(Action.Permissions)
                    assertEquals("permCamera",tip().tip.id)
                    next()
                    assertEquals("permMic",tip().tip.id)
                    next()
                    assertEquals("permReturn",tip().tip.id)
                    send(Action.Back)
                    assertEquals("settingsWifi", tip().tip.id)
                    continue
                }
                if (!tip().canNext) break
                next()
                assertTrue(seen.size <= 13)
            }
            assertEquals(13,seen.size)
            assertTrue("settingsKeys" in seen)
            assertTrue("settingsWifi" in seen)
            assertTrue("settingsUpdate" in seen)
            assertEquals("finishSettings",tip().tip.id)
            assertFalse(state.settings.preferences.hasSeenIntro)
            send(Action.Back)
            assertEquals(Page.HOME,state.page)
            assertTrue(state.settings.preferences.hasSeenIntro)
            assertNull(state.currentGuide)
            send(Action.Settings, Action.OpenIntro)
            while (tip().overview != null) send(tip().advance())
            assertEquals(FeatureMode.SCENE,tip().open)
            open(FeatureMode.SCENE)
            send(Action.Capture)
            leave()
            assertEquals(FeatureMode.VQA,tip().open)
            assertTrue(state.settings.preferences.hasSeenIntro)
        }
    }

    @Test fun incompleteQuestionAndFailedCaptureDoNotCountAndSettingsPreserveProgress() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.SCENE)
            vlm.failing = true
            send(Action.Capture)
            assertFalse(session.resultPhotoVisible)
            send(Action.Back)
            assertTrue(state.settings.preferences.guidedModes.isEmpty())
            vlm.failing = false
            open(FeatureMode.SCENE)
            send(Action.Capture)
            assertTrue(session.resultPhotoVisible)
            send(Action.AskThisImage)
            assertEquals("book", tip().tip.id)
            next()
            assertEquals("ask",tip().tip.id)
            assertTrue(session.conversation.transcript.isEmpty())
            leave()
            assertEquals(setOf("SCENE"),state.settings.preferences.guidedModes)
            assertEquals(FeatureMode.VQA,tip().open)
            send(Action.Settings, Action.SetTheme(ThemeMode.DARK))
            next()
            val before = tip()
            controller.background()
            controller.foreground(Scenario.access)
            clock.runCurrent()
            assertEquals(before,tip())
            send(Action.Back)
            assertEquals(FeatureMode.VQA,tip().open)
            assertEquals(ThemeMode.DARK, state.settings.preferences.themeMode)
        }
    }

    @Test fun restoreNextChapterWithoutAMicrophoneAndNoPhantomProgress() = runTest {
        with(Scenario(this, freshInstall = true, initial = DeviceAccess(Access.GRANTED, Access.UNAVAILABLE),
            settings = AppPreferences(guidedModes = setOf("SCENE")))) {
            assertEquals(FeatureMode.VQA,tip().open)
            photo()
            assertEquals("askField",tip().tip.id)
            assertFalse(tip().canNext)
            send(Action.Edit("Cái gì?"))
            assertEquals(FirstUse.Target.SUBMIT,tip().tip.target)
            leave()
            assertEquals(FeatureMode.VQA,tip().open)
            open(FeatureMode.OBJECT_FINDER)
            assertEquals("book", tip().tip.id)
            next()
            assertEquals("fieldFind",tip().tip.id)
            send(Action.Edit("cốc"))
            leave()
            assertEquals(setOf("SCENE"),state.settings.preferences.guidedModes)
        }
    }

    @Test fun cancelOrConfirmSettingsCommandsWithoutChangingUnrelatedPreferences() = runTest {
        with(Scenario(this, freshInstall = true)) {
            send(Action.Settings)
            val initial = tip()
            send(Action.ToggleGuides)
            assertEquals(Prompt.DisableGuide,state.prompt)
            send(Action.Dismiss)
            assertEquals(initial,tip())
            assertTrue(state.settings.preferences.showGuides)
            send(Action.OpenIntro)
            assertEquals(Prompt.RestartGuide,state.prompt)
            send(Action.Confirm(state.promptId))
            while (tip().overview != null) send(tip().advance())
            assertEquals(FeatureMode.SCENE,tip().open)
            send(Action.Settings,Action.ToggleGuides)
            assertEquals(Prompt.DisableGuide,state.prompt)
            send(Action.Confirm(state.promptId))
            assertNull(state.currentGuide)
            assertTrue(state.settings.preferences.hasSeenIntro)
            assertFalse(state.settings.preferences.showGuides)
            send(Action.OpenIntro)
            while (tip().overview != null) send(tip().advance())
            assertEquals(FeatureMode.SCENE,tip().open)
            send(Action.CloseHints(tip().address))
            send(Action.Confirm(state.promptId))
            assertFalse(state.settings.preferences.showGuides)
            assertNull(state.currentGuide)
        }
    }
}
