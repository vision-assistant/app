package com.visionassistant.application.mode.vqa

import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.domain.vision.VlmEnhanceMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VqaSessionTest {
    private val prompts = PromptCatalog("S", "O", "P", "Q:", "A:", "F:")

    private fun testFrame(seq: Long) = FrameBuffer(4, 4, ByteArray(48) { 42 }, 100L, seq)

    @Test
    fun stagedAnchorFailurePreservesPriorAnchorAndTurns() = runTest {
        val vault = FrameBufferVault()
        val vlm = FakeVlm()
        val session = VqaSession(vlm, FakeModelStore(), vault, prompts)
        var passNext = true
        val frameSource = object : FrameSource {
            override val hasRearCamera = true
            override val torchState = kotlinx.coroutines.flow.MutableStateFlow(CameraLight.UNAVAILABLE)
            override suspend fun captureBestFrame(policy: VisionGatePolicy) = null
            override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> = emptyFlow()
            override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)
            override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean) =
                IqaReport(passNext, 25f, 120f, 0f, 0f, if (passNext) IqaIssue.OK_VALID else IqaIssue.LOW_DETAIL)
            override suspend fun setTorch(enabled: Boolean) = false
            override fun turnOffTorch() = Unit
            override fun release() = Unit
        }

        val first = testFrame(1L)
        assertTrue(session.replaceAnchorStaged(frameSource, first).passed)
        session.askQuestion("Trước mặt có gì?").toList()
        assertEquals(1, session.conversationHistory.size)

        passNext = false
        val failedCandidate = testFrame(2L)
        val rep = session.replaceAnchorStaged(frameSource, failedCandidate)
        assertFalse(rep.passed)
        assertTrue(failedCandidate.isWiped)
        assertNotNull(vault.currentAnchorFrame)
        assertEquals(1, session.conversationHistory.size)
    }

    @Test
    fun emptyQuerySkipsVlmAndHistoryCompactsAtThreshold() = runTest {
        val vault = FrameBufferVault()
        val vlm = FakeVlm()
        val session = VqaSession(
            vlm, FakeModelStore(), vault, prompts,
            timingPolicy = SessionTimingPolicy(vqaMaxRetainedTurnsBeforeCompact = 2),
        )
        vault.replace(testFrame(1L))

        val emptyOut = session.askQuestion("   ").toList()
        assertEquals(TaskFailureReason.EMPTY_QUERY, emptyOut.last().failureReason)
        assertEquals(0, vlm.generateCalls)

        session.askQuestion("Câu 1").toList()
        session.askQuestion("Câu 2").toList()
        val thirdTurn = session.askQuestion("Câu 3").toList()
        assertTrue(thirdTurn.any { it.historyCompacted })
        assertTrue(session.wasHistoryCompacted)
        assertEquals(2, session.conversationHistory.size)
    }

    @Test
    fun structuredEvidenceContextInjectsIntoFirstTurnOnly() = runTest {
        val vault = FrameBufferVault()
        val vlm = FakeVlm()
        val session = VqaSession(vlm, FakeModelStore(), vault, prompts)
        vault.replace(testFrame(2L))

        val firstOut = session.askQuestion(
            questionText = "Bên trái có gì?",
            evidenceContextVi = "Ước tính 10.000 đồng.",
        ).toList().last()
        assertTrue(firstOut.isFinal)
        assertTrue(vlm.lastUserPromptVi.contains("Thông tin nhận diện trước đó trên ảnh này: Ước tính 10.000 đồng."))
        assertTrue(vlm.lastUserPromptVi.contains("Bên trái có gì?"))

        vlm.reply = "Tiếp nối."
        val secondOut = session.askQuestion(
            questionText = "Còn bên phải?",
            evidenceContextVi = "Ước tính 10.000 đồng.",
        ).toList().last()
        assertTrue(secondOut.isFinal)
        assertFalse(vlm.lastFollowUpPromptVi.contains("Thông tin nhận diện trước đó"))
    }

    @Test
    fun failedNinthTurnCannotDiscardHistoryOrReuseOldAnswer() = runTest {
        val vault = FrameBufferVault()
        val vlm = FakeVlm()
        val session = VqaSession(vlm, FakeModelStore(), vault, prompts)
        vault.replace(testFrame(3))
        repeat(8) { session.askQuestion("Lượt $it").toList() }
        val before = session.conversationHistory
        assertTrue(session.willCompact)
        vlm.reply = ""
        val empty = session.askQuestion("Câu không có kết quả").toList().last()
        assertEquals(TaskFailureReason.NO_OUTPUT, empty.failureReason)
        assertTrue(empty.streamText.isEmpty())
        assertEquals(before, session.conversationHistory)
        assertFalse(session.wasHistoryCompacted)
        assertFalse(vlm.isKvCacheClean)
        vlm.reply = "Đang viết dở"
        vlm.lastGenerationTruncated = true
        val partial = session.askQuestion("Dài").toList().last()
        assertTrue(partial.isPartialTruncated)
        val retainedAfterPartial = before.takeLast(7) + ConversationTurn(9, "Dài", "Đang viết dở")
        assertEquals((2..9).toList(), session.conversationHistory.map { it.turnIndex })
        assertEquals(retainedAfterPartial, session.conversationHistory)
        assertFalse(vlm.isKvCacheClean)
        vlm.lastGenerationTruncated = false
        vlm.loadOk = false
        assertEquals(TaskFailureReason.VLM_UNAVAILABLE, session.askQuestion("Thiếu bản").toList().last().failureReason)
        assertEquals((2..9).toList(), session.conversationHistory.map { it.turnIndex })
        assertEquals(retainedAfterPartial, session.conversationHistory)
        vlm.loadOk = true
        vlm.reply = "Không xác định."
        assertTrue(session.askQuestion("Hỏi lại").toList().last().historyCompacted)
        assertEquals((3..10).toList(), session.conversationHistory.map { it.turnIndex })
        assertEquals(10, session.conversationHistory.last().turnIndex)
        assertEquals(3, session.conversationHistory.first().turnIndex)
        assertEquals(160, vlm.limit)
        session.clearSession()
        assertTrue(session.conversationHistory.isEmpty())
        assertFalse(session.hasAnchoredImage)
    }

    @Test
    fun vqaStreamsClausesDirectlyThroughClauseSplitterToTts() = runTest {
        val vault = FrameBufferVault()
        val vlm = FakeVlm()
        val session = VqaSession(vlm, FakeModelStore(), vault, prompts)
        vault.replace(testFrame(4L))

        vlm.streamChunks = listOf(
            "Phía trước có một vỉa hè. ",
            "Bên phải có ",
            "hàng cây xanh.",
        )
        val emitted = session.askQuestion("Trước mặt có gì?").toList()
        val ttsClauses = emitted.mapNotNull { it.latestClauseForTts }
        assertTrue(ttsClauses.any { "vỉa hè" in it })
        assertTrue(ttsClauses.any { "cây xanh" in it })
        assertEquals(0, vlm.abortCalls)
        assertTrue(vlm.isKvCacheClean)
        assertEquals(1, session.conversationHistory.size)
        val last = emitted.last()
        assertTrue(last.isFinal)
        assertEquals("Phía trước có một vỉa hè. Bên phải có hàng cây xanh.", last.streamText)
    }

    private class FakeVlm : VlmEngine {
        var loadOk = true
        var reply = "Câu trả lời."
        var streamChunks: List<String>? = null
        var abortCalls = 0
        var limit: Int? = null
        var generateCalls = 0
        var lastUserPromptVi = ""
        var lastFollowUpPromptVi = ""
        override var isLoaded = true
        override var isKvCacheClean = false
        override var lastGenerationTruncated = false
        override suspend fun load(descriptor: ModelDescriptor) = loadOk
        override suspend fun unload() { isLoaded = false }
        override fun markKvCacheDirty() { isKvCacheClean = false }
        override fun generateStream(
            frame: FrameBuffer,
            systemPromptVi: String,
            userPromptVi: String,
            resetKvCache: Boolean,
            maxTokensOverride: Int?,
            enhanceMode: Int,
        ): Flow<String> {
            assertEquals(VlmEnhanceMode.ENHANCE_NONE, enhanceMode)
            generateCalls++
            lastUserPromptVi = userPromptVi
            isKvCacheClean = true
            limit = maxTokensOverride
            val chunks = streamChunks
            return if (chunks != null) kotlinx.coroutines.flow.flow {
                for (chunk in chunks) {
                    if (!isKvCacheClean) break
                    emit(chunk)
                }
            } else flowOf(reply)
        }
        override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?): Flow<String> {
            generateCalls++
            lastFollowUpPromptVi = followUpQuestionVi
            return flowOf("Tiếp nối.")
        }
        override fun abortGeneration() {
            abortCalls++
            isKvCacheClean = false
        }
    }

    private class FakeModelStore : ModelStore {
        override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
        override suspend fun isBundleVerified(bundleId: BundleId) = true
        override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/tmp/m")
    }
}
