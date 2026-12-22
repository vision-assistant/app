package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.delivery.BatchModelSmoke
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.delivery.ModelSmoke
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.IqaIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UxRecoveryAndAccessibilityTest {
    @Test
    fun downloadMilestonesAreThrottledWithoutSpammingEveryPercent() = runTest {
        val timing = SessionTimingPolicy(
            downloadProgressStepPercent = 25,
            downloadProgressMinIntervalMs = 5_000L,
        )
        var coreReady = false
        val provisioner = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = coreReady
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 1))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 12))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 25)) // only 2s elapsed -> throttled!
                delay(4_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 52)) // >= 5s elapsed -> 50% milestone!
                delay(5_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 78)) // >= 5s elapsed -> 75% milestone!
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.VERIFYING, 100))
                coreReady = true
                emit(ProvisionProgress(ProvisionStatus.READY, 100))
            }
        }
        val smoke = ModelSmoke { _, _ -> SmokeResult.PASS }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val camera = Camera { testScheduler.currentTime }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = coreReady
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), VoicePort(), models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), timing,
            )
        }
        val milestones = mutableListOf<String>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ctl.state.collect { s ->
                val cue = s.setup.milestoneCue
                if (cue.isNotBlank() && milestones.lastOrNull() != cue) milestones += cue
            }
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(15_000L)
        testScheduler.runCurrent()
        collector.cancel()

        assertTrue("setup=${ctl.state.value.setup}, milestones=$milestones", ctl.state.value.setup.ready)
        assertTrue("milestones=$milestones", milestones.any { "bắt đầu tải" in it })
        assertFalse("25% within minIntervalMs must be throttled: $milestones", milestones.any { "25 phần trăm" in it })
        assertTrue("milestones=$milestones", milestones.any { "50 phần trăm" in it })
        assertTrue("milestones=$milestones", milestones.any { "75 phần trăm" in it })
        assertTrue("milestones=$milestones", milestones.any { "kiểm tra lần cuối" in it })
        assertTrue(milestones.size <= 5)
    }

    @Test
    fun processingOver1500msEmitsStatusCueAndThinkingPulseAndCancelsCleanly() = runTest {
        with(Scenario(this, timing = SessionTimingPolicy(processingCueDelayMs = 1_500L))) {
            open(FeatureMode.SCENE)
            vlm.delayMs = 2_200L
            send(Action.Capture)
            pass(1_000L)
            assertFalse(session.notice.contains("Đang xử lý, vui lòng chờ"))
            pass(550L) // total 1550ms > 1500ms
            assertEquals("Đang xử lý, vui lòng chờ...", session.notice)
            assertTrue(signals.contains(HapticSignal.THINKING_PULSE))
            assertTrue(voice.spoken.any { "Đang xử lý, vui lòng chờ" in it })
            pass(700L) // finishes at 2200ms
            assertFalse(session.busy)
            assertEquals(vlm.reply, session.output)
        }
    }

    @Test
    fun plainVietnameseSetupErrorOffersSingleRetryAndNoTechnicalJargon() = runTest {
        val server = Install().apply { core = false; vision = false; nextCore = ProvisionStatus.NETWORK_ERROR }
        with(Scenario(this, install = server)) {
            assertTrue(state.setup.failed)
            val cue = state.setup.milestoneCue
            assertTrue(cue.contains("Mất kết nối mạng"))
            assertTrue(cue.contains("Tải lại"))
            assertFalse(cue.contains("SHA", ignoreCase = true))
            assertFalse(cue.contains("HTTP", ignoreCase = true))
            assertFalse(cue.contains("QNN", ignoreCase = true))
            server.nextCore = ProvisionStatus.READY
            send(Action.RetrySetup)
            assertTrue(state.setup.ready)
            assertEquals(Page.HOME, state.page)
        }
    }

    @Test
    fun cameraEmptyResultSttAndPermissionDeniedNeverLeaveDeadEnds() = runTest {
        with(Scenario(this)) {
            // 1. Camera failed in idle -> clear explanation + retry step
            open(FeatureMode.SCENE)
            feed(Feed.FAILED)
            assertTrue(session.notice.contains("Chưa mở được camera"))
            assertTrue(session.notice.contains("Thử lại"))
            send(Action.RestartCamera)
            feed(Feed.READY)
            assertEquals("", session.notice)

            // 2. Empty OCR result -> what happened + next step
            send(Action.Back)
            open(FeatureMode.OCR)
            vlm.reply = "   "
            send(Action.Capture)
            assertTrue(session.output.contains("Chưa đọc được chữ"))
            assertTrue(session.output.contains("chụp lại"))

            // 3. Unclear STT -> what happened + next step
            send(Action.Back)
            if (state.prompt != null) send(Action.Confirm(state.promptId))
            open(FeatureMode.OBJECT_FINDER)
            val customVoice = voice
            customVoice.transcript = "   "
            send(Action.Record)
            pass(150L)
            assertTrue(session.notice.contains("Chưa nghe rõ"))
            assertTrue(session.notice.contains("gõ"))

            // 4. Denied camera permission -> Permission prompt with 1-tap escape
            send(Action.Back)
            open(FeatureMode.SCENE)
            controller.foreground(DeviceAccess(Access.REQUEST, Access.GRANTED))
            send(Action.Capture)
            assertEquals(Prompt.Permission(Sensor.CAMERA), state.prompt)
            send(Action.Dismiss)
            assertNull(state.prompt)
        }
    }

    @Test
    fun mutedVolumeAndBecomingNoisyAlertsSurfaceCleanAccessibleWarnings() = runTest {
        val alerts = MutableSharedFlow<SpeechAudioAlert>(extraBufferCapacity = 4)
        val speech = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override val audioAlerts = alerts
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }
        val install = Install()
        val camera = Camera { testScheduler.currentTime }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = install.tier)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(
                camera, Vision(), Detectors(), speech, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.runCurrent()
        ctl.send(Action.Open(FeatureMode.SCENE))
        testScheduler.runCurrent()

        alerts.emit(SpeechAudioAlert.MUTED_VOLUME)
        testScheduler.runCurrent()
        assertEquals("Âm lượng thiết bị đang tắt. Hãy tăng âm lượng để nghe kết quả.", ctl.state.value.session?.notice)
        assertEquals("Âm lượng thiết bị đang tắt. Hãy tăng âm lượng để nghe kết quả.", ctl.state.value.playback.readerCue?.words)

        alerts.emit(SpeechAudioAlert.AUDIO_BECOMING_NOISY)
        testScheduler.runCurrent()
        assertEquals("Đã ngắt tai nghe, đã dừng phát tiếng.", ctl.state.value.session?.notice)
        assertFalse(ctl.state.value.playback.speaking)

        alerts.emit(SpeechAudioAlert.AUDIO_FOCUS_LOST)
        testScheduler.runCurrent()
        assertEquals(
            "Không thể phát tiếng vì ứng dụng khác đang dùng âm thanh.",
            ctl.state.value.session?.notice,
        )
        assertEquals(
            "Không thể phát tiếng vì ứng dụng khác đang dùng âm thanh.",
            ctl.state.value.playback.readerCue?.words,
        )
    }

    @Test
    fun specificAudioAlertDoesNotLeakAndSuppressSubsequentUnrelatedTtsFailure() = runTest {
        val alerts = MutableSharedFlow<SpeechAudioAlert>(extraBufferCapacity = 4)
        var ttsReady = true
        val speech = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady get() = ttsReady
            override val isSttReady = true
            override val audioAlerts = alerts
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                alerts.emit(SpeechAudioAlert.AUDIO_BECOMING_NOISY)
                return false
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }
        val install = Install()
        val camera = Camera { testScheduler.currentTime }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true))
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = install.tier)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(
                camera, Vision(), Detectors(), speech, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()
        ctl.send(Action.Open(FeatureMode.SCENE))
        ctl.send(Action.CameraState(ctl.state.value.session!!.bindGeneration, Feed.READY))
        testScheduler.runCurrent()

        // 1. Trigger AUDIO_BECOMING_NOISY during playback -> specific headset cue wins, no generic overwrite.
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertEquals("Đã ngắt tai nghe, đã dừng phát tiếng.", ctl.state.value.session?.notice)

        // 2. Subsequent unrelated TTS unavailable failure MUST NOT be suppressed by sticky state.
        ttsReady = false
        ctl.send(Action.ToggleSpeech)
        testScheduler.runCurrent()
        assertEquals(
            "Chưa phát được âm thanh. Kiểm tra loa hoặc dùng trình đọc màn hình.",
            ctl.state.value.session?.notice,
        )
    }

    @Test
    fun firstUseReplacePhotoAndAskUnlistedHaveOneTapEscape() = runTest {
        with(Scenario(this, freshInstall = true)) {
            // FirstUse guide -> 1-tap CloseHints -> 1-tap Confirm("Bỏ qua") or Dismiss("Tiếp tục")
            val homeGuide = requireNotNull(state.currentGuide)
            send(Action.CloseHints(homeGuide.address))
            assertEquals(Prompt.SkipGuide, state.prompt)
            send(Action.DismissPrompt(state.promptId))
            assertNull(state.prompt)

            // ReplacePhoto -> 1-tap DismissPrompt("Giữ ảnh") keeps photo
            photo()
            send(Action.Capture)
            assertEquals(Prompt.ReplacePhoto, state.prompt)
            send(Action.DismissPrompt(state.promptId))
            assertNull(state.prompt)
            assertTrue(session.chatVisible)

            // ConfirmTarget -> 1-tap DismissPrompt("Sửa tên") keeps draft
            send(Action.Back)
            if (state.prompt != null) send(Action.Confirm(state.promptId))
            open(FeatureMode.OBJECT_FINDER)
            ask("bo")
            assertTrue(state.prompt is Prompt.ConfirmTarget)
            send(Action.DismissPrompt(state.promptId))
            assertNull(state.prompt)
            assertEquals("bo", session.draft)
        }
    }

    @Test
    fun setupScreenStallFreeRetryOnInternalCancellationOrSmokeFailure() = runTest {
        var throwChildCancelOnDownload = true
        var throwChildCancelOnSmoke = false
        var verified = false
        val provisioner = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = verified
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 30))
                if (throwChildCancelOnDownload) {
                    throw CancellationException("stream cancelled internally")
                }
                verified = true
                emit(ProvisionProgress(ProvisionStatus.READY, 100))
            }
        }
        val smoke = ModelSmoke { model, _ ->
            if (throwChildCancelOnSmoke && model == ModelRole.VISION_LANGUAGE) {
                throw CancellationException("smoke child aborted")
            }
            SmokeResult.PASS
        }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val camera = Camera { testScheduler.currentTime }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = verified
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), VoicePort(), models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        // 1. Internal CancellationException during download must NOT stall spinner; surfaces NETWORK_ERROR + retry.
        assertTrue(ctl.state.value.setup.failed)
        assertEquals(ProvisionStatus.NETWORK_ERROR, ctl.state.value.setup.progress.status)
        assertTrue(ctl.state.value.setup.milestoneCue.contains("Tải lại"))

        // 2. Retry advances to smoke; internal CancellationException in smoke surfaces INTERRUPTED without stalling CHECKING.
        throwChildCancelOnDownload = false
        throwChildCancelOnSmoke = true
        ctl.send(Action.RetrySetup)
        testScheduler.runCurrent()
        assertTrue(ctl.state.value.setup.failed)
        assertEquals(SmokeResult.INTERRUPTED, ctl.state.value.setup.smoke?.results?.get(ModelRole.VISION_LANGUAGE))

        // 3. Second retry succeeds cleanly into HOME.
        throwChildCancelOnSmoke = false
        ctl.send(Action.RetrySetup)
        testScheduler.runCurrent()
        assertTrue(ctl.state.value.setup.ready)
        assertEquals(Page.HOME, ctl.state.value.page)
    }

    @Test
    fun operationNeverStuckInNonIdleAcrossFailureCancelAndAllSixFeatures() = runTest {
        with(Scenario(this)) {
            fun goHome() {
                while (state.page != Page.HOME) {
                    send(Action.Back)
                    if (state.prompt != null) send(Action.Confirm(state.promptId))
                }
            }

            // Walk all 6 features cleanly: capture/query -> speak/result -> IDLE.
            open(FeatureMode.OCR)
            send(Action.Capture)
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)

            goHome()
            open(FeatureMode.SCENE)
            send(Action.Capture)
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)

            goHome()
            open(FeatureMode.TRAFFIC_SIGN)
            send(Action.Capture)
            assertEquals(Operation.IDLE, session.operation)

            goHome()
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            assertEquals(Operation.IDLE, session.operation)

            // IQA rejection -> notice + Operation.IDLE (retake unblocked immediately)
            camera.quality = IqaIssue.TOO_DARK_AFTER_LIGHT
            send(Action.Capture)
            if (state.prompt is Prompt.ReplacePhoto) send(Action.Confirm(state.promptId))
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)
            camera.quality = IqaIssue.OK_VALID

            // Cancel mid-processing -> Operation.IDLE
            goHome()
            open(FeatureMode.SCENE)
            vlm.delayMs = 2_000L
            send(Action.Capture)
            pass(200L)
            assertEquals(Operation.INFERRING, session.operation)
            send(Action.StopOperation(session.operationId))
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)
            vlm.delayMs = 0L

            // OBJECT_FINDER: query -> FINDING -> StopFinding -> IDLE
            goHome()
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            assertEquals(Operation.FINDING, session.operation)
            send(Action.StopFinding)
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)

            // VQA: photo + follow-up question -> IDLE
            goHome()
            open(FeatureMode.VQA)
            send(Action.Capture)
            ask("Trong ảnh có gì?")
            assertEquals(Operation.IDLE, session.operation)
            assertFalse(session.busy)
        }
    }

    @Test
    fun vlmLeadingTrailingWhitespaceDoesNotDoubleSpeakInSceneOrVqa() = runTest {
        with(Scenario(this, settings = AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true))) {
            // 1. SCENE singleResult: leading/trailing whitespace & newline must match trimmed finalText.
            voice.spoken.clear()
            open(FeatureMode.SCENE)
            voice.spoken.clear()
            vlm.reply = "  Phía trước có một cái bàn.\n"
            send(Action.Capture)
            assertEquals(listOf("Phía trước có một cái bàn."), voice.spoken)

            // 2. VQA finishAnswer: leading/trailing whitespace & newline must also NOT speak twice.
            while (state.page != Page.HOME) {
                send(Action.Back)
                if (state.prompt != null) send(Action.Confirm(state.promptId))
            }
            open(FeatureMode.VQA)
            send(Action.Capture)
            voice.spoken.clear()
            vlm.reply = "\nCó một chiếc cốc.  "
            ask("Trên bàn có gì?")
            assertEquals(listOf("Có một chiếc cốc."), voice.spoken)
        }
    }

    @Test
    fun optApp3_lowMemoryModeSwitchViaControllerFreesVlmWithoutStallingOperationIdle() = runTest {
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val camera = Camera { testScheduler.currentTime }
        val vlm = Vision()
        val detectors = Detectors()
        val voice = VoicePort()
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val provisioner = Install().apply { core = true; vision = true }
        val smoke = ModelSmoke { _, _ -> SmokeResult.PASS }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))

        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, vlm, detectors, voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), SessionTimingPolicy(),
                lowMemory = { true },
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        ctl.send(Action.Open(FeatureMode.SCENE))
        ctl.send(Action.CameraState(ctl.state.value.session!!.bindGeneration, Feed.READY))
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertTrue(vlm.isLoaded)

        while (ctl.state.value.page != Page.HOME) {
            ctl.send(Action.Back)
            if (ctl.state.value.prompt != null) ctl.send(Action.Confirm(ctl.state.value.promptId))
        }
        testScheduler.runCurrent()
        ctl.send(Action.Open(FeatureMode.CURRENCY))
        assertEquals(FeatureMode.CURRENCY, ctl.state.value.session!!.mode)
        assertEquals(Operation.IDLE, ctl.state.value.session!!.operation)
        assertFalse(ctl.state.value.session!!.busy)
        testScheduler.runCurrent()
        assertFalse("Switching to specialist mode on low RAM must unload VLM", vlm.isLoaded)
        assertEquals(Operation.IDLE, ctl.state.value.session!!.operation)
        assertFalse(ctl.state.value.session!!.notice.contains("đang dọn", ignoreCase = true))

        ctl.send(Action.CameraState(ctl.state.value.session!!.bindGeneration, Feed.READY))
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertEquals(Operation.IDLE, ctl.state.value.session!!.operation)
    }

    @Test
    fun prePiperSetupSpeaksViaSystemTtsFallbackWhenTalkBackOffAndShutsDownOnReady() = runTest {
        val setupSpoken = mutableListOf<Pair<String, Float>>()
        var fallbackStopped = 0
        var fallbackShutdown = 0
        val setupFallback = object : SetupCueSpeaker {
            override fun speakSetupCue(textVi: String, speedScale: Float) {
                setupSpoken += textVi to speedScale
            }
            override fun stop() { fallbackStopped++ }
            override fun shutdown() { fallbackShutdown++ }
        }
        var coreReady = false
        var nextStatus = ProvisionStatus.NETWORK_ERROR
        val provisioner = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = coreReady
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 1))
                delay(8_500L)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 50))
                if (nextStatus == ProvisionStatus.NETWORK_ERROR) {
                    emit(ProvisionProgress(ProvisionStatus.NETWORK_ERROR, 50))
                } else {
                    coreReady = true
                    emit(ProvisionProgress(ProvisionStatus.READY, 100))
                }
            }
        }
        val smoke = ModelSmoke { _, _ -> SmokeResult.PASS }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, speechSpeedScale = 1.2f))
        val camera = Camera { testScheduler.currentTime }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = coreReady
        }
        val voice = VoicePort()
        voice.isTtsReady = false // Piper NOT downloaded/ready yet on Page.SETUP!
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))

        // 1. TalkBack ON must NEVER invoke SystemTtsFallback.
        val ctlTalkBack = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), setupCueSpeaker = setupFallback,
            )
        }
        ctlTalkBack.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.advanceTimeBy(9_500L)
        testScheduler.runCurrent()
        assertTrue("TalkBack ON must silence SystemTtsFallback: $setupSpoken", setupSpoken.isEmpty())

        // 2. TalkBack OFF on Page.SETUP speaks start, 50% milestone, and network error via SystemTtsFallback.
        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), setupCueSpeaker = setupFallback,
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.advanceTimeBy(9_500L)
        testScheduler.runCurrent()
        assertTrue("StartupState cues must speak pre-Piper: $setupSpoken", setupSpoken.any { "bắt đầu tải" in it.first })
        assertTrue("StartupState cues must speak 20%-step milestone (40% at 50%): $setupSpoken", setupSpoken.any { "40 phần trăm" in it.first })
        assertTrue("StartupState cues must speak plain error: $setupSpoken", setupSpoken.any { "Mất kết nối mạng" in it.first })
        assertTrue(setupSpoken.all { it.second == 1.2f })

        // 3. Once setup finishes and Piper becomes ready, SystemTtsFallback shuts down immediately and never speaks on HOME/FEATURE.
        val countBeforeReady = setupSpoken.size
        nextStatus = ProvisionStatus.READY
        voice.isTtsReady = true
        ctl.send(Action.RetrySetup)
        testScheduler.advanceTimeBy(9_500L)
        testScheduler.runCurrent()
        assertEquals(Page.HOME, ctl.state.value.page)
        assertTrue(fallbackShutdown >= 1)

        ctl.send(Action.Open(FeatureMode.SCENE))
        ctl.send(Action.CameraState(ctl.state.value.session!!.bindGeneration, Feed.READY))
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertEquals(countBeforeReady, setupSpoken.size)
        assertTrue(fallbackStopped >= 0)
    }

    @Test
    fun firstUseCoversReaderHintsKeyHintsAndAccessibleSettingsWording() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val baseState = AssistantState(
            page = Page.FEATURE,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                preferences = AppPreferences(hasSeenIntro = false, showGuides = true, volumeShortcuts = true),
            ),
            walk = FirstUse.Walk(enabled = true),
        )

        // 1. Settings size tip avoids "Kéo sang phải" and lamp avoids "mũi tên sang phải".
        val settingsBase = baseState.copy(
            page = Page.SETTINGS,
            settings = baseState.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
            ),
            walk = FirstUse.Walk(enabled = true, index = 6),
        )
        val sizeGuide = requireNotNull(settingsBase.currentGuide)
        assertEquals("settingsSize", sizeGuide.tip.id)
        assertFalse(sizeGuide.tip.body.contains("Kéo sang phải"))
        assertFalse(sizeGuide.tip.speech.contains("Kéo sang phải"))
        assertTrue(sizeGuide.tip.body.contains("chạm hoặc kéo trái phải trên thanh trượt", ignoreCase = true))
        val sizeReaderGuide = requireNotNull(
            settingsBase.copy(
                settings = settingsBase.settings.copy(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                ),
            ).currentGuide
        )
        assertTrue(sizeReaderGuide.tip.body.contains("vuốt lên xuống", ignoreCase = true))

        val lampState = baseState.copy(
            settings = baseState.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
            ),
            light = com.visionassistant.domain.vision.CameraLight.OFF,
            session = Workspace(FeatureMode.SCENE, feed = Feed.READY),
            walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.SCENE, index = 4),
        )
        val lampGuide = requireNotNull(lampState.currentGuide)
        assertEquals("lamp", lampGuide.tip.id)
        assertFalse(lampGuide.tip.speech.contains("mũi tên sang phải"))
        assertFalse(lampGuide.tip.speech.contains("góc dưới bên phải thẻ hướng dẫn"))
        assertTrue(lampGuide.tip.speech.contains("Hướng dẫn tiếp theo"))

        // 2. readerHints (TalkBack ON) covers ocr, currency, sign, vqa, ask, finder, draft, startFind.
        for (mode in listOf(FeatureMode.OCR, FeatureMode.CURRENCY, FeatureMode.TRAFFIC_SIGN, FeatureMode.VQA)) {
            val s = baseState.copy(
                session = Workspace(mode, feed = Feed.READY),
                walk = FirstUse.Walk(enabled = true, chapter = mode, index = 0),
            )
            val g = requireNotNull(s.currentGuide)
            assertEquals(FirstUse.Target.CAPTURE, g.tip.target)
            assertTrue("Missing readerHint for $mode: ${g.tip.speech}", g.tip.speech.contains("chạm đúp", ignoreCase = true))
        }
        val photoId = FrameBufferVault().replace(com.visionassistant.domain.vision.FrameBuffer(4, 4, ByteArray(48) { 101 }, 1L, 1L))
        val askGuide = requireNotNull(baseState.copy(
            session = Workspace(FeatureMode.VQA, feed = Feed.READY, photoId = photoId),
            walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.VQA, index = 0),
        ).currentGuide)
        assertTrue(askGuide.tip.speech.contains("chạm đúp", ignoreCase = true))
        val draftGuide = requireNotNull(baseState.copy(
            session = Workspace(FeatureMode.VQA, feed = Feed.READY, photoId = photoId, draft = "Có gì?"),
            walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.VQA, index = 0),
        ).currentGuide)
        assertTrue(draftGuide.tip.speech.contains("chạm đúp", ignoreCase = true))
        assertTrue(draftGuide.tip.speech.contains("nút Nghe ", ignoreCase = true))
        assertFalse(draftGuide.tip.speech.contains("Nghe lại", ignoreCase = true))
        val finderGuide = requireNotNull(baseState.copy(
            session = Workspace(FeatureMode.OBJECT_FINDER, feed = Feed.READY),
            walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.OBJECT_FINDER, index = 0),
        ).currentGuide)
        assertTrue(finderGuide.tip.speech.contains("chạm đúp", ignoreCase = true))
        val startFindGuide = requireNotNull(baseState.copy(
            session = Workspace(FeatureMode.OBJECT_FINDER, feed = Feed.READY, draft = "cốc"),
            walk = FirstUse.Walk(enabled = true, chapter = FeatureMode.OBJECT_FINDER, index = 0),
        ).currentGuide)
        assertTrue(startFindGuide.tip.speech.contains("chạm đúp", ignoreCase = true))

        // 3. keyHints (Volume Shortcuts ON, TalkBack OFF) covers ocr, currency, sign, vqa alongside scene.
        val keysState = baseState.copy(
            settings = baseState.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(hasSeenIntro = false, showGuides = true, volumeShortcuts = true),
            ),
        )
        for (mode in listOf(FeatureMode.SCENE, FeatureMode.OCR, FeatureMode.CURRENCY, FeatureMode.TRAFFIC_SIGN, FeatureMode.VQA)) {
            val s = keysState.copy(
                session = Workspace(mode, feed = Feed.READY),
                walk = FirstUse.Walk(enabled = true, chapter = mode, index = 0),
            )
            val g = requireNotNull(s.currentGuide)
            assertEquals(FirstUse.Target.CAPTURE, g.tip.target)
            assertTrue("Missing keyHint for $mode: ${g.tip.speech}", g.tip.speech.contains("giảm âm lượng", ignoreCase = true))
        }
    }

    @Test
    fun severeThermalEmitsThrottledNonSpammyWarningOncePerEpisode() = runTest {
        var isSevere = true
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true))
        val camera = Camera { testScheduler.currentTime }
        val voice = VoicePort()
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val install = Install().apply { core = true; vision = true }
        val smoke = ModelSmoke { _, _ -> SmokeResult.PASS }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
                SessionTimingPolicy(severeThermalAlertCooldownMs = 30_000L),
                thermalSevere = { isSevere },
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        // 1. Opening a feature while severely hot warns once via notice + voice.
        ctl.send(Action.Open(FeatureMode.SCENE))
        testScheduler.runCurrent()
        assertTrue(ctl.state.value.session!!.notice.contains("quá nóng"))
        assertEquals(1, voice.spoken.count { "quá nóng" in it })

        // 2. Re-opening another feature within the same severe episode (1s later) must NOT spam.
        testScheduler.advanceTimeBy(1_000L)
        ctl.send(Action.Back)
        ctl.send(Action.Open(FeatureMode.OCR))
        testScheduler.runCurrent()
        assertEquals(1, voice.spoken.count { "quá nóng" in it })

        // 3. Cooling down resets episode flag; a subsequent severe episode warns cleanly once more.
        isSevere = false
        ctl.send(Action.Back)
        ctl.send(Action.Open(FeatureMode.SCENE))
        testScheduler.runCurrent()
        assertEquals(1, voice.spoken.count { "quá nóng" in it })

        isSevere = true
        ctl.send(Action.Back)
        ctl.send(Action.Open(FeatureMode.CURRENCY))
        testScheduler.runCurrent()
        assertTrue(ctl.state.value.session!!.notice.contains("quá nóng"))
        assertEquals(2, voice.spoken.count { "quá nóng" in it })

        // 4. Severe thermal warning STILL speaks even when autoReadResult == false.
        isSevere = false
        ctl.send(Action.Back)
        ctl.send(Action.Open(FeatureMode.SCENE))
        ctl.send(Action.Back)
        ctl.send(Action.ToggleAutomatic)
        testScheduler.runCurrent()
        assertFalse(ctl.state.value.settings.preferences.autoReadResult)
        isSevere = true
        ctl.send(Action.Open(FeatureMode.TRAFFIC_SIGN))
        testScheduler.runCurrent()
        assertEquals(3, voice.spoken.count { "quá nóng" in it })
    }

    @Test
    fun mobileDataPromptInSetupSpeaksViaSetupFallbackWhenPiperNotReady() = runTest {
        val setupCues = mutableListOf<String>()
        val setupSpeaker = object : SetupCueSpeaker {
            override fun speakSetupCue(textVi: String, speedScale: Float) { setupCues += textVi }
        }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true))
        val camera = Camera { testScheduler.currentTime }
        val voice = VoicePort().apply { isTtsReady = false }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val install = Install().apply { core = false; vision = false; nextCore = ProvisionStatus.WIFI_REQUIRED }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
                setupCueSpeaker = setupSpeaker,
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        ctl.send(Action.UseMobile)
        testScheduler.runCurrent()
        assertEquals(Prompt.MobileData, ctl.state.value.prompt)
        ctl.send(Action.PromptVisible(ctl.state.value.promptId, "Dùng mạng di động? Chọn Để sau hoặc Tiếp tục."))
        testScheduler.runCurrent()
        assertTrue(setupCues.any { "Dùng mạng di động?" in it })
    }

    @Test
    fun micRejectedDuringUnsupportedSessionProvidesSpokenWarningAndCameraReadyProvidesCue() = runTest {
        val haptics = mutableListOf<HapticSignal>()
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true, hapticFeedback = true))
        val camera = Camera { testScheduler.currentTime }
        val voice = VoicePort()
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val install = Install().apply { core = true; vision = true }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { sig, enabled -> if (enabled) haptics += sig },
                defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        ctl.send(Action.Open(FeatureMode.SCENE))
        testScheduler.runCurrent()
        val gen = ctl.state.value.session!!.bindGeneration
        ctl.send(Action.CameraState(gen, Feed.READY))
        testScheduler.runCurrent()
        assertTrue(HapticSignal.CAPTURE_CONFIRM in haptics)

        voice.spoken.clear()
        ctl.send(Action.Record)
        testScheduler.runCurrent()
        assertEquals("Không thể dùng micrô khi đang xử lý.", ctl.state.value.session?.notice)
        assertTrue(voice.spoken.any { "Không thể dùng mi crô" in it })
    }

    @Test
    fun replaceCancelAndExpiredResultOnForegroundProvideSpokenCuesWhenQuiet() = runTest {
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false, autoReadResult = true))
        val camera = Camera { testScheduler.currentTime }
        val voice = VoicePort()
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val install = Install().apply { core = true; vision = true }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        ctl.send(Action.Open(FeatureMode.OCR))
        ctl.send(Action.CameraState(ctl.state.value.session!!.bindGeneration, Feed.READY))
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertTrue(ctl.state.value.session!!.resultPhotoVisible)

        voice.spoken.clear()
        ctl.send(Action.Capture)
        assertTrue(ctl.state.value.prompt is Prompt.ReplacePhoto)
        ctl.send(Action.Confirm(ctl.state.value.promptId))
        testScheduler.runCurrent()
        assertTrue(voice.spoken.any { "Đang mở ca mê ra chụp ảnh mới" in it })

        voice.spoken.clear()
        ctl.send(Action.Back)
        testScheduler.runCurrent()
        assertTrue(voice.spoken.any { "Đã hủy chụp lại" in it })

        voice.spoken.clear()
        ctl.background(changingConfiguration = false)
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()
        assertTrue(voice.spoken.any { "Ảnh trước đã được xóa" in it })
    }

    @Test
    fun setupCuesSkipEarlyVerifyingEmitHeartbeatAndBatchSmokeProgress() = runTest {
        val timing = SessionTimingPolicy(
            downloadProgressStepPercent = 20,
            downloadProgressMinIntervalMs = 8_000L,
            downloadHeartbeatMs = 25_000L,
            downloadCheckingIntroDelayMs = 2_000L,
            vlmSmokeWaitCueDelayMs = 5_000L,
        )
        var coreReady = false
        val provisioner = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = coreReady
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
                emit(ProvisionProgress(ProvisionStatus.CHECKING))
                delay(2_500) // triggers checking intro cue at 2000ms
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 5, activeBundle = BundleId.RUNTIME, downloadedMb = 2, totalMb = 100))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.VERIFYING, 10, activeBundle = BundleId.RUNTIME, downloadedMb = 10, totalMb = 100))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 10, activeBundle = BundleId.SPECIALISTS, downloadedMb = 10, totalMb = 100))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.VERIFYING, 15, activeBundle = BundleId.SPECIALISTS, downloadedMb = 15, totalMb = 100))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 15, activeBundle = BundleId.VLM, downloadedMb = 15, totalMb = 100))
                delay(9_000) // emits 20% bucket milestone
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 20, activeBundle = BundleId.VLM, downloadedMb = 20, totalMb = 100))
                delay(26_000) // no 20% bucket jump -> 25s heartbeat must fire at 29%
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 29, activeBundle = BundleId.VLM, downloadedMb = 29, totalMb = 100))
                delay(9_000)
                emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 60, activeBundle = BundleId.VLM, downloadedMb = 60, totalMb = 100))
                delay(1_000)
                emit(ProvisionProgress(ProvisionStatus.VERIFYING, 100, activeBundle = BundleId.VLM, downloadedMb = 100, totalMb = 100))
                coreReady = true
                emit(ProvisionProgress(ProvisionStatus.READY, 100, downloadedMb = 100, totalMb = 100))
            }
        }
        val passedBeforeVlm = mutableListOf<Int>()
        val smoke = object : BatchModelSmoke {
            override suspend fun check(id: ModelRole, retryInterrupted: Boolean): SmokeResult = SmokeResult.PASS
            override suspend fun checkAll(retryInterrupted: Boolean, onModelResult: (ModelRole, SmokeResult) -> Unit) {
                for (model in listOf(
                    ModelRole.TEXT_TO_SPEECH,
                    ModelRole.OBJECT_DETECTOR,
                    ModelRole.SPEECH_TO_TEXT,
                    ModelRole.TRAFFIC_SIGN,
                    ModelRole.BANKNOTE_FUSION,
                )) {
                    delay(100)
                    onModelResult(model, SmokeResult.PASS)
                }
                delay(5_500) // > vlmSmokeWaitCueDelayMs (5000ms)
                onModelResult(ModelRole.VISION_LANGUAGE, SmokeResult.PASS)
            }
        }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val camera = Camera { testScheduler.currentTime }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = coreReady
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), VoicePort(), models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), timing,
            )
        }
        val cues = mutableListOf<String>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ctl.state.collect { state ->
                val cue = state.setup.milestoneCue
                if (cue.isNotBlank() && cues.lastOrNull() != cue) cues += cue
                state.setup.smoke?.let { progress ->
                    if (!progress.finished && progress.passed > 0 && passedBeforeVlm.lastOrNull() != progress.passed) {
                        passedBeforeVlm += progress.passed
                    }
                }
            }
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(75_000L)
        testScheduler.runCurrent()
        collector.cancel()

        assertTrue("setup=${ctl.state.value.setup}, cues=$cues", ctl.state.value.setup.ready)
        assertTrue("cues=$cues", cues.any { "kiểm tra kết nối và bộ nhớ" in it })
        assertTrue("cues=$cues", cues.any { "Đang tải dữ liệu nhận diện" in it })
        assertTrue("cues=$cues", cues.any { "Đang tải dữ liệu đọc và mô tả" in it })
        assertTrue("cues=$cues", cues.any { "đã được 29 phần trăm" in it })
        assertTrue("cues=$cues", cues.any { "Đã tải xong tất cả" in it && "kiểm tra lần cuối" in it })
        assertEquals(1, cues.count { "Đã tải xong" in it })
        assertFalse("Do not announce verification twice", cues.any { "Đang chuẩn bị các chức năng" in it })
        assertFalse(cues.any { "trên bốn" in it || "sang bước" in it })
        assertTrue("cues=$cues", cues.any { "mô tả hình ảnh" in it })
        assertEquals(listOf(1, 2, 3, 4, 5), passedBeforeVlm)
    }

    @Test
    fun concurrentBatchSmokeCallbacksNeverDropModelsAndStorageUsesMegabyteWords() = runTest {
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val storageFailDelivery = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = false
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow {
                emit(ProvisionProgress(ProvisionStatus.INSUFFICIENT_STORAGE, 0, requiredMb = 4500L, availableMb = 3000L))
            }
        }
        val ctlStorage = AssistantController(
            backgroundScope,
            prefs,
            storageFailDelivery,
            ModelSmoke { _, _ -> SmokeResult.PASS },
        ) {
            FeatureServices(
                Camera { testScheduler.currentTime },
                Vision(),
                Detectors(),
                VoicePort(),
                object : ModelStore {
                    override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
                    override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/test")
                    override suspend fun isBundleVerified(bundleId: BundleId) = false
                },
                HapticFeedback { _, _ -> },
                Definitions(PromptCatalog("a", "b", "c", "d", "e", "f"), emptyList(), emptyList()),
                { false },
                { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctlStorage.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.runCurrent()
        val cueStorage = ctlStorage.state.value.setup.milestoneCue
        assertTrue("Expected spoken 'mê ga bai' instead of raw 'MB': $cueStorage", "mê ga bai" in cueStorage)
        assertFalse("Raw MB abbreviation must not remain in spoken cue: $cueStorage", "MB" in cueStorage)

        val concurrentSmoke = object : BatchModelSmoke {
            override suspend fun check(id: ModelRole, retryInterrupted: Boolean) = SmokeResult.PASS
            override suspend fun checkAll(retryInterrupted: Boolean, onModelResult: (ModelRole, SmokeResult) -> Unit) =
                kotlinx.coroutines.coroutineScope {
                    val b1 = launch(kotlinx.coroutines.Dispatchers.Default) {
                        for (m in listOf(ModelRole.TEXT_TO_SPEECH, ModelRole.SPEECH_TO_TEXT)) {
                            Thread.sleep(5)
                            onModelResult(m, SmokeResult.PASS)
                        }
                    }
                    val b2 = launch(kotlinx.coroutines.Dispatchers.Default) {
                        for (m in listOf(ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN, ModelRole.BANKNOTE_FUSION)) {
                            Thread.sleep(5)
                            onModelResult(m, SmokeResult.PASS)
                        }
                    }
                    b1.join()
                    b2.join()
                    onModelResult(ModelRole.VISION_LANGUAGE, SmokeResult.PASS)
                }
        }
        val readyDelivery = object : ModelProvisioner by storageFailDelivery {
            override suspend fun areAllRequiredBundlesVerified() = true
        }
        val ctlConcurrent = AssistantController(backgroundScope, prefs, readyDelivery, concurrentSmoke) {
            FeatureServices(
                Camera { testScheduler.currentTime },
                Vision(),
                Detectors(),
                VoicePort(),
                object : ModelStore {
                    override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
                    override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/test")
                    override suspend fun isBundleVerified(bundleId: BundleId) = true
                },
                HapticFeedback { _, _ -> },
                Definitions(PromptCatalog("a", "b", "c", "d", "e", "f"), emptyList(), emptyList()),
                { false },
                { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler),
            )
        }
        ctlConcurrent.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        val deadline = System.currentTimeMillis() + 5_000L
        while (!ctlConcurrent.state.value.setup.ready && System.currentTimeMillis() < deadline) {
            testScheduler.runCurrent()
            Thread.sleep(10)
        }
        assertTrue(ctlConcurrent.state.value.setup.ready)
        assertEquals(ModelRole.entries.size, ctlConcurrent.state.value.setup.smoke?.results?.size)
    }

    @Test
    fun firstInstallExplainsPreparationOnceEvenWhenAllFilesAreAlreadyVerified() = runTest {
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val readyDelivery = object : ModelProvisioner {
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun probeDeviceProfile() = error("unused")
            override suspend fun areAllRequiredBundlesVerified() = true
            override fun portableAlternativeBytes(): Long? = null
        }
        val smoke = object : ModelSmoke {
            override suspend fun check(id: ModelRole, retryInterrupted: Boolean) = SmokeResult.PASS
        }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/test")
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val defs = Definitions(
            PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp"),
            listOf(CocoEntry(0, "cup", "cốc", emptyList())),
            listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")),
        )
        val timing = SessionTimingPolicy(vlmSmokeWaitCueDelayMs = 10_000L)
        val ctl = AssistantController(backgroundScope, prefs, readyDelivery, smoke) {
            FeatureServices(
                Camera { testScheduler.currentTime }, Vision(), Detectors(), VoicePort(), models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), timing,
            )
        }
        val cues = mutableListOf<String>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ctl.state.collect { state ->
                val cue = state.setup.milestoneCue
                if (cue.isNotBlank() && cues.lastOrNull() != cue) cues += cue
            }
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.runCurrent()
        collector.cancel()
        assertTrue(ctl.state.value.setup.ready)
        assertEquals("Expected one preparation cue for reused bundles: $cues", 1,
            cues.count { it == "Đang chuẩn bị các chức năng. Vui lòng chờ một chút." })
        assertFalse(cues.any { "trên bốn" in it })
    }

    @Test
    fun onboardingCopyAvoidsOldPositioningAndConfirmsSkipOrDisable() = runTest {
        with(Scenario(this, settings = AppPreferences(hasSeenIntro = false, showGuides = true), freshInstall = true)) {
            val firstHome = requireNotNull(state.currentGuide)
            val linearNarration = firstHome.narration(linear = true, left = true, touch = false)
            val gridNarration = firstHome.narration(linear = false, left = true, touch = false)
            assertTrue("Expected 'mục đầu tiên' in: $linearNarration", "mục đầu tiên" in linearNarration)
            assertTrue("Expected 'hàng đầu tiên' in: $gridNarration", "hàng đầu tiên" in gridNarration)

            send(Action.NextHint(firstHome.address))
            val vqaHome = requireNotNull(state.currentGuide)
            assertFalse("vqa body must avoid stale corner claim: ${vqaHome.tip.body}", "hàng đầu, bên phải" in vqaHome.tip.body)

            voice.spoken.clear()
            send(Action.CloseHints(vqaHome.address))
            val skipPrompt = state.promptId
            send(Action.Confirm(skipPrompt))
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { "Đã bỏ qua hướng dẫn" in it })
        }

        with(Scenario(this, settings = AppPreferences(hasSeenIntro = false, showGuides = true), freshInstall = true)) {
            send(Action.Settings)
            send(Action.ToggleGuides)
            assertEquals(Prompt.DisableGuide, state.prompt)
            voice.spoken.clear()
            send(Action.Confirm(state.promptId))
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { "Đã tắt hướng dẫn từng bước" in it })
        }
    }

    @Test
    fun expiredResultNoticePreservedAcrossInTaskSettingsAndSpokenOnReturnToFeature() = runTest {
        with(Scenario(this, settings = AppPreferences(showGuides = false, autoReadResult = false))) {
            open(FeatureMode.SCENE)
            send(Action.Capture)
            assertNotNull(retainedFrame)
            send(Action.Settings)
            assertEquals(Page.SETTINGS, state.page)
            assertNotNull(state.session)

            voice.spoken.clear()
            controller.background()
            clock.runCurrent()
            assertNull(session.photoId)
            assertNull(retainedFrame)

            controller.foreground(Scenario.access)
            clock.runCurrent()
            assertEquals(Page.SETTINGS, state.page)
            assertFalse("Must not speak expired photo notice while still on Settings: ${voice.spoken}",
                voice.spoken.any { "Ảnh trước đã được xóa" in it })

            send(Action.Back)
            assertEquals(Page.FEATURE, state.page)
            assertTrue("Must announce expired photo notice upon returning to Feature: ${voice.spoken}",
                voice.spoken.any { "Ảnh trước đã được xóa" in it })
        }
    }

    @Test
    fun f5SonarScanWithTalkBackYieldsLiveRegionAndSpeaksEveryRepeatedScan() = runTest {
        with(
            Scenario(
                this,
                initial = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                settings = AppPreferences(autoReadResult = true, showGuides = false),
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 300L, sonarFallbackRescanMs = 200L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.reply = "Chưa thấy bình tưới ở góc này."
            ask("bình tưới")
            pass(200L)

            assertFalse("TalkBack active scan must keep resultLive=false to avoid LiveRegion double-speak", state.playback.resultLive)
            val scan1Cue = state.playback.readerCue
            assertNotNull(scan1Cue)
            assertTrue(
                "Expected full spokenText with turn prompt: ${scan1Cue?.words}",
                scan1Cue?.words?.contains("Hãy xoay sang góc khác rồi giữ yên.") == true,
            )

            pass(600L)
            assertFalse(state.playback.resultLive)
            val scan2Cue = state.playback.readerCue
            assertNotNull(scan2Cue)
            assertEquals("Chưa thấy bình tưới ở góc này.", scan2Cue?.words)
            assertTrue(
                "Repeated identical scan must increment readerCue.serial",
                (scan2Cue?.serial ?: -1L) > (scan1Cue?.serial ?: Long.MAX_VALUE),
            )

            send(Action.StopFinding)
        }
    }

    @Test
    fun setupPeriodicBootTipsPaceAroundMilestonesAndPauseOnPromptBackgroundOrTalkBack() = runTest {
        val timing = SessionTimingPolicy(
            downloadProgressStepPercent = 25,
            downloadProgressMinIntervalMs = 5_000L,
            bootTipRotationMs = 12_000L,
        )
        val setupSpoken = mutableListOf<Pair<Long, String>>()
        val setupSpeaker = object : SetupCueSpeaker {
            override fun speakSetupCue(textVi: String, speedScale: Float) {
                setupSpoken += testScheduler.currentTime to textVi
            }
        }
        val progressEvents = MutableSharedFlow<ProvisionProgress>(extraBufferCapacity = 8)
        var coreReady = false
        val provisioner = object : ModelProvisioner {
            override suspend fun areAllRequiredBundlesVerified() = coreReady
            override fun probeDeviceProfile() = error("unused")
            override fun portableAlternativeBytes(): Long? = null
            override fun ensurePortableVlm(wifiOnly: Boolean) = flow<ProvisionProgress> {}
            override fun ensureAllBundlesReady(wifiOnly: Boolean) = progressEvents
        }
        val smoke = ModelSmoke { _, _ -> SmokeResult.PASS }
        val prefs = Prefs(AppPreferences(hasSeenIntro = true, showGuides = false))
        val camera = Camera { testScheduler.currentTime }
        val voice = VoicePort().apply { isTtsReady = false }
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN)
            override suspend fun isBundleVerified(bundleId: BundleId) = coreReady
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, provisioner, smoke) {
            FeatureServices(
                camera, Vision(), Detectors(), voice, models,
                HapticFeedback { _, _ -> }, defs, { false }, { testScheduler.currentTime },
                StandardTestDispatcher(testScheduler), timing, setupCueSpeaker = setupSpeaker,
            )
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        testScheduler.runCurrent()

        // t = 0: start milestone emitted
        progressEvents.emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 1))
        testScheduler.runCurrent()
        assertEquals(1, setupSpoken.size)
        assertTrue(setupSpoken.single().second.contains("bắt đầu tải"))

        // t = 10s: 25% milestone fires BEFORE 12s boot tip -> must reset tip timer so no tip cuts off at t = 12s!
        testScheduler.advanceTimeBy(10_000L)
        testScheduler.runCurrent()
        progressEvents.emit(ProvisionProgress(ProvisionStatus.DOWNLOADING, 25))
        testScheduler.runCurrent()
        assertEquals(2, setupSpoken.size)
        assertTrue(setupSpoken.last().second.contains("25 phần trăm"))

        testScheduler.advanceTimeBy(3_000L) // t = 13s (only 3s since 25% milestone)
        testScheduler.runCurrent()
        assertEquals("Boot tip must NOT collide 2s after milestone: $setupSpoken", 2, setupSpoken.size)

        // Advance full 12s quiet gap after t = 10s (to t = 22.1s) -> first boot tip speaks cleanly!
        testScheduler.advanceTimeBy(9_100L)
        testScheduler.runCurrent()
        assertEquals("Expected first periodic boot tip after full quiet interval: $setupSpoken", 3, setupSpoken.size)
        assertEquals(FirstUse.bootTips.first(), setupSpoken.last().second)

        // Switching to TalkBack ON cancels periodic setup tips immediately.
        val countBeforeTalkBack = setupSpoken.size
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
        testScheduler.advanceTimeBy(25_000L)
        testScheduler.runCurrent()
        assertEquals(countBeforeTalkBack, setupSpoken.size)

        // Backgrounding also keeps setup tips silent.
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
        ctl.background()
        testScheduler.advanceTimeBy(25_000L)
        testScheduler.runCurrent()
        assertEquals(countBeforeTalkBack, setupSpoken.size)
        ctl.dispose()
    }

    @Test
    fun permissionsPageAnnouncesSystemSettingsNavigationAndConfirmedGrantChangesOnReturn() = runTest {
        with(Scenario(this, initial = DeviceAccess(Access.GRANTED, Access.BLOCKED, touchExploration = false))) {
            send(Action.Settings, Action.Permissions)
            assertEquals(Page.PERMISSIONS, state.page)
            voice.spoken.clear()
            send(Action.Permission(Sensor.MIC))
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { "cài đặt quyền" in it })

            // Returning from Android system settings with Mic granted announces confirmation.
            voice.spoken.clear()
            controller.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false))
            clock.runCurrent()
            assertTrue("spoken=${voice.spoken}", voice.spoken.any { "Đã bật quyền dùng mi crô" in it || "Đã bật quyền dùng micrô" in it })

            // Under TalkBack, returning with Camera revoked emits accessible readerCue without Piper clash.
            voice.spoken.clear()
            controller.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true))
            controller.foreground(DeviceAccess(Access.BLOCKED, Access.GRANTED, touchExploration = true))
            clock.runCurrent()
            assertTrue(voice.spoken.isEmpty())
            assertEquals("Đã tắt quyền dùng camera.", state.playback.readerCue?.words)
        }
    }

    @Test
    fun f5SonarUnderTalkBackSuppressesSpuriousThinkingPulseOverScreenReaderSpeech() = runTest {
        with(
            Scenario(
                this,
                initial = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                settings = AppPreferences(autoReadResult = true, showGuides = false, hapticFeedback = true),
                timing = SessionTimingPolicy(sonarStillHoldMs = 100L, sonarPollMs = 50L, sonarNormalCooldownMs = 500L),
            )
        ) {
            open(FeatureMode.OBJECT_FINDER)
            signals.clear()
            vlm.reply = "Bên trái có chùm chìa khóa."
            ask("chìa khóa")
            pass(200L)
            assertTrue(HapticSignal.CAPTURE_CONFIRM in signals)
            assertTrue(HapticSignal.RESULT_READY in signals)
            assertFalse("THINKING_PULSE must not fire over TalkBack spoken scan result: $signals", HapticSignal.THINKING_PULSE in signals)
            send(Action.StopFinding)
        }
    }
}
