package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Page
import com.visionassistant.application.bootstrap.AssistantController
import com.visionassistant.application.bootstrap.Camera
import com.visionassistant.application.bootstrap.Definitions
import com.visionassistant.application.bootstrap.Detectors
import com.visionassistant.application.bootstrap.FeatureServices
import com.visionassistant.application.bootstrap.Install
import com.visionassistant.application.bootstrap.Prefs
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingDisciplineTest {
    @Test
    fun r1_ocrShowsPartialUiWhileSceneAndVqaSuppressUnfinishedTextUntilFinal() = runTest {
        val gateOcr = CompletableDeferred<Unit>()
        val gateScene = CompletableDeferred<Unit>()
        val gateVqa = CompletableDeferred<Unit>()
        var streamProvider: () -> Flow<String> = { emptyFlow() }
        var abortCalls = 0
        var stopAudioCalls = 0
        var captureStopsAfterFirstClause = false
        var stopsAfterFirstClause = -1
        val spokenClauses = mutableListOf<String>()

        val vlm = object : VlmEngine {
            override var isLoaded = false
            override var isKvCacheClean = false
            override var lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor): Boolean { isLoaded = true; return true }
            override suspend fun unload() { isLoaded = false }
            override fun markKvCacheDirty() { isKvCacheClean = false }
            override fun abortGeneration() { abortCalls++; markKvCacheDirty() }
            override fun generateStream(
                frame: FrameBuffer, systemPromptVi: String, userPromptVi: String,
                resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int,
            ): Flow<String> {
                isKvCacheClean = true
                return streamProvider()
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = streamProvider()
        }
        val speech = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                if (shouldContinue()) {
                    spokenClauses.add(clauseVi)
                    if (captureStopsAfterFirstClause && "Đây là bảng hướng dẫn dài" in clauseVi) {
                        stopsAfterFirstClause = stopAudioCalls
                    }
                }
                return shouldContinue()
            }
            override fun stopAudio() { stopAudioCalls++ }
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }
        val install = Install()
        val camera = Camera { testScheduler.currentTime }
        val prefs = Prefs(AppPreferences(autoReadResult = true, showGuides = false, hasSeenIntro = true))
        val models = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "test", bundles = emptyList())
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, artifactRootPath = "/test", bundleVersion = "fixture", installedTier = install.tier)
            override suspend fun isBundleVerified(bundleId: BundleId) = true
        }
        val prompts = PromptCatalog("cảnh", "đọc", "biển", "Hỏi", "Đáp", "Tiếp")
        val defs = Definitions(prompts, listOf(CocoEntry(0, "cup", "cốc", emptyList())), listOf(SignEntry(0, "stop", "R.122", "H", "Dừng", "")))
        val ctl = AssistantController(backgroundScope, prefs, install, install) {
            FeatureServices(camera, vlm, Detectors(), speech, models, HapticFeedback { _, _ -> }, defs, { false },
                { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
        }
        ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED))
        testScheduler.runCurrent()

        fun session() = requireNotNull(ctl.state.value.session)
        fun openMode(mode: FeatureMode) {
            if (ctl.state.value.page == Page.FEATURE) {
                ctl.send(Action.Back)
                testScheduler.runCurrent()
                if (ctl.state.value.prompt != null) {
                    ctl.send(Action.Confirm(ctl.state.value.promptId))
                    testScheduler.runCurrent()
                }
            }
            ctl.send(Action.Open(mode))
            testScheduler.runCurrent()
            ctl.send(Action.CameraState(session().bindGeneration, Feed.READY))
            testScheduler.runCurrent()
        }

        // 1. OCR: partial text IS visible in session.output and clause 1 begins speaking incrementally once lookahead confirms '.'
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Chữ dòng một. Bắt đầu ")
                gateOcr.await()
                emit("chữ dòng hai.")
            }
        }
        openMode(FeatureMode.OCR)
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertTrue("Expected OCR partial text in output, got: ${session().output}", "Chữ dòng một." in session().output)
        assertTrue("Expected clause 1 to begin speaking before stream ends, got: $spokenClauses", spokenClauses.any { "Chữ dòng một" in it })
        gateOcr.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(session().busy)
        assertTrue("chữ dòng hai." in session().output)

        // 2. SCENE: unfinished generated tokens MUST stay off session.output until isFinal
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Cảnh chưa xong.")
                gateScene.await()
                emit(" Cảnh hoàn chỉnh.")
            }
        }
        openMode(FeatureMode.SCENE)
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertEquals("", session().output)
        gateScene.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(session().busy)
        assertTrue("Cảnh hoàn chỉnh." in session().output)

        // 3. VQA: unfinished tokens stay off session.output/transcript until completion
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Trả lời dở.")
                gateVqa.await()
                emit(" Đầy đủ.")
            }
        }
        openMode(FeatureMode.VQA)
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        ctl.send(Action.Edit("Có gì?"))
        ctl.send(Action.Submit)
        testScheduler.runCurrent()
        assertEquals("", session().output)
        assertTrue(session().conversation.transcript.isEmpty())
        gateVqa.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(session().busy)
        assertEquals(1, session().conversation.transcript.size)
        assertTrue("Đầy đủ." in session().conversation.transcript.single().assistantAnswer)

        // 4. Atomic StopOperation stops VLM + audio and discards partial OCR result
        val stopGate = CompletableDeferred<Unit>()
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Đang đọc.")
                stopGate.await()
                emit(" Phần sau bị hủy.")
            }
        }
        openMode(FeatureMode.OCR)
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        val opId = session().operationId
        val stopBefore = stopAudioCalls
        val abortBefore = abortCalls
        ctl.send(Action.StopOperation(opId))
        testScheduler.runCurrent()
        assertFalse(session().busy)
        assertTrue(abortCalls > abortBefore)
        assertTrue(stopAudioCalls > stopBefore)
        assertEquals("", session().output)
        stopGate.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(spokenClauses.any { "Phần sau bị hủy" in it })

        // 5. Scene streams multiple clauses cleanly to SpeechEngine without regex blocking
        spokenClauses.clear()
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Phía trước có hàng cây. ")
                emit("Bên trái có quán cà phê.")
            }
        }
        openMode(FeatureMode.SCENE)
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        assertFalse(session().busy)
        assertTrue("First clause must reach TTS: $spokenClauses",
            spokenClauses.any { "hàng cây" in it })
        assertTrue("Second clause must reach TTS: $spokenClauses",
            spokenClauses.any { "quán cà phê" in it })
        assertEquals("Phía trước có hàng cây. Bên trái có quán cà phê.", session().output)

        // 6. STREAM-TRUNC-BUG-1: Partial truncated VLM output appends trailing cue without cancelling/re-reading stream
        captureStopsAfterFirstClause = true
        stopsAfterFirstClause = -1
        streamProvider = {
            kotlinx.coroutines.flow.flow {
                emit("Đây là bảng hướng dẫn dài ")
            }
        }
        vlm.lastGenerationTruncated = true
        openMode(FeatureMode.SCENE)
        spokenClauses.clear()
        ctl.send(Action.Capture)
        testScheduler.runCurrent()
        vlm.lastGenerationTruncated = false
        captureStopsAfterFirstClause = false
        assertFalse(session().busy)
        assertEquals("Kết quả chưa đầy đủ.\nĐây là bảng hướng dẫn dài", session().output)
        assertTrue(stopsAfterFirstClause >= 0)
        assertEquals("Stream must not be interrupted or restarted on pure truncation", stopsAfterFirstClause, stopAudioCalls)
        assertEquals(listOf("Đây là bảng hướng dẫn dài", "Kết quả chưa đầy đủ."), spokenClauses)
    }
}
