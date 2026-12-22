package com.visionassistant.application.api

import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DailyHelpTest {
    @Test fun aLiveWarningRunsOnlyOncePerVisitWithoutStartingARecognitionJob() = runTest {
        for (mode in FeatureMode.entries) with(Scenario(this)) {
            open(mode)
            camera.dimPreview.value = true
            pass(1)
            assertTrue(Instructions.lightAdvice(state).orEmpty().contains("trên bên phải"))
            assertTrue(voice.spoken.any { it.contains("Thiếu sáng") })
            assertTrue(vlm.full.isEmpty() && camera.torchCalls.isEmpty() && camera.delivered.isEmpty())
            camera.dimPreview.value = false
            pass(1)
            assertNull(Instructions.lightAdvice(state))
            camera.dimPreview.value = true
            pass(1)
            assertEquals(1, voice.spoken.count { it.contains("Thiếu sáng") })
            send(Action.ChangeLight(session.bindGeneration, true))
            assertNull(Instructions.lightAdvice(state))
            send(Action.Back)
            pass(1)
            assertFalse(camera.torch)
        }
    }

    @Test fun disabledOrAbsentControlsAreNeverIncludedInHelp() = runTest {
        for (mic in listOf(Access.UNAVAILABLE, Access.BLOCKED)) with(Scenario(this, initial = Scenario.access.copy(mic=mic))) {
            camera.torchState.value = CameraLight.UNAVAILABLE
            open(FeatureMode.OBJECT_FINDER)
            assertFalse(state.lightAvailable)
            assertFalse(Instructions.help(state, session).contains("Nói"))
            assertFalse(Instructions.guide(session, mic).any { it.line.contains("Nói") })
            camera.dimPreview.value = true
            pass(1)
            assertFalse(Instructions.lightAdvice(state).orEmpty().contains("đèn"))
            send(Action.HearInstructions)
            assertTrue(voice.spoken.any { "Gõ" in it })
            assertFalse(voice.spoken.any { "đèn" in it || "Nói" in it })
            send(Action.Back)
            photo()
            assertFalse(Instructions.help(state, session).contains("Nói"))
            ask("Có gì trên bàn?")
            assertTrue(Instructions.help(state,session).contains("gõ vào ô"))
        }
    }

    @Test fun darknessWhileTypingOrRecordingMustNotDismissOrReadOverTheDraft() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("cốc"))
            camera.dimPreview.value = true
            pass(10)
            assertNull(Instructions.lightAdvice(state))
            send(Action.HearInstructions)
            assertEquals("cốc", session.draft)
            assertFalse(voice.spoken.any { it.contains("Thiếu sáng") })
            assertTrue(voice.spoken.any { it.contains("tên vật") })
            send(Action.Edit(""),Action.Record)
            assertTrue(state.recording)
            val n = voice.spoken.size
            send(Action.HearInstructions, Action.ChangeLight(session.bindGeneration,true))
            assertEquals(n, voice.spoken.size)
            assertFalse(camera.torch)
        }
    }

    @Test fun aReaderOwnsLiveHintsAndAnExplicitGuideNeverOverwritesTheAnswer() = runTest {
        with(Scenario(this,initial=Scenario.access.copy(touchExploration=true))) {
            open(FeatureMode.VQA)
            camera.dimPreview.value = true
            pass(3)
            assertNotNull(Instructions.lightAdvice(state))
            assertTrue(voice.spoken.isEmpty())
            assertNull(state.playback.readerCue)
            send(Action.Capture)
            assertNull(Instructions.lightAdvice(state))
            ask("Có gì?")
            val reply = session.replayText
            send(Action.HearInstructions)
            assertTrue(state.playback.readerCue?.words?.contains("câu trả lời mới nhất") == true)
            assertEquals(reply,session.replayText)
            send(Action.ToggleSpeech)
            assertEquals(reply,state.playback.readerCue?.words)
            assertTrue(voice.spoken.isEmpty())
        }
    }

    @Test fun suppressedHintsDoNotSilenceARealCameraFailure() = runTest {
        with(Scenario(this, settings=AppPreferences(showGuides=false,autoReadResult=false))) {
            voice.spoken.clear()
            open(FeatureMode.OCR)
            assertEquals(listOf("Đọc văn bản."), voice.spoken)
            voice.spoken.clear()
            camera.dimPreview.value = true
            pass(1)
            assertNull(Instructions.lightAdvice(state))
            assertTrue(voice.spoken.isEmpty())
            camera.quality = IqaIssue.TOO_DARK_NO_TORCH
            send(Action.Capture)
            assertTrue(voice.spoken.any { it.contains("sáng hơn") })
            assertFalse(session.canReadResult)
        }
    }
}
