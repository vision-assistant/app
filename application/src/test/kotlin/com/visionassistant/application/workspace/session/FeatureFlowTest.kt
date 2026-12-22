package com.visionassistant.application.workspace.session

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FeatureFlowTest {
    @Test fun cameraFaultNeverBecomesAClaimAboutThePicture() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            camera.quality = IqaIssue.MEASUREMENT_UNAVAILABLE
            send(Action.Capture)
            assertEquals("Chưa kiểm tra được ảnh. Hãy chụp lại.", session.notice)
            assertTrue(session.output.isEmpty() && !session.busy)
            assertTrue(camera.delivered.single().isWiped)
            assertFalse(camera.torch)
            assertTrue(vlm.full.isEmpty())
            camera.quality = IqaIssue.OK_VALID
            send(Action.Capture)
            assertTrue(session.resultPhotoVisible)
            assertTrue(session.output.isNotBlank())
        }
    }

    @Test fun motionAndImageDetailGiveSeparateInstructions() {
        assertTrue(Instructions.quality(IqaIssue.CAMERA_MOVING).contains("di chuyển"))
        assertTrue(Instructions.quality(IqaIssue.LOW_DETAIL).contains("chưa đủ rõ"))
        assertTrue(Instructions.quality(IqaIssue.MEASUREMENT_UNAVAILABLE).contains("kiểm tra"))
    }

    @Test fun disagreementOnTheLivingRoomMustNeverSpeakAnAmount() = runTest {
        with(Scenario(this)) {
            currencyHead = BanknoteHead.VND_LEXICAL
            detectors.notes = listOf(NoteCandidate(
                RectNorm(.09379655f,.17820725f,.31623206f,.4555527f), 1_000L, .52832073f,
                BanknoteHead.detector.zip(listOf(.334782f,.027080f,.248255f,.021521f,
                    .064556f,.094030f,.076250f,.112364f,.021163f)).toMap(), freeEnergy = -2.57672f
            ))
            open(FeatureMode.CURRENCY)
            voice.spoken.clear()
            send(Action.Capture)
            assertEquals("Chưa xác định được tổng tiền. Hãy tách các tờ và chụp lại.", session.output)
            assertTrue(voice.spoken.isNotEmpty())
            assertFalse(voice.spoken.any { it.contains("đồng") })
            assertEquals(Tone.WARNING, session.noticeTone)
        }
    }

    @Test fun stableReadsTheConfirmedBagAndItsLimitationExactlyOnce() = runTest {
        with(Scenario(this)) {
            currencyHead = BanknoteHead.VND_LEXICAL
            detectors.notes = listOf(50_000L, 100_000L, 100_000L).mapIndexed { i, denomination ->
                NoteCandidate(RectNorm(.1f, .03f+i*.31f, .9f, .30f+i*.31f), denomination, .97f,
                    mapOf(denomination to .97f), freeEnergy = -3f)
            }
            open(FeatureMode.CURRENCY)
            voice.spoken.clear()
            send(Action.Capture)
            assertEquals("Ước tính 250.000 đồng.\n2 tờ 100.000 đồng.\n1 tờ 50.000 đồng.\n" +
                "Chỉ ước tính mệnh giá tiền Việt, không xác thực tiền thật giả.", session.output)
            val spoken = voice.spoken.joinToString(" ")
            assertEquals(1, Regex("không xác thực tiền thật giả", RegexOption.IGNORE_CASE).findAll(spoken).count())
            assertEquals(2, Regex("Ước tính", RegexOption.IGNORE_CASE).findAll(spoken).count())
            assertEquals(Tone.WARNING, session.noticeTone)

            // Second capture in the same Currency session must NOT repeat the disclaimer sentence
            voice.spoken.clear()
            retake()
            assertFalse(session.output.contains("không xác thực tiền thật giả"))
            assertTrue(session.output.startsWith("Ước tính 250.000 đồng."))
        }
    }

    @Test fun stableAndCandidateGiveOnlyTheAmountTheyCanSupport() = runTest {
        with(Scenario(this)) {
            currencyHead = BanknoteHead.VND_LEXICAL
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            assertTrue(session.output.startsWith("Ước tính 10.000 đồng."))
            assertTrue(session.output.contains("Chỉ ước tính mệnh giá tiền Việt, không xác thực tiền thật giả."))
            assertFalse(session.output.contains("ngoại tệ"))
            assertTrue(voice.spoken.isNotEmpty())
            assertEquals(Tone.WARNING,session.noticeTone)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            currencyHead = BanknoteHead.VND_ASCENDING_WITH_OTHER
            open(FeatureMode.CURRENCY)
            val foreign = NoteCandidate(RectNorm(.75f,.05f,.98f,.5f), 500000L, .99f,
                mapOf(500000L to .03f), nonVndProb = .97f)
            detectors.notes += foreign
            send(Action.Capture)
            assertTrue(session.output.startsWith("Chưa đếm đủ. Tạm tính 10.000 đồng."))
            assertTrue(session.output.contains("đã bỏ qua"))
            assertFalse(session.output.contains("500.000"))
            assertEquals(Tone.WARNING, session.noticeTone)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            detectors.notes = listOf(foreign)
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            assertTrue(session.output.startsWith("Chưa xác định được tiền Việt."))
            assertFalse(session.output.contains("0 đồng"))
        }
    }


    @Test
    fun eachSnapshotUsesItsOwnPortAndOnlySuccessfulCaptureReplacesResult() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            assertEquals(vlm.reply, session.output)
            assertEquals("cảnh", vlm.full.single().second)
            val previous = session.output
            camera.quality = IqaIssue.LOW_DETAIL
            retake()
            assertEquals(previous, session.output)
            assertTrue(session.previousResult)
            assertTrue(camera.delivered.last().isWiped)
            assertSame(camera.delivered.first(), retainedFrame)
            assertTrue(session.resultPhotoVisible)
            camera.quality = IqaIssue.OK_VALID
            send(Action.Back)
            assertEquals(Prompt.LeaveResult, state.prompt)
            send(Action.Confirm(state.promptId))
            open(FeatureMode.OCR)
            vlm.reply = "PHÒNG 203\nRoom C"
            send(Action.Capture)
            assertEquals(vlm.reply, session.output)
            assertEquals("đọc", vlm.full.last().second)
            val current = camera.delivered.last()
            assertTrue(camera.delivered.dropLast(1).all { it.isWiped })
            val frameCount = camera.delivered.size
            send(Action.AskThisImage)
            assertEquals(frameCount, camera.delivered.size)
            assertEquals(FeatureMode.VQA, session.mode)
            assertSame(current, retainedFrame)
            assertTrue(session.chatVisible)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertTrue(current.isWiped)
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            assertTrue(session.output.contains("Dừng lại"))
            assertEquals(2, vlm.full.size)
            detectors.signs = emptyList()
            vlm.reply = "Nhà vệ sinh"
            retake()
            assertEquals("biển", vlm.full.last().second)
            assertTrue(session.output.contains(vlm.reply))
            send(Action.Back)
            assertEquals(Prompt.LeaveResult, state.prompt)
            send(Action.Confirm(state.promptId))
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            assertTrue(session.output.contains("đồng"))
            assertEquals(3, vlm.full.size)
            detectors.notes = emptyList()
            retake()
            assertTrue(session.output.contains("Chưa xác định"))
            assertFalse(session.output.contains("0 đồng"))
            send(Action.Back)
            assertEquals(Prompt.LeaveResult, state.prompt)
            send(Action.Confirm(state.promptId))
            assertTrue(camera.delivered.all { it.isWiped })
        }
    }

    @Test
    fun finderStopsReportingPositionWhenImageExpiresThenResetsBackground() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("12345")
            assertFalse(session.following)
            assertTrue(detectors.requested.isEmpty())
            ask("cốc")
            assertTrue(session.following)
            repeat(3) {
                val frame = camera.sample()
                camera.frames.emit(frame)
                pass(10)
                assertTrue(frame.isWiped)
            }
            assertTrue(session.output.contains("giữa"))
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            pass(1_850)
            assertNull(session.search.guidance)
            assertFalse(session.output.contains("giữa"))
            assertTrue(session.following)
            controller.background()
            clock.runCurrent()
            controller.foreground(Scenario.access)
            assertFalse(session.following || state.previewWanted)
            assertTrue(session.search.finderStopped)
            send(Action.RestartCamera)
            assertTrue(state.previewWanted)
            assertTrue(session.output.isBlank())
            assertEquals("cốc", session.draft)
        }
    }

    @Test
    fun dictationCannotOverwriteAnEditEvenWhenTheFieldReturnsToTheSameText() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("ly"), Action.Record)
            assertEquals(Prompt.ReplaceDraft, state.prompt)
            send(Action.Confirm(state.promptId))
            assertTrue(state.recording)
            send(Action.Edit("x"), Action.Edit("ly"))
            pass(105)
            assertFalse(state.recording)
            assertEquals("ly", session.draft)
            assertTrue(session.notice.contains("giữ"))
            send(Action.Record)
            send(Action.Confirm(state.promptId), Action.FinishVoice)
            assertEquals(Voice.FINISHING, state.playback.voice)
            pass(105)
            assertEquals("cốc", session.draft)
            assertFalse(session.following)
            assertEquals(Voice.QUIET, state.playback.voice)
            send(Action.Record)
            send(Action.Confirm(state.promptId), Action.CancelVoice)
            pass(200)
            assertEquals("cốc", session.draft)
            assertFalse(state.recording)
        }
    }

    @Test
    fun touchExplorationAndPiperDoNotAutomaticallySpeakTheSameResultTwice() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(touchExploration = true))) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            assertTrue(state.playback.resultLive)
            assertNull(state.playback.readerCue)
            assertTrue(voice.spoken.isEmpty())
            send(Action.ToggleAutomatic)
            retake()
            assertFalse(state.playback.resultLive)
            assertEquals("Đã có kết quả.", state.playback.readerCue?.words)
            assertTrue(voice.spoken.isEmpty())
            send(Action.ToggleSpeech)
            assertFalse(state.playback.resultLive)
            assertEquals(vlm.reply, state.playback.readerCue?.words)
            assertTrue(voice.spoken.isEmpty())
            voice.isTtsReady = false
            send(Action.ToggleAutomatic)
            retake()
            assertTrue(voice.spoken.isEmpty())
            assertTrue(state.playback.resultLive)
            assertEquals(vlm.reply, session.output)
            assertEquals("", session.notice)
        }
    }

    @Test
    fun unavailableHardwareDoesNotInviteTheUserToTakeAPicture() = runTest {
        with(Scenario(this, initial = DeviceAccess(camera = Access.UNAVAILABLE))) {
            send(Action.Open(FeatureMode.SCENE), Action.ToggleSpeech)
            assertTrue(voice.spoken.isNotEmpty())
            assertTrue(voice.spoken.joinToString(" ").contains("ca mê ra", ignoreCase = true))
            assertTrue(voice.spoken.none { it.contains("chụp", true) })
            assertFalse(state.previewWanted)
            assertTrue(camera.delivered.isEmpty())
        }
    }

    @Test
    fun permissionAndPreviewLossNeverCommitAnUnrequestedFrame() = runTest {
        with(Scenario(this, initial = DeviceAccess())) {
            send(Action.Open(FeatureMode.SCENE), Action.Capture)
            assertEquals(Prompt.Permission(Sensor.CAMERA), state.prompt)
            assertFalse(state.previewWanted)
            send(Action.Confirm(state.promptId))
            assertEquals(SystemRequest.Request(Sensor.CAMERA), controller.systemRequests.first())
            controller.foreground(Scenario.access)
            feed()
            assertTrue(camera.delivered.isEmpty())
            camera.captureWait = 200
            send(Action.Capture)
            controller.foreground(Scenario.access.copy(camera = Access.BLOCKED))
            pass(201)
            assertFalse(session.busy)
            assertFalse(state.previewWanted)
            assertTrue(camera.delivered.isEmpty())
            send(Action.Permission(Sensor.CAMERA))
            assertEquals(SystemRequest.AppSettings, controller.systemRequests.first())
        }
    }

    @Test
    fun memoryPressureStopsTorchAndReleasesModelsButPreservesThePhoto() = runTest {
        with(Scenario(this)) {
            photo()
            val original = retainedFrame
            send(Action.Capture)
            send(Action.Confirm(state.promptId))
            feed()
            camera.quality = IqaIssue.TOO_DARK_ENABLE_TORCH
            send(Action.Capture)
            assertTrue(camera.torch)
            controller.trimMemory()
            pass(800)
            assertFalse(camera.torch)
            assertTrue(session.chatVisible)
            assertSame(original, retainedFrame)
            assertTrue(session.hasPhoto)
            assertTrue(camera.delivered.last().isWiped)
            assertEquals(1, voice.releases)
        }
    }

    @Test
    fun settingsCannotStartMicrophonePermissionAndRecordRequiresConfirmation() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(mic = Access.REQUEST))) {
            send(Action.Settings, Action.Permissions, Action.Permission(Sensor.MIC))
            assertEquals(SystemRequest.AppSettings, controller.systemRequests.first())
            send(Action.Back, Action.Back)
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Permission(Sensor.MIC), Action.Record)
            assertEquals(Prompt.Permission(Sensor.MIC), state.prompt)
            assertFalse(state.recording)
            send(Action.Confirm(state.promptId))
            assertEquals(SystemRequest.Request(Sensor.MIC), controller.systemRequests.first())
            assertFalse(state.recording)
        }
    }

    @Test
    fun previewNamesTheSupportedTargetAndCannotSilentlyDropModifiers() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            send(Action.Edit("ly"))
            assertEquals("cốc", session.search.exactTargetName)
            assertFalse(session.following)
            send(Action.Edit("cốc đỏ"))
            assertNull(session.search.exactTargetName)
            send(Action.Submit)
            assertTrue(state.prompt is Prompt.ConfirmTarget)
            send(Action.Edit("ly"))
            send(Action.Confirm(state.promptId))
            assertNull(state.prompt)
            assertFalse(session.following)
            send(Action.Submit)
            assertTrue(session.following)
            send(Action.Edit("ghế"))
            assertEquals("ly", session.draft)
            assertEquals("cốc", session.search.target?.canonicalVi)
            send(Action.StopFinding)
        }
    }

    @Test
    fun suppressedGuideStillPlaysOnRequestInAllSixModes() = runTest {
        for (mode in FeatureMode.entries) {
            with(Scenario(this, settings = AppPreferences(showGuides = false, autoReadResult = false))) {
                voice.spoken.clear()
                open(mode)
                assertEquals(1, voice.spoken.size)
                voice.spoken.clear()
                send(Action.ToggleSpeech)
                val guide = voice.spoken.joinToString(" ")
                assertTrue(guide.contains(Instructions.guide(session).first().speech.substringBefore('.')))
                assertTrue(guide.contains(Instructions.guide(session).last().speech.substringBefore('.')))
                send(Action.Back)
            }
        }
    }

    private fun Scenario.retake() {
        send(Action.Capture)
        assertEquals(Prompt.ReplacePhoto, state.prompt)
        send(Action.Confirm(state.promptId))
        assertTrue(session.replacement && state.previewWanted)
        feed()
        send(Action.Capture)
    }

    @Test
    fun finishingInferenceDoesNotInvalidateTheDisplayedPhotoOrRequestASecondDecode() = runTest {
        with(Scenario(this)) {
            vlm.delayMs = 500L
            open(FeatureMode.OCR)
            send(Action.Capture)
            pass(50)
            val photo = requireNotNull(session.photoId)
            val captured = camera.delivered.single()
            assertTrue(session.busy)
            assertSame(captured, retainedFrame)
            pass(600)
            assertFalse(session.busy)
            assertSame(photo, session.photoId)
            assertSame(captured, retainedFrame)
            assertTrue(photo.isValid && captured.isUsable)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertFalse(photo.isValid)
            assertTrue(captured.isWiped)
        }
    }

    @Test
    fun fourResultTypesTransferTheSameBufferWithoutRecaptureAndNeverReuseAnOldAnswer() = runTest {
        for (mode in listOf(FeatureMode.SCENE, FeatureMode.OCR, FeatureMode.CURRENCY, FeatureMode.TRAFFIC_SIGN)) {
            with(Scenario(this)) {
                open(mode)
                send(Action.AskThisImage)
                assertEquals(mode, session.mode)
                send(Action.Capture)
                val frame = camera.delivered.single()
                val binding = session.bindGeneration
                assertSame(frame, retainedFrame)
                assertTrue(frame.isUsable && session.resultPhotoVisible)
                assertFalse(state.previewWanted)
                send(Action.TogglePhoto, Action.Back)
                assertFalse(session.zoomed)
                assertSame(frame, retainedFrame)
                send(Action.AskThisImage)
                assertEquals(FeatureMode.VQA, session.mode)
                assertEquals(1, camera.delivered.size)
                assertFalse(state.previewWanted)
                assertTrue(session.conversation.transcript.isEmpty() && session.output.isEmpty())
                assertSame(frame, retainedFrame)
                send(Action.CameraState(binding, Feed.FAILED))
                assertTrue(session.chatVisible)
                ask("Có gì ở giữa?")
                assertEquals(frame.frameSeq, vlm.full.last().first)
                assertTrue(vlm.full.last().second.contains("Có gì ở giữa?"))
                if (session.evidence != null) {
                    assertTrue(vlm.full.last().second.contains("Thông tin nhận diện trước đó"))
                }
                assertEquals(1, session.conversation.transcript.size)
                assertTrue(vlm.continued.isEmpty())
                send(Action.Back, Action.Dismiss)
                assertTrue(frame.isUsable)
                send(Action.Back)
                send(Action.Confirm(state.promptId))
                assertTrue(frame.isWiped && frame.rgbBytes.all { it == 0.toByte() })
                assertEquals(Page.HOME, state.page)
            }
        }
    }

    @Test
    fun cancelledOrBlurryRetakeKeepsThePriorImageButAcceptedRetakeInvalidatesItBeforeInference() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            val first = requireNotNull(retainedFrame)
            send(Action.Capture, Action.AskThisImage)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.Confirm(state.promptId))
            assertTrue(session.replacement)
            assertFalse(session.canReadResult)
            send(Action.Back)
            assertSame(first, retainedFrame)
            camera.quality = IqaIssue.LOW_DETAIL
            retake()
            assertTrue(session.previousResult)
            assertTrue(camera.delivered.last().isWiped)
            assertTrue(first.isUsable)
            camera.quality = IqaIssue.OK_VALID
            vlm.delayMs = 50
            retake()
            assertTrue(first.isWiped && first.rgbBytes.all { it == 0.toByte() })
            assertNotNull(session.photoId)
            assertNotSame(first, retainedFrame)
            assertTrue(session.resultPhotoVisible)
            assertFalse(state.previewWanted)
            send(Action.AskThisImage)
            assertEquals(FeatureMode.SCENE, session.mode)
            pass(55)
            assertSame(camera.delivered.last(), retainedFrame)
            send(Action.AskThisImage)
            ask("Đây là gì?")
            pass(55)
            assertEquals(3L, vlm.full.last().first)
            send(Action.Back)
            send(Action.Confirm(state.promptId))
            assertTrue(camera.delivered.all { it.isWiped })
        }
    }

    @Test
    fun stopAndExitEraseUnclaimedResultButRotationAndTransferFollowOwner() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OCR)
            send(Action.Capture, Action.TogglePhoto)
            val page = requireNotNull(retainedFrame)
            controller.background(changingConfiguration = true)
            controller.foreground(Scenario.access)
            assertSame(page, retainedFrame)
            assertTrue(page.isUsable)
            controller.background()
            assertTrue(page.isWiped && page.rgbBytes.all { it == 0.toByte() })
            assertFalse(session.hasPhoto || session.zoomed || session.canReadResult)
            controller.foreground(Scenario.access)
            send(Action.AskThisImage)
            assertEquals(FeatureMode.OCR, session.mode)
            feed()
            send(Action.Capture)
            send(Action.AskThisImage)
            assertTrue(session.chatVisible)
            val other = requireNotNull(retainedFrame)
            controller.background()
            controller.foreground(Scenario.access)
            assertTrue(other.isUsable && session.chatVisible)
            controller.dispose()
            assertTrue(other.isWiped)
        }
    }

    @Test
    fun failedOrLateInferenceCannotOfferAFrameOrReconnectAnExitedScreen() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OCR)
            vlm.failing = true
            send(Action.Capture)
            assertNull(session.photoId)
            assertNull(retainedFrame)
            assertTrue(camera.delivered.single().isWiped)
            send(Action.Dismiss)
            vlm.failing = false
            vlm.nonCooperative = true
            vlm.delayMs = 240
            send(Action.Capture)
            assertTrue(session.busy)
            send(Action.Back, Action.AskThisImage)
            pass(300)
            assertTrue(camera.delivered.all { it.isWiped })
            assertEquals(Page.HOME, state.page)
            assertNull(state.session)
        }
    }

    @Test
    fun ambiguousSpellingRequiresExplicitConsentAndDoesNotLoseTyping() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("bo")
            val confirm = state.prompt as Prompt.ConfirmTarget
            assertEquals("bò", confirm.target.canonicalVi)
            assertNull(confirm.omitted)
            assertFalse(session.following)
            assertNull(session.search.exactTargetName)
            val oldId = state.promptId
            send(Action.DismissPrompt(oldId))
            assertEquals("bo", session.draft)
            send(Action.Edit("ly"), Action.Confirm(oldId))
            assertFalse(session.following)
            assertEquals("ly", session.draft)
            ask("bo")
            send(Action.Confirm(state.promptId))
            assertTrue(session.following)
            assertEquals("bò", session.search.target?.canonicalVi)
            send(Action.StopFinding, Action.Back)
        }
    }

    @Test
    fun mixedTrafficSignKPlusUAnnouncesWaitingCueForTalkBackAndHandlesEmptySecondaryVlm() = runTest {
        val mixedGate = SignDetectionResult(
            boxes = listOf(DetectionBox(0, "stop", 0.95f, RectNorm(0.1f, 0.2f, 0.3f, 0.5f))),
            placardEdgePassed = false,
            hadAmbiguousMargin = true,
            candidateRoiBox = RectNorm(0.6f, 0.2f, 0.8f, 0.5f),
        )
        val waitCue = com.visionassistant.application.mode.sign.SignInterpretTask.SIGN_MIXED_SECOND_PASS_CUE_VI
        val emptyCue = "Chưa đọc thêm được biển khác."

        // 1. autoReadResult = false, TalkBack OFF: wait cue must appear in notice AND speak via feedback; empty VLM gives closing cue.
        with(Scenario(this, settings = AppPreferences(autoReadResult = false, showGuides = false))) {
            detectors.signGateOverride = mixedGate
            vlm.delayMs = 500L
            vlm.reply = ""
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            pass(50)
            assertEquals(waitCue, session.notice)
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { waitCue in it })

            voice.spoken.clear()
            pass(550)
            assertEquals(emptyCue, session.notice)
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { emptyCue in it })
        }

        // 2. TalkBack ON: wait cue must update notice; empty secondary VLM gives non-silent notice + reader cue.
        with(
            Scenario(
                this,
                initial = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                settings = AppPreferences(autoReadResult = true, showGuides = false),
            ),
        ) {
            detectors.signGateOverride = mixedGate
            vlm.delayMs = 500L
            vlm.reply = ""
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            pass(50)
            assertEquals(waitCue, session.notice)

            pass(550)
            assertEquals(emptyCue, session.notice)
            assertTrue("readerCue=${state.playback.readerCue}", state.playback.readerCue?.words?.contains(emptyCue) == true)
        }

        // 3. autoReadResult = true, TalkBack OFF: stream appends completion cue cleanly without repeating known signs.
        with(Scenario(this, settings = AppPreferences(autoReadResult = true, showGuides = false))) {
            detectors.signGateOverride = mixedGate
            vlm.delayMs = 100L
            vlm.reply = ""
            open(FeatureMode.TRAFFIC_SIGN)
            voice.spoken.clear()
            send(Action.Capture)
            pass(200)
            assertEquals(1, voice.spoken.count { "Dừng lại" in it })
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { waitCue in it })
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { emptyCue in it })
        }

        // 4. Truncated secondary VLM on mixed K+U keeps stream continuity without repeating known or trailing text.
        with(Scenario(this, settings = AppPreferences(autoReadResult = true, showGuides = false))) {
            detectors.signGateOverride = mixedGate
            vlm.delayMs = 50L
            vlm.reply = "Biển phụ ghi khu vực trường học."
            vlm.lastGenerationTruncated = true
            open(FeatureMode.TRAFFIC_SIGN)
            voice.spoken.clear()
            send(Action.Capture)
            pass(200)
            assertTrue(session.output.contains("Dừng lại"))
            assertTrue(session.output.contains("\nNội dung chưa đầy đủ.\nBiển phụ"))
            assertEquals(1, voice.spoken.count { "Dừng lại" in it })
            assertEquals(1, voice.spoken.count { "Biển phụ" in it })
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { it == "Nội dung chưa đầy đủ." })
        }
    }
}
