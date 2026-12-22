package com.visionassistant

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.VlmEnhanceMode
import com.visionassistant.e2e.DatasetImport
import com.visionassistant.e2e.DatasetVlmRequest
import com.visionassistant.e2e.installedDescriptors
import com.visionassistant.e2e.measureClausesTts
import com.visionassistant.e2e.transcribeDataset
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DatasetContractTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun importDoesNotResetTheInstalledStoreAndCannotMistakeLengthForIdentity() {
        val home = files.newFolder("private")
        val production = listOf("models/active", "model-sets/old/active", "ota/state.json").map {
            File(home, it).apply { parentFile?.mkdirs(); writeText("preserve") }
        }
        val src = files.newFolder("external")
        val sources = BundleId.entries.map { File(src, it.wireId).apply { mkdir() }.resolve("file") }
        sources.forEach { it.writeText("111") }
        val imported = DatasetImport(src, home)
        imported.stage(reset = true)
        sources.first().writeText("222")
        assertThrows(IllegalStateException::class.java, imported::removeVerifiedSource)
        assertTrue(sources.all { it.exists() })
        imported.stage(reset = false)
        assertEquals("222", File(imported.home, "models/${BundleId.RUNTIME.wireId}/file").readText())
        imported.removeVerifiedSource()
        assertFalse(src.exists())
        assertThrows(IllegalArgumentException::class.java) { DatasetImport(home, home).stage(reset = true) }
        assertTrue(production.all { it.readText() == "preserve" })
    }

    @Test fun allReceiptsAreVerifiedBeforeAnyDescriptorCanReachTheEngines() = runTest {
        val checked = mutableSetOf<BundleId>()
        var valid = false
        var reads = 0
        val store = object : ModelStore {
            override suspend fun loadCatalog() = error("Use the catalog only for policy")
            override suspend fun isBundleVerified(bundleId: BundleId): Boolean {
                checked += bundleId
                return valid || bundleId != BundleId.VLM
            }
            override suspend fun getDescriptor(modelId: ModelRole): ModelDescriptor {
                assertEquals(BundleId.entries.toSet(), checked)
                reads++
                return ModelDescriptor(modelId, artifactRootPath = "valid", runtimeRootPath = "runtime",
                    bundleVersion = "verified", installedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT)
            }
        }
        assertTrue(runCatching { installedDescriptors(store) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, reads)
        checked.clear()
        valid = true
        assertEquals(ModelRole.entries.toSet(), installedDescriptors(store).keys)
        assertEquals(6, reads)
    }

    @Test fun aWarmGraphGetsTheModeAndPromptOfEveryRow() = runTest {
        val engine = WarmGraph()
        val prompts = PromptCatalog("scene", "ocr", "sign", "ask", "a", "follow")
        val frame = FrameBuffer(1, 1, byteArrayOf(1, 2, 3), 0, 1)
        val modes = listOf(FeatureMode.SCENE, FeatureMode.OCR, FeatureMode.VQA)
        for (mode in modes) {
            val request = DatasetVlmRequest(mode, "what?", "", if (mode == FeatureMode.VQA) 18 else 0)
            val response = request.execute(engine, ModelDescriptor(ModelRole.VISION_LANGUAGE), frame, prompts, "system")
            assertEquals("x", response?.text)
        }
        assertEquals(modes.map(VlmGenerationConfig::forMode), engine.configurations)
        assertEquals(listOf("scene", "ocr", "ask what?"), engine.prompts)
        assertEquals(listOf(modes[0].maxNewTokens, modes[1].maxNewTokens, 18), engine.limits)
        assertEquals(List(modes.size) { VlmEnhanceMode.ENHANCE_NONE }, engine.enhancements)
        assertTrue(engine.configurations.all { it.contextWindowTokens == 4096 && it.repetitionPenalty == 1.05f })
    }

    @Test fun invalidWavNeverStartsMicrophoneAndValidPcmIsTranscribedAsRecorded() = runTest {
        val speech = CapturedSpeech()
        val bytes = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(40).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(4).putShort(16384).putShort(-16384)
        assertEquals("wav_missing", transcribeDataset(speech, null).status)
        assertEquals("wav_invalid", transcribeDataset(speech, bytes.array().copyOf(46)).status)
        val accepted = transcribeDataset(speech, bytes.array())
        assertEquals("ok", accepted.status)
        assertEquals(0.5, accepted.rms, 0.000001)
        bytes.putInt(24, 48_000)
        assertEquals("wav_invalid", transcribeDataset(speech, bytes.array()).status)
        assertEquals(1, speech.calls)
    }

    @Test fun synthesisUsesTheRequestedRateAndTheFirstNonemptyPcm() = runTest {
        val speech = CapturedSpeech()
        var clock = 0L
        val stats = measureClausesTts(speech, "Một câu ngắn.", 1.5f, 80) { clock.also { clock += 2_000_000 } }
        assertTrue(stats.complete)
        assertEquals(listOf(1.5f), speech.speeds)
        assertEquals(2.0, stats.ttfaMs, 0.0)
        assertEquals(2, stats.totalSamples)
        assertEquals(9, stats.maxStep)
        speech.empty = true
        assertFalse(measureClausesTts(speech, "Thử lại.", 1f, 80).complete)
    }

    private class CapturedSpeech : SpeechEngine {
        val speeds = mutableListOf<Float>()
        var calls = 0
        var empty = false
        override val hasMicrophone = true
        override val isSttReady = true
        override val isTtsReady = true
        override fun stopAudio() = Unit
        override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) =
            error("No speaker")
        override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
            error("No microphone")
        override suspend fun transcribePcm16k(pcm16k: FloatArray): SttResult {
            calls++
            assertEquals(listOf(0.5f, -0.5f), pcm16k.toList())
            return SttResult(SttStatus.SUCCESS, "Xin chào")
        }
        override suspend fun synthesizeClausePcm(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): ShortArray {
            speeds += speedScale
            return if (empty) shortArrayOf() else shortArrayOf(-5, 4)
        }
    }

    private class WarmGraph : VlmEngine {
        val configurations = mutableListOf<VlmGenerationConfig>()
        val prompts = mutableListOf<String>()
        val limits = mutableListOf<Int?>()
        val enhancements = mutableListOf<Int>()
        override val isLoaded = true
        override val isKvCacheClean = true
        override val lastGenerationTruncated = false
        override suspend fun load(descriptor: ModelDescriptor) = error("Supply the mode")
        override suspend fun load(descriptor: ModelDescriptor, generationConfig: VlmGenerationConfig): Boolean {
            configurations += generationConfig
            return true
        }
        override suspend fun unload() = Unit
        override fun markKvCacheDirty() = Unit
        override fun abortGeneration() = Unit
        override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = error("Unexpected follow-up")
        override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String,
            resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("x").also {
            assertTrue(resetKvCache)
            prompts += userPromptVi
            limits += maxTokensOverride
            enhancements += enhanceMode
        }
    }
}
