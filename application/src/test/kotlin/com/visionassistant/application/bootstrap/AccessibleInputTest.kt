package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.VolumeButton
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.volumeBinding
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AccessibleInputTest {
    private fun Scenario.press(key: VolumeButton) {
        send(requireNotNull(state.volumeBinding(key)) { "Unavailable $key on ${state.page}" }.command)
    }
    private fun Scenario.down() = press(VolumeButton.DOWN)
    private fun Scenario.up() = press(VolumeButton.UP)
    private fun Scenario.systemOwnsBoth() = VolumeButton.entries.forEach { assertNull(state.volumeBinding(it)) }

    @Test fun everyShutterAndEveryRetakeUsesTheExistingConfirmation() = runTest {
        for (mode in FeatureMode.entries.filter { it != FeatureMode.OBJECT_FINDER }) {
            with(Scenario(this)) {
                systemOwnsBoth()
                open(mode)
                assertEquals(Action.Capture, state.volumeBinding(VolumeButton.DOWN)?.command)
                down()
                val frame = requireNotNull(retainedFrame)
                assertTrue(session.frozen)
                assertEquals(1, camera.delivered.size)
                down()
                assertEquals(Prompt.ReplacePhoto, state.prompt)
                systemOwnsBoth()
                send(Action.DismissPrompt(state.promptId))
                assertSame(frame, retainedFrame)
                assertTrue(frame.isUsable)
                send(Action.TogglePhoto)
                systemOwnsBoth()
                send(Action.Back)
                down()
                send(Action.Confirm(state.promptId))
                assertTrue(session.replacement)
                assertNull(state.volumeBinding(VolumeButton.DOWN))
                feed()
                down()
                assertFalse(frame.isUsable)
                assertEquals(2, camera.delivered.size)
            }
        }
    }

    @Test fun microphoneAlwaysWinsAndNeverReplacesAnImageOrSubmitsASentence() = runTest {
        for (mode in listOf(FeatureMode.VQA, FeatureMode.OBJECT_FINDER)) {
            with(Scenario(this)) {
                if (mode == FeatureMode.VQA) photo() else open(mode)
                val original = retainedFrame
                send(Action.Record)
                assertEquals(Voice.LISTENING, state.playback.voice)
                up()
                pass(200)
                assertFalse(state.recording)
                assertEquals("", session.draft)
                send(Action.Record)
                down()
                assertEquals(Voice.FINISHING, state.playback.voice)
                assertNull(state.volumeBinding(VolumeButton.DOWN))
                up()
                pass(200)
                assertFalse(state.recording)
                assertTrue(session.draft.isBlank())
                send(Action.Record)
                down()
                pass(200)
                assertSame(original, retainedFrame)
                assertEquals("cốc", session.draft)
                assertTrue(session.conversation.transcript.isEmpty())
                assertFalse(session.following)
                assertNull(state.prompt)
                assertEquals(if (original == null) 0 else 1, camera.delivered.size)
            }
        }
    }

    @Test fun upReadsInstructionsThenDraftAndLatestAnswerEvenWithoutAutomaticVoice() = runTest {
        // Mirror viewModelScope (Main.immediate) for the playback observer. A queued collector
        // can conflate start and stop when a zero-latency engine answers in the same tick.
        val main = backgroundScope + UnconfinedTestDispatcher(testScheduler)
        with(Scenario(this, settings = AppPreferences(showGuides = false, autoReadResult = false), uiScope = main)) {
            voice.speakingMs = 5000
            open(FeatureMode.VQA)
            up()
            assertTrue(state.playback.speaking)
            assertTrue(voice.spoken.last().contains("Bước"))
            up()
            assertFalse(state.playback.speaking)
            down()
            val photo = retainedFrame
            send(Action.Edit("Có gì trên bàn?"))
            up()
            assertTrue(voice.spoken.last().contains("trên bàn"))
            up()
            down()
            assertEquals(1, session.conversation.transcript.size)
            assertSame(photo, retainedFrame)
            vlm.reply = "Một chiếc bát."
            send(Action.Edit("Còn gì nữa?"))
            down()
            assertEquals(2, session.conversation.transcript.size)
            assertFalse(state.playback.speaking)
            assertFalse(voice.spoken.any { it.contains("bát") })
            up()
            assertTrue(voice.spoken.last().contains("bát"))
            up()
            assertFalse(state.playback.speaking)
            assertFalse(state.settings.preferences.autoReadResult)
        }
    }

    @Test fun downStopsOnlyTheOperationItWasMeantToStop() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OCR)
            camera.captureWait = 2000
            down()
            val first = state.volumeBinding(VolumeButton.DOWN)?.command
            assertTrue(first is Action.StopOperation)
            down()
            assertFalse(session.busy)
            down()
            send(first!!)
            assertEquals(Operation.CAPTURING, session.operation)
            pass(2000)
            assertTrue(session.frozen)
            assertEquals(1, camera.delivered.size)
        }
    }

    @Test fun aHeldKeyCanNeverReinterpretTheIntentAcrossDraftDialogOrVoiceChanges() = runTest {
        with(Scenario(this)) {
            photo()
            send(Action.Edit("A"))
            val before = state.volumeBinding(VolumeButton.DOWN)
            send(Action.Edit("B"), Action.Edit("A"))
            assertNotEquals(before, state.volumeBinding(VolumeButton.DOWN))
            val retyped = state.volumeBinding(VolumeButton.DOWN)
            send(Action.Capture)
            systemOwnsBoth()
            send(Action.Back)
            assertNotEquals(retyped, state.volumeBinding(VolumeButton.DOWN))
            controller.background()
            systemOwnsBoth()
            controller.foreground(Scenario.access.copy(touchExploration = true))
            systemOwnsBoth()
            send(Action.ToggleSpeech)
            assertEquals("A", state.playback.readerCue?.words)
            assertFalse(state.playback.speaking)
        }
    }

    @Test fun emptyFinderDoesNotOpenAMicAndTypedTargetCanStartStopAndRestart() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            down()
            assertFalse(state.recording)
            assertTrue(voice.spoken.isNotEmpty())
            send(Action.Edit("ly"))
            down()
            assertTrue(session.following)
            down()
            assertTrue(session.search.finderStopped)
            assertNull(session.search.guidance)
            down()
            assertEquals(Feed.OPENING, session.feed)
            feed()
            assertEquals("ly", session.draft)
            down()
            assertTrue(session.following)
            down()
        }
    }

    @Test fun temporarySettingsKeepDraftAndPhotoButStopTheCameraAndDisableBackgroundCommands() = runTest {
        with(Scenario(this, freshInstall = true)) {
            photo()
            val original = retainedFrame
            send(Action.Edit("Màu gì?"))
            val help = state.currentGuide?.tip?.id
            send(Action.Settings)
            systemOwnsBoth()
            assertEquals(Page.SETTINGS, state.page)
            assertNull(state.currentGuide)
            assertFalse(state.previewWanted)
            send(Action.Permissions, Action.Capture, Action.Record, Action.Submit, Action.Edit("Bị đổi"))
            assertEquals(Page.PERMISSIONS, state.page)
            assertNull(state.prompt)
            send(Action.Back, Action.ToggleVolumeShortcuts, Action.Back)
            assertEquals(Page.FEATURE, state.page)
            assertTrue(session.chatVisible)
            assertSame(original, retainedFrame)
            assertEquals("Màu gì?", session.draft)
            assertEquals(help, state.currentGuide?.tip?.id)
            assertFalse(state.settings.preferences.volumeShortcuts)
            systemOwnsBoth()
            send(Action.Settings, Action.ToggleVolumeShortcuts, Action.Back)
            down()
            assertTrue(session.conversation.transcript.isNotEmpty())
        }
    }

    @Test fun openingSettingsWhileSearchingOrUsingALampStopsEnergyUseAndDoesNotRestartFinder() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.ChangeLight(session.bindGeneration, true))
            assertTrue(camera.torch)
            send(Action.Edit("cốc"), Action.Submit, Action.Settings)
            assertFalse(camera.torch)
            assertFalse(session.following)
            assertFalse(state.keepAwake)
            send(Action.Back)
            assertTrue(session.search.finderStopped)
            assertEquals("cốc", session.draft)
            assertFalse(state.previewWanted)
        }
    }

    @Test fun unlistedObjectRunsInF5VisualSonarWithoutDialogAndStopsImmediately() = runTest {
        with(
            Scenario(
                this,
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 500L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.reply = "Bên trái bàn có bình tưới cây."
            ask("bình tưới")
            assertNull(state.prompt)
            assertTrue(session.following)
            assertEquals("bình tưới", session.search.sonarTargetVi)
            assertEquals(FeatureMode.OBJECT_FINDER, session.mode)

            pass(200L)
            assertEquals(1, vlm.full.size)
            assertTrue(vlm.full.single().second.contains("bình tưới"))
            assertEquals("Bên trái bàn có bình tưới cây.", session.output)
            assertTrue(HapticSignal.CAPTURE_CONFIRM in signals)
            assertTrue(HapticSignal.RESULT_READY in signals)
            assertTrue(HapticSignal.THINKING_PULSE in signals)
            val joined = voice.spoken.joinToString(" ")
            assertTrue(joined.contains("Đang tìm bình tưới. Hãy hướng máy về một góc và giữ yên khi nghe tiếng bíp."))
            assertTrue(joined.contains("Hãy xoay sang góc khác rồi giữ yên."))

            send(Action.StopFinding)
            assertFalse(session.following)
            assertTrue(session.search.finderStopped)
            assertNull(session.search.sonarTargetVi)
        }

        // Visual Sonar in active F5 still speaks via Piper even when autoReadResult == false.
        with(
            Scenario(
                this,
                settings = AppPreferences(autoReadResult = false, showGuides = false),
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 500L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.reply = "Bên phải có chiếc điều khiển."
            ask("điều khiển")
            pass(200L)
            assertTrue(voice.spoken.any { "Bên phải có chiếc điều khiển." in it })
            send(Action.StopFinding)
        }

        // Visual Sonar intro cue must finish before first scan cue ("Giữ yên máy.") runs.
        with(
            Scenario(
                this,
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 500L),
            )
        ) {
            voice.speakingMs = 400L
            vlm.delayMs = 250L
            vlm.reply = "Trước mặt có hộp kính."
            open(FeatureMode.OBJECT_FINDER)
            voice.spoken.clear()
            ask("hộp kính")
            pass(200L)
            assertTrue("Intro must be speaking at 200ms: ${voice.spoken}", voice.spoken.any { "Đang tìm hộp kính" in it })
            assertFalse("Scan cue must NOT interrupt unfinished intro before 400ms: ${voice.spoken}",
                voice.spoken.any { it == "Giữ yên máy." })
            pass(1_250L)
            assertTrue("First scan runs cleanly after intro finishes: ${voice.spoken}", voice.spoken.any { it == "Giữ yên máy." })
            assertTrue("Scan answer speaks cleanly: ${voice.spoken}", voice.spoken.any { "Trước mặt có hộp kính." in it })
            send(Action.StopFinding)
        }
    }

    @Test fun blindF4HandoffUpdatesNoticeAndSpeaksSafelyWithoutTalkBackClash() = runTest {
        with(Scenario(this, initial = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))) {
            detectors.signs = emptyList()
            vlm.delayMs = 500L
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            pass(10L)
            assertEquals(com.visionassistant.application.mode.sign.SignInterpretTask.SIGN_VLM_HANDOFF_PROMPT_VI, session.notice)
            assertTrue(voice.spoken.isEmpty())
            pass(600L)
            assertEquals(vlm.reply, session.output)
        }
        with(Scenario(this, settings = AppPreferences(autoReadResult = false))) {
            detectors.signs = emptyList()
            vlm.delayMs = 500L
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            pass(10L)
            assertEquals(com.visionassistant.application.mode.sign.SignInterpretTask.SIGN_VLM_HANDOFF_PROMPT_VI, session.notice)
            assertTrue(voice.spoken.any { com.visionassistant.application.mode.sign.SignInterpretTask.SIGN_VLM_HANDOFF_PROMPT_VI in it })
            pass(600L)
        }
    }

    @Test fun blockedMotionAbortedCaptureAndEmptyQueryNeverLeakToVlm() = runTest {
        with(
            Scenario(
                this,
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 500L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            for (value in listOf("", "??", "đừng tìm cốc", "cốc và bò")) {
                ask(value)
                assertNull(state.prompt)
                assertTrue(camera.delivered.isEmpty())
            }
            camera.quality = IqaIssue.CAMERA_MOVING
            ask("tẩy")
            pass(200L)
            assertTrue(session.following)
            assertTrue(vlm.full.isEmpty())
            assertTrue(session.notice.contains("di chuyển"))
            assertNull(session.photoId)
            assertNull(retainedFrame)
            send(Action.StopFinding)
            assertFalse(session.following)
            assertTrue(session.finder && !session.busy)
            assertTrue(session.conversation.transcript.isEmpty())
        }
    }

    @Test fun firstUseDoesNotTeachUnavailableVolumeControls() = runTest {
        for (reader in listOf(true, false)) for (enabled in listOf(true, false)) {
            with(Scenario(this, settings = AppPreferences(volumeShortcuts = enabled),
                initial = Scenario.access.copy(touchExploration = reader), freshInstall = true)) {
                open(FeatureMode.SCENE)
                val text = reachGuide("scene").tip.speech
                assertEquals(!reader && enabled, "giảm âm lượng" in text)
                assertEquals(reader, "chạm đúp" in text)
                assertEquals(!reader && enabled, state.volumeBinding(VolumeButton.DOWN) != null)
            }
        }
    }

    @Test fun holdingAReplyReadsExactlyThatPairAndTappingAgainStopsWithoutChangingTheDraft() = runTest {
        for (talkBack in listOf(false, true)) with(Scenario(this,
            initial = Scenario.access.copy(touchExploration = talkBack),
            settings = AppPreferences(showGuides = false, autoReadResult = false))) {
            photo()
            vlm.reply = "Cửa sổ ở bên trái."
            ask("Cửa sổ ở đâu?")
            vlm.reply = "Bàn bằng gỗ."
            ask("Bàn làm bằng gì?")
            send(Action.Edit("Đang sửa"))
            voice.speakingMs = 100
            send(Action.ReadAnswer(1, includeQuestion = true))
            if (talkBack) {
                val receipt = requireNotNull(state.playback.readerCue)
                assertEquals(1, receipt.turn)
                assertTrue(receipt.words.contains("ở đâu"))
                assertTrue(receipt.words.contains("ở bên trái"))
                assertFalse(receipt.words.contains("gỗ"))
                assertTrue(voice.spoken.isEmpty())
            } else {
                assertEquals(1, state.playback.playingTurn)
                pass(1000)
                val record = voice.spoken.joinToString(" ")
                assertTrue(record, record.contains("ở đâu") && record.contains("ở bên trái"))
                assertFalse(record.contains("gỗ"))
                assertNull(state.playback.playingTurn)
                send(Action.ReadAnswer(2))
                assertEquals(2, state.playback.playingTurn)
                send(Action.ReadAnswer(2))
                assertFalse(state.playback.speaking)
                assertNull(state.playback.playingTurn)
            }
            assertEquals("Đang sửa", session.draft)
            assertEquals(2, session.conversation.transcript.size)
            assertEquals(1, camera.delivered.size)
        }
    }

    @Test fun pressingUpStopsGuidanceThenReplaysOnlyThatStep() = runTest {
        with(Scenario(this, freshInstall = true)) {
            voice.speakingMs = 4000
            open(FeatureMode.SCENE)
            val tip = requireNotNull(state.currentGuide)
            send(Action.PresentHint(tip.address, linear = false, left = false))
            assertTrue(state.readingHint)
            val words = voice.spoken.last()
            up()
            assertFalse(state.playback.speaking)
            up()
            assertTrue(state.readingHint)
            assertEquals(words, voice.spoken.last())
            assertEquals(tip.address, state.currentGuide?.address)
            assertFalse(camera.torch)
        }
    }

    @Test fun backStopsVisualSonarBeforeLeaveDraftDialogCanOwnTheScreen() = runTest {
        with(
            Scenario(
                this,
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.delayMs = 500L
            ask("bình tưới")
            assertTrue(session.following)
            send(Action.Back)
            pass(600L)
            assertNull(state.prompt)
            assertTrue(session.finder && !session.busy)
            assertEquals("bình tưới", session.draft)
            assertTrue(session.conversation.transcript.isEmpty())
            assertNull(session.photoId)
            assertNull(retainedFrame)
            assertEquals("Đã dừng tìm.", session.notice)
            assertEquals(session.notice, voice.spoken.last())
            send(Action.Back)
            assertEquals(Prompt.LeaveDraft, state.prompt)
        }
    }

    @Test fun intentionalStopsAndBadInputHaveOneAudibleOwnerEvenWithTipsOff() = runTest {
        for (reader in listOf(false, true)) with(Scenario(this,
            initial = Scenario.access.copy(touchExploration = reader),
            settings = AppPreferences(showGuides = false, autoReadResult = false))) {
            open(FeatureMode.OBJECT_FINDER)
            voice.spoken.clear()
            fun checkFeedback() {
                assertTrue(session.notice.isNotBlank())
                if (reader) {
                    assertTrue(voice.spoken.isEmpty())
                    assertNull(state.playback.readerCue)
                } else assertEquals(session.notice, voice.spoken.last())
            }
            send(Action.Record, Action.CancelVoice)
            checkFeedback()
            ask("???")
            checkFeedback()
            ask("ly")
            if (!reader) assertEquals(Instructions.status(session, state.playback.voice), voice.spoken.takeLast(3).joinToString(" "))
            send(Action.StopFinding)
            checkFeedback()
            assertEquals(if (reader) 0 else 6, voice.spoken.size)
        }
    }

    @Test fun confirmationCanBeReplayedWithTipsOffButNeverAcceptedByTheSpeakerOrStaleActions() = runTest {
        for (reader in listOf(false, true)) with(Scenario(this, initial = Scenario.access.copy(touchExploration = reader),
            settings = AppPreferences(showGuides = false, autoReadResult = false))) {
            photo()
            voice.spoken.clear()
            val anchor = retainedFrame
            send(Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            val cue = Action.PromptVisible(state.promptId, "Chụp ảnh mới? Chọn Giữ ảnh hoặc Mở camera.")
            val manual = cue.copy(manual = true)
            voice.speakingMs = 3000
            send(cue)
            if (reader) {
                assertTrue(voice.spoken.isEmpty())
                send(manual)
            } else {
                // Dialog prompt speaks immediately even with guides off, and deduplicates same promptId.
                pass(6800)
                assertEquals(listOf("Chụp ảnh mới?", "Chọn Giữ ảnh hoặc Mở ca mê ra."), voice.spoken)
                voice.spoken.clear()
                send(cue)
                assertTrue(voice.spoken.isEmpty())
                send(manual)
            }
            assertEquals(!reader, state.playback.speaking)
            assertEquals(if (reader) emptyList() else listOf("Chụp ảnh mới?"), voice.spoken)
            send(manual)
            assertFalse(state.playback.speaking)
            assertSame(anchor, retainedFrame)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            systemOwnsBoth()
            pass(3500)
            assertEquals(if (reader) 0 else 1, voice.spoken.size)
            send(manual)
            pass(6800)
            if (!reader) assertEquals("Chụp ảnh mới? Chọn Giữ ảnh hoặc Mở ca mê ra.", voice.spoken.drop(1).joinToString(" "))
            val before = voice.spoken.toList()
            send(Action.DismissPrompt(cue.id), Action.Back, manual)
            assertEquals(Prompt.LeaveConversation, state.prompt)
            assertEquals(before, voice.spoken)
        }
    }

    @Test fun losingAnOldTargetDoesNotRepeatTheNewDirectionOnTheNextIdenticalFrame() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false))) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            suspend fun frame() {
                camera.frames.emit(camera.sample())
                pass(65)
            }
            repeat(4) { frame() }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            detectors.objects = listOf(
                DetectionBox(0, "cup", .98f, RectNorm(.01f, .1f, .12f, .6f)),
                DetectionBox(0, "cup", .80f, RectNorm(.86f, .1f, .97f, .6f)))
            frame()
            assertTrue(session.search.guidance?.targetSwitched == true)
            assertTrue(session.output.contains("Đã đổi vật"))
            val events = voice.spoken.toList()
            repeat(5) { frame() }
            assertFalse(session.output.contains("Đã đổi vật"))
            assertTrue(session.output.contains("bên trái"))
            assertEquals(events, voice.spoken)
            up()
            assertTrue(voice.spoken.last().contains("bên trái"))
            assertEquals(1, voice.spoken.count { it.contains("Đã đổi vật") })
            send(Action.StopFinding)
        }
    }

    @Test fun continuousFinderWaitsForSpeechBeforeTrackingAndCancelsTheWaitOnStop() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false))) {
            open(FeatureMode.OBJECT_FINDER)
            voice.spoken.clear()
            voice.speakingMs = 2_500L
            ask("cốc")
            pass(2_000L) // Longer than the watchdog, shorter than the first clause.
            assertEquals(0, camera.frames.subscriptionCount.value)
            assertTrue(voice.spoken.first().startsWith("Đang tìm cốc"))
            assertFalse(session.search.trackingExpired)
            assertTrue(session.output.isBlank())
            send(Action.StopFinding)
            pass(12_000L)
            assertFalse(session.following)
            assertEquals(0, camera.frames.subscriptionCount.value)

            send(Action.RestartCamera)
            feed()
            voice.spoken.clear()
            ask("cốc")
            pass(2_501L)
            assertEquals(0, camera.frames.subscriptionCount.value)
            assertEquals("Đang tìm cốc. Lia máy chậm quanh bạn.", voice.spoken.joinToString(" "))
            pass(2_500L)
            assertEquals(1, camera.frames.subscriptionCount.value)
            repeat(4) {
                camera.frames.emit(camera.sample())
                pass(65L)
            }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            send(Action.StopFinding)
            assertEquals(0, camera.frames.subscriptionCount.value)
        }
    }

    @Test fun liveFinderSpeaksDistanceNoteOnceAndNotFoundReminderAfterFiveSeconds() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false))) {
            open(FeatureMode.OBJECT_FINDER)
            detectors.objects = emptyList()
            voice.spoken.clear()
            ask("cốc")
            assertEquals(
                "Đang tìm cốc. Lia máy chậm quanh bạn; máy chỉ báo hướng theo khung hình, không đo khoảng cách.",
                voice.spoken.joinToString(" "),
            )
            voice.spoken.clear()

            suspend fun emitEmpty(stepMs: Long) {
                pass(stepMs)
                camera.frames.emit(camera.sample())
                pass(10L)
            }

            // Confirm 1st NOT_FOUND cleanly, then stay within frame TTL (< 1800ms) for < 5s -> no reminder yet.
            emitEmpty(100L)
            repeat(3) { emitEmpty(1_000L) }
            assertFalse(voice.spoken.any { it.contains("hãy lia chậm sang hướng khác") })

            // Cross 5s continuous NOT_FOUND without exceeding TTL -> speaks non-repeating angle reminder.
            repeat(2) { emitEmpty(1_000L) }
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { it == "Chưa thấy cốc, hãy lia chậm sang hướng khác." })

            send(Action.StopFinding)
            send(Action.RestartCamera)
            feed()
            voice.spoken.clear()

            // Second live search in the same F5 session omits the first-time distance disclaimer.
            ask("cốc")
            assertEquals("Đang tìm cốc. Lia máy chậm quanh bạn.", voice.spoken.joinToString(" "))
            send(Action.StopFinding)
        }
    }
}
