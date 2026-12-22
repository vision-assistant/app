package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TrackingHint
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InteractionTest {
    @Test fun welcomeWaitsForTheCompleteInstallAndDoesNotRunOverErrors() = runTest {
        val server = Install().apply { core = false; vision = false; latency = 100 }
        with(Scenario(this, install = server, freshInstall = true)) {
            assertEquals(Page.SETUP, state.page)
            assertNull(state.currentGuide)
            pass(100)
            assertFalse(state.setup.ready)
            assertNull(state.currentGuide)
            pass(100)
            assertEquals(Page.HOME, state.page)
            assertEquals(FirstUse.Route.WELCOME, state.currentGuide?.address?.route)
            assertEquals(7, state.currentGuide?.count)
            assertNull(state.session)
        }
    }
    @Test fun failedDownloadExposesRetryBeforeTour() = runTest {
        val server = Install().apply { vision = false; nextVlm = ProvisionStatus.NETWORK_ERROR }
        with(Scenario(this, install = server, freshInstall = true)) {
            assertEquals(Page.SETUP, state.page)
            assertTrue(state.setup.failed)
            assertNull(state.currentGuide)
            server.nextVlm = ProvisionStatus.READY
            send(Action.RetrySetup)
            assertTrue(state.setup.ready)
            assertEquals(Page.HOME, state.page)
            assertTrue(state.currentGuide?.home == true)
        }
    }

    @Test fun onlyACurrentExplicitConfirmationCanSkipAndSettingsCanReopen() = runTest {
        with(Scenario(this, freshInstall = true)) {
            val first = requireNotNull(state.currentGuide)
            send(Action.NextHint(first.address))
            assertEquals(first, state.currentGuide)
            send(Action.Settings, Action.Back)
            assertNotEquals(first.address, state.currentGuide?.address)
            send(Action.CloseHints(first.address))
            assertNull(state.prompt)
            val next = requireNotNull(state.currentGuide)
            send(Action.CloseHints(next.address))
            assertEquals(Prompt.SkipGuide, state.prompt)
            val old = state.promptId
            send(Action.DismissPrompt(old))
            assertEquals(next, state.currentGuide)
            assertFalse(state.settings.preferences.hasSeenIntro)
            send(Action.CloseHints(next.address), Action.Confirm(old))
            assertEquals(Prompt.SkipGuide, state.prompt)
            send(Action.Confirm(state.promptId))
            assertTrue(state.settings.preferences.hasSeenIntro)
            assertNull(state.currentGuide)
            send(Action.Settings, Action.OpenIntro)
            assertEquals(Page.HOME, state.page)
            assertTrue(requireNotNull(state.currentGuide).home)
            open(FeatureMode.SCENE)
            assertEquals(FirstUse.Route.FIRSTSHOT, state.currentGuide?.address?.route)
            assertNull(session.photoId)
            assertNull(retainedFrame)
        }
    }

    @Test fun guidanceFollowsTheRealCaptureAndLeavingPreservesItUntilConfirmed() = runTest {
        with(Scenario(this, freshInstall = true)) {
            send(Action.Open(FeatureMode.SCENE))
            assertNull(state.currentGuide)
            feed()
            val before = requireNotNull(state.currentGuide)
            send(Action.NextHint(before.address))
            assertTrue(camera.delivered.isEmpty())
            assertNotEquals(before, state.currentGuide)
            send(Action.Capture)
            val result = requireNotNull(state.currentGuide)
            assertEquals(FirstUse.Route.RESULT, result.address.route)
            assertTrue(result.first)
            val frame = requireNotNull(retainedFrame)
            assertSame(camera.delivered.single(), frame)
            val answer = session.output
            assertTrue(answer.isNotBlank())
            send(Action.NextHint(before.address))
            assertEquals(result, state.currentGuide)
            send(Action.Back)
            assertEquals(Prompt.LeaveResult, state.prompt)
            send(Action.Dismiss)
            assertSame(frame, retainedFrame)
            assertEquals(answer, session.output)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertFalse(frame.isUsable)
            assertNull(state.session)
            open(FeatureMode.SCENE)
            assertNull(state.currentGuide)
            send(Action.Back)
            open(FeatureMode.OCR)
            assertEquals(FirstUse.Route.SHOT, state.currentGuide?.address?.route)
        }
    }
    @Test fun realConversationSurvivesSkipCancelRetakeCancelAndExitCancel() = runTest {
        with(Scenario(this, freshInstall = true)) {
            photo()
            val original = retainedFrame
            assertEquals(FirstUse.Route.ASKING, state.currentGuide?.address?.route)
            send(Action.Edit("Có gì trên bàn?"))
            assertEquals(FirstUse.Route.ASKDRAFT, state.currentGuide?.address?.route)
            vlm.reply = "Một cuốn vở."
            send(Action.Submit)
            vlm.reply = "Bìa màu xanh."
            ask("Bìa màu gì?")
            assertEquals(2, session.conversation.transcript.size)
            assertEquals(FirstUse.Route.CHAT, state.currentGuide?.address?.route)
            send(Action.ToggleChat)
            assertEquals(FirstUse.Route.COLLAPSED, state.currentGuide?.address?.route)
            send(Action.ToggleChat)
            send(Action.CloseHints(requireNotNull(state.currentGuide).address))
            assertEquals(Prompt.SkipGuide, state.prompt)
            send(Action.Dismiss, Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.Dismiss, Action.Back)
            assertEquals(Prompt.LeaveConversation, state.prompt)
            send(Action.Dismiss)
            assertSame(original, retainedFrame)
            assertEquals(2, session.conversation.transcript.size)
            send(Action.CloseHints(requireNotNull(state.currentGuide).address))
            send(Action.Confirm(state.promptId))
            assertNull(state.currentGuide)
            assertEquals(2, session.conversation.transcript.size)
            voice.spoken.clear()
            send(Action.ToggleSpeech)
            assertEquals("Bìa màu xanh.",voice.spoken.last())
            send(Action.ReadAnswer(1))
            assertEquals("Một cuốn vở.",voice.spoken.last())
        }
    }

    @Test fun typedTargetIsNotDiscardedByBackOrReplacedByAnExample() = runTest {
        with(Scenario(this, freshInstall = true)) {
            open(FeatureMode.OBJECT_FINDER)
            assertTrue(session.draft.isEmpty())
            send(Action.Edit("cốc"))
            assertEquals(FirstUse.Route.FINDDRAFT, state.currentGuide?.address?.route)
            send(Action.Back)
            assertEquals(Prompt.LeaveDraft, state.prompt)
            send(Action.Dismiss)
            assertEquals("cốc", session.draft)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertEquals(Page.HOME,state.page)
        }
    }

    @Test fun cannotSubstituteDownloadWhileLeavingOrReusePriorConfirmation() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.failing = true
            vlm.delayMs = 800
            ask("Bên trái có gì?")
            send(Action.Back)
            val id = state.promptId
            pass(850)
            assertEquals(Prompt.LeaveConversation, state.prompt)
            send(Action.DismissPrompt(id), Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.Confirm(id))
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            assertTrue(install.calls.isEmpty())
            send(Action.DismissPrompt(state.promptId), Action.Back)
            send(Action.Confirm(state.promptId))
            assertEquals(Page.HOME, state.page)
        }
    }
    @Test fun speechAndCaptureHaveDistinctOwnership() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.CURRENCY)
            camera.captureWait=600
            send(Action.Capture)
            assertTrue(signals.isEmpty())
            pass(610)
            assertEquals(HapticSignal.CAPTURE_CONFIRM, signals.first())
            val old=retainedFrame
            voice.spoken.clear()
            send(Action.Capture)
            assertSame(old, retainedFrame)
            send(Action.Confirm(state.promptId))
            feed()
            camera.quality=IqaIssue.LOW_DETAIL
            send(Action.Capture)
            pass(610)
            send(Action.ToggleSpeech)
            assertTrue(voice.spoken.joinToString(" ").contains("ảnh trước"))
            assertSame(old, retainedFrame)
            send(Action.AskThisImage)
            assertEquals(Prompt.AskPrevious, state.prompt)
            send(Action.Confirm(state.promptId))
            assertSame(old, retainedFrame)
            assertTrue(session.chatVisible)
        }
    }
    @Test fun neverHideRecordingOrAnAnswerAndNeverReadBackgroundTextUnderModal() = runTest {
        with(Scenario(this)) {
            photo()
            send(Action.Record, Action.TogglePhoto)
            assertTrue(state.recording)
            assertFalse(session.zoomed)
            send(Action.CancelVoice)
            val cancelled = listOf("Ứng dụng đã sẵn sàng.", session.notice)
            assertEquals("Đã hủy thu âm.", session.notice)
            assertEquals(cancelled, voice.spoken)
            vlm.delayMs=600
            ask("Câu 1")
            send(Action.ToggleChat, Action.TogglePhoto, Action.Back)
            pass(620)
            assertFalse(session.collapsed || session.zoomed)
            assertEquals(cancelled, voice.spoken) // No answer or reader cue under the modal.
            assertEquals(Prompt.LeaveConversation, state.prompt)
            send(Action.Dismiss)
            assertEquals(cancelled + vlm.reply, voice.spoken)
        }
    }
    @Test fun draftThenLatestThenChosenAnswer() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.reply="Bên trái."
            ask("Ghế ở đâu?")
            vlm.reply="Bên phải."
            ask("Cửa sổ ở đâu?")
            voice.spoken.clear()
            send(Action.ToggleSpeech)
            assertEquals("Bên phải.",voice.spoken.last())
            send(Action.ReadAnswer(1))
            assertEquals("Bên trái.",voice.spoken.last())
            voice.transcript="Mấy cái ghế?"
            send(Action.Record)
            pass(110)
            send(Action.ToggleSpeech)
            assertTrue(voice.spoken.last().startsWith("Mấy cái ghế"))
            assertEquals(2,session.conversation.transcript.size)
        }
    }
    @Test fun retryNeverOverwritesNewQuestion() = runTest {
        with(Scenario(this)) {
            photo()
            vlm.delayMs=500
            vlm.reply=""
            ask("Câu trước")
            send(Action.Edit("Câu sau"))
            pass(550)
            assertEquals("Câu trước", session.conversation.failedQuestion)
            assertEquals("Câu sau",session.draft)
            vlm.reply="Câu trả lời."
            send(Action.RetryFailedQuestion)
            pass(550)
            assertEquals("Câu trước",session.conversation.transcript.single().userQuestion)
            assertEquals("Câu sau",session.draft)
        }
    }
    @Test fun hastyMotionClearsPositionThenRecoveryRequiresFreshHits() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("cốc"), Action.Submit)
            fun observation(seq:Long,speed:Float) {
                test.backgroundScope.launch {camera.frames.emit(FrameBuffer(4,4,ByteArray(48),clock.currentTime,seq,gyroRmsAtCaptureRadSec=speed))}
                clock.runCurrent()
                pass(600)
            }
            observation(1,0f)
            assertFalse(session.output.contains("Chưa thấy"))
            observation(2,0f)
            assertTrue(session.output.contains("ở giữa"))
            observation(3,2f)
            assertNull(session.search.guidance?.bestBoxNorm)
            observation(4,2f)
            assertTrue(session.output.contains("chậm hơn"))
            observation(5,0f)
            assertNull(session.search.guidance?.bestBoxNorm)
            observation(6,0f)
            assertTrue(session.output.contains("ở giữa"))
            send(Action.StopFinding)
        }
    }
    @Test fun saveIsAlwaysExplicitAndPerPhoto() = runTest {
        with(Scenario(this)) {
            photo()
            send(Action.SavePhoto)
            assertNull(state.prompt)
            send(Action.TogglePhoto, Action.SavePhoto)
            assertEquals(Prompt.SavePhoto, state.prompt)
            send(Action.Dismiss)
            assertEquals(Saving.NONE,session.saving)
            send(Action.SavePhoto)
            send(Action.Confirm(state.promptId))
            assertEquals(Saving.WRITING,session.saving)
            controller.photoSaved(pendingSave(), Saving.SAVED)
            send(Action.SavePhoto)
            assertNull(state.prompt)
            assertEquals(Saving.SAVED, session.saving)
        }
    }

    @Test fun guidanceAndResultReadingAreIndependentAndRecompositionIsSilent() = runTest {
        with(Scenario(this, freshInstall=true, settings=AppPreferences(autoReadResult=false))) {
            voice.spoken.clear()
            val id = requireNotNull(state.currentGuide).address
            val event = Action.PresentHint(id,false,true)
            send(event)
            assertTrue(voice.spoken.isNotEmpty())
            val first = voice.spoken.toList()
            send(event)
            assertEquals(first,voice.spoken)
            send(Action.ReplayHint(id))
            assertEquals(first+first,voice.spoken)
            open(FeatureMode.SCENE)
            send(Action.NextHint(id), Action.ReplayHint(id))
            assertEquals(first+first,voice.spoken)
            send(Action.PresentHint(requireNotNull(state.currentGuide).address,false,false))
            assertTrue(voice.spoken.size>2*first.size)
        }
    }
    @Test fun accessibilityServiceIsTheOnlySpeakerIncludingGuidanceReplay() = runTest {
        with(Scenario(this, freshInstall=true, initial=Scenario.access.copy(touchExploration=true))) {
            val id = requireNotNull(state.currentGuide).address
            send(Action.PresentHint(id,true,false))
            val cue = requireNotNull(state.playback.readerCue)
            assertTrue(cue.viaCoach)
            assertTrue(cue.words.contains("chạm đúp"))
            send(Action.PresentHint(id,true,false))
            assertEquals(cue,state.playback.readerCue)
            send(Action.ReplayHint(id))
            assertTrue(requireNotNull(state.playback.readerCue).serial>cue.serial)
            photo()
            ask("Có ai không?")
            send(Action.ToggleSpeech)
            assertFalse(requireNotNull(state.playback.readerCue).viaCoach)
            assertFalse(state.playback.speaking)
            assertTrue(voice.spoken.isEmpty())
        }
    }
    @Test fun activatingTouchExplorationInterruptsTheInProgressVoice() = runTest {
        with(Scenario(this,freshInstall=true)) {
            voice.spoken.clear()
            voice.speakingMs=5000L
            val id = requireNotNull(state.currentGuide).address
            send(Action.PresentHint(id,false,true))
            assertTrue(state.playback.speaking)
            controller.foreground(Scenario.access.copy(touchExploration=true))
            send(Action.PresentHint(id,false,true),Action.ReplayHint(id))
            assertFalse(state.playback.speaking)
            assertTrue(requireNotNull(state.playback.readerCue).viaCoach)
            pass(6000)
            assertEquals(1,voice.spoken.size)
        }
    }
    @Test fun ordinaryGuidanceWorksInAllModesWhenAutomaticResultsAreOff() = runTest {
        FeatureMode.entries.forEach { mode ->
            with(Scenario(this,settings=AppPreferences(autoReadResult=false))) {
                open(mode)
                val event = Action.GuideVisible(requireNotNull(state.guideKey))
                send(event)
                val once=voice.spoken.toList()
                assertTrue(mode.name,once.isNotEmpty())
                send(event)
                assertEquals(once,voice.spoken)
                send(Action.ToggleSpeech)
                assertTrue(voice.spoken.size>once.size)
            }
        }
    }
    @Test fun rotationRemovesOnlyUnavailableOperationsAndKeepsCurrentPlace() = runTest {
        with(Scenario(this, freshInstall=true)) {
            photo()
            ask("Có vật gì?")
            val bind=session.bindGeneration
            val before=requireNotNull(state.currentGuide)
            val layout=FirstUse.Layout(photo=true, resize=false, fold=FirstUse.FoldLocation.IMAGE_BOTTOM)
            val old = reachGuide("resize")
            assertEquals("resize",old.tip.id)
            send(Action.GuideLayout(FeatureMode.VQA,bind,layout))
            val reduced=requireNotNull(state.currentGuide)
            assertEquals(before.count-1,reduced.count)
            assertEquals("photo", reduced.tip.id)
            send(reduced.advance())
            val fold = requireNotNull(state.currentGuide)
            assertEquals("fold", fold.tip.id)
            assertTrue(fold.tip.body.contains("dưới bên phải"))
            assertTrue(fold.tip.speech.contains("dưới bên phải"))
            send(Action.CloseHints(old.address))
            assertNull(state.prompt)
            send(Action.GuideLayout(FeatureMode.VQA,bind,FirstUse.Layout()))
            val wide=requireNotNull(state.currentGuide)
            assertEquals("fold",wide.tip.id)
            assertEquals(before.count,wide.count)
            send(Action.GuideLayout(FeatureMode.VQA,bind+1,layout))
            assertEquals(wide,state.currentGuide)
        }
    }

    @Test fun zoomedPhotoUsesOneReaderCueAndDoesNotAccidentallySave() = runTest {
        with(Scenario(this, freshInstall=true,initial=Scenario.access.copy(touchExploration=true))) {
            photo()
            send(Action.TogglePhoto)
            val hint=requireNotNull(state.currentGuide)
            assertEquals(FirstUse.Route.ZOOM,hint.address.route)
            send(Action.PresentHint(hint.address,false,false))
            assertTrue(requireNotNull(state.playback.readerCue).viaCoach)
            assertEquals(Saving.NONE,session.saving)
            send(Action.TogglePhoto)
            assertNull(state.playback.readerCue)
            assertTrue(voice.spoken.isEmpty())
        }
    }
    @Test fun oneDecisionPromptSurvivesAnAnswerThatArrivesBehindIt() = runTest {
        with(Scenario(this)) {
            photo()
            voice.spoken.clear()
            vlm.delayMs=600
            ask("Trước mặt có gì?")
            send(Action.Back)
            voice.speakingMs=2500L
            val id=state.promptId
            val cue=Action.PromptVisible(id,"Chọn Ở lại hoặc Rời đi.")
            send(cue,cue)
            assertEquals(1,voice.spoken.size)
            pass(800)
            assertTrue(state.playback.speaking)
            assertTrue(state.playback.deferResult)
            assertEquals(1,voice.spoken.size)
            send(Action.DismissPrompt(id),cue)
            assertFalse(state.playback.deferResult)
            assertTrue(state.playback.speaking)
            assertEquals(2,voice.spoken.size)
            assertEquals(vlm.reply,voice.spoken.last())
            pass(2600)
            assertFalse(state.playback.speaking)
            assertEquals(vlm.reply,session.output)
        }
    }
    @Test fun dialogNeverCompetesWithTouchExplorationAndSpeaksWhenGuidesDisabled() = runTest {
        for (reader in listOf(true, false)) {
            with(Scenario(this, initial = Scenario.access.copy(touchExploration = reader),
                settings = AppPreferences(showGuides = false))) {
                photo()
                send(Action.Back)
                send(Action.PromptVisible(state.promptId, "Ở lại hoặc Rời đi."))
                if (reader) {
                    assertTrue(voice.spoken.isEmpty())
                } else {
                    assertEquals("Ở lại hoặc Rời đi.", voice.spoken.last())
                }
                assertNull(state.playback.readerCue)
            }
        }
    }
    @Test fun skipAlertIsNotAnAutomaticResultAndCannotOutliveConfirmation() = runTest {
        with(Scenario(this,freshInstall=true,settings=AppPreferences(autoReadResult=false))) {
            voice.speakingMs=5000L
            send(Action.CloseHints(requireNotNull(state.currentGuide).address))
            val cue=Action.PromptVisible(state.promptId,"Tiếp tục hoặc Bỏ qua.")
            send(cue)
            assertTrue(state.playback.speaking)
            send(Action.Confirm(state.promptId),cue)
            assertNull(state.currentGuide)
            assertEquals(1,voice.spoken.count { "Tiếp tục hoặc Bỏ qua" in it })
            assertTrue(voice.spoken.any { "Đã bỏ qua hướng dẫn" in it })
            pass(10_000)
            assertFalse(state.playback.speaking)
        }
    }

    @Test fun deep3_keepAwakeCoversBusyRecordingAndSpeakingAfterReady() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false, autoReadResult = true))) {
            assertFalse(state.keepAwake)
            open(FeatureMode.VQA)
            vlm.delayMs = 800
            send(Action.Capture)
            assertNotNull(retainedFrame)
            assertFalse(state.keepAwake)
            voice.speakingMs = 500

            // Recording keeps awake
            voice.listeningMs = 300
            send(Action.Record)
            assertTrue(state.recording)
            assertTrue(state.keepAwake)
            pass(350)
            assertFalse(state.recording)

            // Busy inference keeps awake
            send(Action.Edit("Cái gì?"), Action.Submit)
            assertTrue(session.busy)
            assertTrue(state.keepAwake)
            pass(900)
            // Speaking response keeps awake
            assertTrue(state.playback.speaking)
            assertTrue(state.keepAwake)
            pass(600)
            assertFalse(state.playback.speaking)
            assertFalse(state.keepAwake)
        }
    }

    @Test fun deep7AndAudio5_micAutoStopSetsFinishingAndAudioFocusLostCancelsRecording() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false))) {
            open(FeatureMode.VQA)
            send(Action.Capture)
            voice.listeningMs = 200
            voice.recognizeDelayMs = 400
            send(Action.Record)
            assertEquals(Voice.LISTENING, state.playback.voice)
            pass(250)
            // After mic closes AudioRecord and starts recognition, UI transitions to Voice.FINISHING.
            assertEquals(Voice.FINISHING, state.playback.voice)
            pass(450)
            assertEquals(Voice.QUIET, state.playback.voice)
            assertEquals(listOf(1_400), voice.captureHangoverMs)

            // AUDIO-5: AUDIO_FOCUS_LOST during active recording cancels cleanly to Voice.QUIET.
            send(Action.Edit(""))
            voice.listeningMs = 2000
            voice.recognizeDelayMs = 0
            send(Action.Record)
            assertEquals(Voice.LISTENING, state.playback.voice)
            voice.alerts.emit(SpeechAudioAlert.AUDIO_FOCUS_LOST)
            pass(10)
            assertEquals(Voice.QUIET, state.playback.voice)
        }
    }

    @Test fun deep8_announceProcessingCueEmitsReaderCueUnderTalkBackWhenAutoReadEnabled() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(touchExploration = true),
            settings = AppPreferences(showGuides = false, autoReadResult = true))) {
            open(FeatureMode.SCENE)
            vlm.delayMs = 3000
            send(Action.Capture)
            pass(1600)
            assertEquals("Đang xử lý, vui lòng chờ...", state.playback.readerCue?.words)
            pass(2000)
        }
    }

    @Test fun deep10AndDeep16_editBlockedBehindLeavePromptAndNegativeFinderShowsContextualCue() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false))) {
            photo()
            ask("Đầu tiên")
            send(Action.Edit("Bị bảo vệ"))
            assertEquals("Bị bảo vệ", session.draft)
            send(Action.Back)
            assertTrue(state.prompt is Prompt.LeaveConversation)
            // Editing draft while LeaveConversation dialog is open must be blocked.
            send(Action.Edit("Bị ghi đè"))
            assertEquals("Bị bảo vệ", session.draft)
            send(Action.DismissPrompt(state.promptId))
            send(Action.Back)
            send(Action.Confirm(state.promptId))

            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("đừng tìm cốc"), Action.Submit)
            assertTrue(session.notice.contains("Hãy nhập tên vật cần tìm"))
            assertFalse(session.notice.contains("Chỉ nhập một vật cần tìm"))
        }
    }

    @Test fun uxGuideRewrite_routeOrderTalkBackPruningDelayAndAnchorNotice() = runTest {
        // 1. VQA always announces anchor even when showGuides = true; result + next hint have a clear beat.
        with(Scenario(this, freshInstall = true, settings = AppPreferences(showGuides = true, autoReadResult = true))) {
            voice.spoken.clear()
            voice.speakingMs = 300
            open(FeatureMode.SCENE)
            vlm.reply = "Trước mặt có một cái bàn gỗ."
            send(Action.Capture)
            // First utterance is the result alone (not concatenated with guide text).
            assertEquals(listOf(vlm.reply), voice.spoken)
            pass(310)
            // During the 650ms gap, the guide has not started yet.
            assertEquals(1, voice.spoken.size)
            pass(700)
            // After 650ms pause, the first result hint plays separately.
            assertEquals(2, voice.spoken.size)
            assertTrue(voice.spoken[1].contains("Kết quả", ignoreCase = true))

            send(Action.Back)
            send(Action.Confirm(state.promptId))
            open(FeatureMode.VQA)
            send(Action.Capture)
            assertEquals(DailyText.anchor, session.notice)
        }

        // 2. TalkBack can resize, view and save the photo through accessible controls.
        with(Scenario(this, freshInstall = true, initial = Scenario.access.copy(touchExploration = true))) {
            val welcome = requireNotNull(state.currentGuide)
            assertTrue(welcome.narration(linear = true, left = false, touch = true)
                .contains("chạm hai ngón"))
            val resultSteps = FirstUse.Walk(enabled = true, chapter = FeatureMode.OCR).let { w ->
                val base = state.copy(page = Page.FEATURE, session = Workspace(FeatureMode.OCR, feed = Feed.READY,
                    photoId = FrameBufferVault().replace(FrameBuffer(4, 4, ByteArray(48), 1L, 1L)), output = "Xin chào"),
                    walk = w)
                (0..10).mapNotNull { i -> base.copy(walk = w.copy(index = i)).currentGuide?.tip?.id }.distinct()
            }
            assertEquals(listOf("docInfo", "hearResult", "resize", "photo", "qa", "retake", "exitInfo"), resultSteps)
        }

        // 3. ResultText natural multi-object cue.
        val multi = GuidanceUpdate(
            targetNameVi = "cốc",
            zone = SpatialZone.LEFT,
            zoneChanged = true,
            shouldSpeakReminder = true,
            smoothedCenterX = 0.2f,
            bestBoxNorm = RectNorm(0.1f, 0.2f, 0.3f, 0.4f),
            confidence = 0.9f,
            matchingCount = 2,
            targetSwitched = false,
            frameSeq = 1L,
            hint = TrackingHint.POSITION,
        )
        assertEquals("Có nhiều cốc trong khung hình, vị trí đang theo dõi bên trái.", ResultText.guidance(multi))
    }

    @Test fun nonTalkBackVoiceFeedbackCoversNavigationSettingsPhotoAndVqaWithoutConflict() = runTest {
        // TalkBack OFF + showGuides = false announces entry, togglePhoto, photoSaved, anchor, submit guard.
        with(Scenario(this, settings = AppPreferences(showGuides = false, autoReadResult = true))) {
            open(FeatureMode.VQA)
            assertEquals("Hỏi về ảnh.", voice.spoken.last())
            send(Action.Submit)
            assertEquals("Hãy chụp ảnh trước khi hỏi.", voice.spoken.last())
            send(Action.Capture)
            assertEquals(listOf("Ảnh đã sẵn sàng.", "Hãy nói hoặc gõ câu hỏi."), voice.spoken.takeLast(2))
            send(Action.TogglePhoto)
            assertEquals(listOf("Đang xem ảnh.", "Lưu ảnh ở trên bên phải, Đóng ảnh ở trên bên trái."), voice.spoken.takeLast(2))
            send(Action.SavePhoto)
            send(Action.Confirm(state.promptId))
            controller.photoSaved(pendingSave(), Saving.SAVED)
            clock.runCurrent()
            assertEquals("Đã lưu ảnh.", voice.spoken.last())
            send(Action.TogglePhoto)
            assertEquals("Đã đóng ảnh.", voice.spoken.last())
            send(Action.Back)
            assertEquals(Prompt.LeaveConversation, state.prompt)
            send(Action.Confirm(state.promptId))
            assertEquals("Trang chủ.", voice.spoken.last())

            // Settings, toggles, Permissions, and OTA check speak cleanly.
            send(Action.Settings)
            assertEquals("Cài đặt.", voice.spoken.last())
            send(Action.ToggleAutomatic)
            assertEquals("Đã tắt tự đọc kết quả.", voice.spoken.last())
            send(Action.ToggleContrast)
            assertEquals("Đã bật tương phản cao.", voice.spoken.last())
            send(Action.SetSize(4))
            assertEquals(1.60f, state.settings.preferences.fontScale, .001f)
            assertEquals("Cỡ chữ mức năm trên sáu.", voice.spoken.last())
            send(Action.SetSize(5))
            assertEquals(2f, state.settings.preferences.fontScale, .001f)
            assertEquals("Cỡ chữ mức sáu trên sáu.", voice.spoken.last())
            send(Action.SetTheme(com.visionassistant.domain.task.ThemeMode.DARK))
            assertEquals("Chủ đề tối.", voice.spoken.last())
            send(Action.CheckModelUpdates)
            assertEquals(install.nextOtaResult.messageVi, voice.spoken.last())
            send(Action.Permissions)
            assertEquals("Quyền ứng dụng.", voice.spoken.last())
        }

        // SilentSmoke check when guides off speaks check cue and App ready.
        with(Scenario(this, install = Install().apply { existed = true; smokeDelay = 50L }, settings = AppPreferences(showGuides = false))) {
            assertTrue(voice.spoken.any { "Sắp xong rồi" in it })
            pass(400L)
            assertEquals(Page.HOME, state.page)
            assertTrue(voice.spoken.any { it == "Ứng dụng đã sẵn sàng." })
        }

        // 3. TalkBack ON must never double-speak via Piper across the same actions.
        with(Scenario(this, initial = Scenario.access.copy(touchExploration = true),
            settings = AppPreferences(showGuides = false))) {
            open(FeatureMode.VQA)
            send(Action.Capture, Action.TogglePhoto, Action.TogglePhoto, Action.Settings, Action.ToggleAutomatic)
            assertTrue(voice.spoken.isEmpty())
        }
    }
}
