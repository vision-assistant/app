package com.visionassistant.application.api

import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ListeningGuideTest {
    @Test fun theIntroductionReadsEveryLineInOrderIncludingThePhotoAndQuestionStages() = runTest {
        for (mode in FeatureMode.entries) {
            for (typing in listOf(false, true)) for (tones in listOf(false, true)) {
                val mic = if (typing) Access.BLOCKED else Access.GRANTED
                val options = AppPreferences(hapticFeedback = tones, autoReadResult = false)
                with(Scenario(this, initial = Scenario.access.copy(mic = mic), settings = options)) {
                    open(mode)
                    fun checkCard() {
                        val steps = Instructions.guide(session, mic, tones)
                        val entry = Instructions.entry(session, mic, tones)
                        var from = 0
                        for ((i, step) in steps.withIndex()) {
                            val words = "Bước ${i + 1}. ${step.line}."
                            val at = entry.indexOf(words, startIndex = from)
                            assertTrue("$mode $words missing or out of order in $entry", at >= 0)
                            from = at + words.length
                        }
                        if (!tones) assertFalse(entry.contains("bíp") || entry.contains("rung"))
                        if (typing) assertFalse("Nói" in entry)
                        voice.spoken.clear()
                        val visit = Action.GuideVisible(requireNotNull(state.guideKey))
                        send(visit)
                        val once = voice.spoken.toList()
                        assertTrue(once.isNotEmpty())
                        send(visit)
                        assertEquals(once, voice.spoken)
                        if (mode == FeatureMode.VQA && !session.chatVisible) {
                            val heard = once.joinToString(" ")
                            assertTrue(heard, "Hướng máy về vật cần hỏi" in heard)
                            assertTrue(heard, "Giữ máy ổn định" in heard)
                            assertTrue(heard, "Chọn Chụp ở giữa hàng dưới" in heard)
                        }
                    }
                    checkCard()
                    if (mode == FeatureMode.VQA) {
                        send(Action.Capture)
                        checkCard()
                    }
                }
            }
        }
    }

    @Test fun aHoldStartsOneLessonAndEitherStopCommandCancelsTheRestInEveryMode() = runTest {
        for (mode in FeatureMode.entries) with(Scenario(this, settings = AppPreferences(
            autoReadResult = false, showGuides = false, volumeShortcuts = true,
        ))) {
            open(mode)
            voice.speakingMs = 200
            for (physical in listOf(false, true)) {
                voice.spoken.clear()
                send(Action.HearInstructions)
                assertTrue(state.readingGuide)
                pass(450)
                assertTrue(state.playback.speaking)
                assertTrue(voice.spoken.joinToString(" "), voice.spoken.joinToString(" ").contains("thả tay"))
                val stop = if (physical) requireNotNull(state.volumeBinding(VolumeButton.UP)).command else Action.ToggleSpeech
                send(stop)
                assertFalse(state.playback.speaking)
                val spoken = voice.spoken.toList()
                pass(15_000)
                assertEquals(spoken, voice.spoken)
            }
            voice.speakingMs = 0
            voice.spoken.clear()
            send(Action.HearInstructions)
            val entire = voice.spoken.joinToString(" ")
            assertTrue(entire, "Hướng dẫn" in entire && "Quay lại" in entire)
            assertTrue(entire, if (session.finder) "Dừng tìm" in entire else "Chụp lại" in entire)
            assertFalse(state.playback.speaking)
            assertEquals(mode, session.mode)
        }
    }

    @Test fun readerReceivesOneCompleteLessonWithoutPiperOrInappVolumeKeys() = runTest {
        for (mode in FeatureMode.entries) {
            val device = Scenario.access.copy(touchExploration = true, mic = Access.BLOCKED)
            with(Scenario(this, initial = device, settings = AppPreferences(hapticFeedback = false))) {
                open(mode)
                if (mode == FeatureMode.VQA) {
                    send(Action.Capture)
                    ask("Có gì trên bàn?")
                    send(Action.Edit("Còn gì nữa?"))
                }
                val before = session
                send(Action.HearInstructions)
                val words = requireNotNull(state.playback.readerCue).words
                assertTrue(words, "chạm đúp" in words && "Hành động" in words && "Quay lại" in words)
                assertFalse(words, "bíp" in words || "rung" in words || "Nói" in words || "nhấn nhanh" in words)
                assertEquals(before, session)
                assertTrue(voice.spoken.isEmpty())
                assertNull(state.volumeBinding(VolumeButton.UP))
                if (mode == FeatureMode.VQA) {
                    assertTrue(words, "Giữ máy ổn định" in words && "câu trả lời mới nhất" in words)
                    send(Action.ToggleSpeech)
                    assertEquals(session.draft, state.playback.readerCue?.words)
                }
            }
        }
    }

    @Test fun framesAndTheStaleWatchdogCannotCutOffALessonOrReplayAnOldPosition() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            repeat(4) { camera.frames.emit(camera.sample()); pass(65) }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            voice.speakingMs = 500
            voice.spoken.clear()
            signals.clear()
            send(Action.HearInstructions)
            assertNull(session.search.guidance)
            camera.framingRevision.value++
            repeat(5) {
                val frame = camera.sample()
                camera.frames.emit(frame)
                pass(500)
                assertFalse(frame.isUsable)
            }
            assertTrue(state.playback.speaking && session.following)
            assertTrue(voice.spoken.joinToString(" ").contains("tạm dừng tìm"))
            assertTrue(signals.isEmpty())
            assertFalse(session.search.trackingExpired)
            send(Action.ToggleSpeech)
            assertFalse(state.playback.speaking)
            assertNull(session.search.guidance)
            repeat(4) { camera.frames.emit(camera.sample()); pass(65) }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            send(Action.StopFinding)
        }
    }

    @Test fun anInFlightScanCannotOverrideExplicitHelpEvenIfGenerationIgnoresCancellation() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.delayMs = 3_000
            vlm.nonCooperative = true
            vlm.reply = "Ảnh cũ."
            ask("bình tưới")
            pass(1_200)
            assertEquals(1, vlm.full.size)
            voice.speakingMs = 400
            voice.spoken.clear()
            signals.clear()
            send(Action.HearInstructions)
            camera.framingRevision.value++
            pass(4_000)
            assertTrue(state.playback.speaking && session.following)
            assertFalse(voice.spoken.joinToString(" ").contains("Ảnh cũ"))
            assertTrue(signals.isEmpty())
            assertEquals(1, vlm.full.size)
            assertTrue(camera.delivered.none { it.isUsable })
            vlm.delayMs = 0
            vlm.reply = "Ảnh mới."
            voice.speakingMs = 0
            send(Action.ToggleSpeech)
            pass(2_500)
            assertTrue(vlm.full.size > 1)
            assertTrue(voice.spoken.joinToString(" ").contains("Ảnh mới"))
            send(Action.StopFinding)
        }
    }

    @Test fun aReaderChangeBackgroundAndLeavingSearchNeverStrandTheTrackerOnPause() = runTest {
        val reader = Scenario.access.copy(touchExploration = true)
        with(Scenario(this, initial = reader)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            send(Action.HearInstructions)
            assertTrue(state.searchPausedForReader)
            controller.foreground(Scenario.access)
            pass(30)
            assertFalse(state.searchPausedForReader)
            assertTrue(session.following)
            repeat(4) { camera.frames.emit(camera.sample()); pass(65) }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            controller.foreground(reader)
            send(Action.HearInstructions)
            assertTrue(state.searchPausedForReader)
            controller.background()
            pass(100)
            assertNull(state.playback.readerCue)
            assertFalse(state.searchPausedForReader)
            assertFalse(state.foreground)
            controller.foreground(reader)
            pass(100)
            assertFalse(state.searchPausedForReader)
            assertFalse(state.playback.readerCue?.holdsSearch == true)
        }
    }

    @Test fun talkBackHoldsBothSearchPathsUntilAnExplicitResumeAndDoesNotReadOldPositions() = runTest {
        val access = Scenario.access.copy(touchExploration = true)
        for (target in listOf("cốc", "bình tưới")) {
            with(Scenario(this, initial = access)) {
                open(FeatureMode.OBJECT_FINDER)
                ask(target)
                val tracker = target == "cốc"
                if (tracker) repeat(4) { camera.frames.emit(camera.sample()); pass(65) }
                else pass(1_200)
                send(Action.HearInstructions)
                val cue = requireNotNull(state.playback.readerCue)
                assertTrue(cue.holdsSearch && state.searchPausedForReader)
                assertFalse(state.permitsInput(Action.HearInstructions))
                send(Action.HearInstructions)
                assertSame(cue, state.playback.readerCue)
                assertTrue(cue.words.contains("Tiếp tục tìm"))
                assertFalse(state.playback.speaking)
                assertNull(session.search.guidance)
                val scans = vlm.full.size
                signals.clear()
                camera.framingRevision.value++
                repeat(6) {
                    if (tracker) {
                        val frame = camera.sample()
                        camera.frames.emit(frame)
                        pass(65)
                        assertFalse(frame.isUsable)
                    }
                    pass(800)
                }
                assertEquals(scans, vlm.full.size)
                assertTrue(signals.isEmpty())
                assertSame(cue, state.playback.readerCue)
                assertFalse(session.search.trackingExpired)
                send(Action.ToggleSpeech)
                assertFalse(state.searchPausedForReader)
                if (tracker) {
                    repeat(5) { camera.frames.emit(camera.sample()); pass(65) }
                    assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
                } else {
                    pass(2_500)
                    assertTrue(vlm.full.size > scans)
                }
                send(Action.HearInstructions)
                assertTrue(state.searchPausedForReader)
                send(Action.StopFinding)
                assertFalse(state.searchPausedForReader)
                assertFalse(session.following)
                assertTrue(voice.spoken.isEmpty())
            }
        }
    }
}
