package com.visionassistant.application.workspace.capture

import com.visionassistant.application.mode.currency.CurrencyTallyTask
import com.visionassistant.application.mode.finder.ObjectTracker
import com.visionassistant.application.mode.ocr.OcrReadTask
import com.visionassistant.application.mode.scene.SceneDescribeTask
import com.visionassistant.application.mode.sign.SignInterpretTask
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.currency.BanknoteFusionPolicy
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VlmEnhanceMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionTasksTest {
    private val prompts = PromptCatalog("S", "O", "P", "Q", "A", "F")
    private val frame = FrameBuffer(4, 4, ByteArray(48), 10L, 1L)

    @Test
    fun ocrPreservesRawTextAndReportsPartialTruncationFlag() = runTest {
        var ocrInput: FrameBuffer? = null
        var sawEnhanceMode: Int? = null
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override var lastGenerationTruncated = true
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                assertEquals(224, maxTokensOverride)
                ocrInput = frame
                sawEnhanceMode = enhanceMode
                return flowOf("Keep Original English Text")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val ocr = OcrReadTask(vlm, FakeStore(), prompts)
        val out = ocr.executeSingleShot(frame).toList().last()
        assertEquals("Keep Original English Text", out.streamText)
        assertTrue(out.isPartialTruncated)
        org.junit.Assert.assertSame(frame, ocrInput)
        assertEquals(VlmEnhanceMode.ENHANCE_NONE, sawEnhanceMode)

        var sceneInput: FrameBuffer? = null
        var sceneSawEnhanceMode: Int? = null
        val sceneVlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                assertEquals(160, maxTokensOverride)
                sceneInput = frame
                sceneSawEnhanceMode = enhanceMode
                return flowOf("Toàn cảnh đường phố.")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val scenePromptWithWord = prompts.copy(scenePrompt = "Mô tả cảnh và biển chữ phía trước")
        SceneDescribeTask(sceneVlm, FakeStore(), scenePromptWithWord).executeSingleShot(frame).toList().last()
        org.junit.Assert.assertSame(frame, sceneInput)
        assertEquals(VlmEnhanceMode.ENHANCE_NONE, sceneSawEnhanceMode)
    }

    @Test
    fun signInterpreterBlocksTrafficLightsAndUsesPlacardGateForVlmFallback() = runTest {
        val lightOnlySpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                listOf(DetectionBox(54, "Red Light", 0.9f, RectNorm(0.2f, 0.2f, 0.3f, 0.4f)))
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val signEntries = listOf(SignEntry(54, "Red Light", "S.1", "Đèn", "Đèn đỏ", "", blockedSafetyClass = true))
        var vlmLoadCount = 0
        var vlmGenCount = 0
        val vlm = object : VlmEngine {
            override val isLoaded = false
            override val isKvCacheClean = false
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor): Boolean {
                vlmLoadCount++
                return true
            }
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                assertEquals(VlmEnhanceMode.ENHANCE_NONE, enhanceMode)
                assertEquals(64, maxTokensOverride)
                vlmGenCount++
                return flowOf("Lối ra")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val blockedOut = SignInterpretTask(lightOnlySpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(frame).toList().last()
        assertEquals(SignResult.SafetyLightBlocked, blockedOut.signResult)
        assertEquals(0, vlmLoadCount)

        // Blank sky/wall: gate fails -> 0 VLM loads, immediate NoSignDetected
        val blankGateSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(boxes = emptyList(), placardEdgePassed = false, hadAmbiguousMargin = false)
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val blankOut = SignInterpretTask(blankGateSpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(frame).toList().last()
        assertEquals(SignResult.NoSignDetected, blankOut.signResult)
        assertEquals(0, vlmLoadCount)
        assertEquals(0, vlmGenCount)

        // Placard/text edge passes -> plays cached prompt & hands off to VLM
        val placardSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(boxes = emptyList(), placardEdgePassed = true, hadAmbiguousMargin = false)
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val placardOutputs = SignInterpretTask(placardSpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(frame).toList()
        assertEquals(SignInterpretTask.SIGN_VLM_HANDOFF_PROMPT_VI, placardOutputs.first().latestClauseForTts)
        assertEquals(SignResult.PublicSignDescription("Lối ra"), placardOutputs.last().signResult)
        assertEquals(1, vlmLoadCount)
        assertEquals(1, vlmGenCount)
    }

    @Test
    fun currencyTallyZeroBoxNeverColdLoadsVlmAndSpecialistOpenSetFlagsForeign() = runTest {
        val emptySpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        assertFalse(CurrencyTallyTask::class.java.declaredFields.any { VlmEngine::class.java.isAssignableFrom(it.type) })
        val zeroOut = CurrencyTallyTask(emptySpecialist, FakeStore()).executeSingleShot(frame).toList().last()
        assertEquals(0L, zeroOut.currencyResult?.totalConfirmedVnd)
        assertFalse(zeroOut.isOfflineModelMissing)

        // Open-set foreign / spoof note from specialist triggers foreign flag with 0 VLM calls
        val foreignSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = listOf(
                NoteCandidate(
                    boxNorm = RectNorm(0.1f, 0.1f, 0.6f, 0.6f),
                    detectorDenomVnd = 100_000L,
                    detectorScore = 0.72f,
                    classifierProbsByDenom = mapOf(100_000L to 0.12f, 50_000L to 0.05f),
                    nonVndProb = 0.83f,
                    freeEnergy = 2.4f,
                )
            )
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val calibratedOpenSetStore = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
            override suspend fun isBundleVerified(bundleId: BundleId) = true
            override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(
                modelId = modelId,
                banknoteHead = BanknoteHead.VND_ASCENDING_WITH_OTHER,
                energyThreshold = BanknoteFusionPolicy.V6_ENERGY_THRESHOLD,
                artifactRootPath = "/tmp/m",
            )
        }
        val foreignOut = CurrencyTallyTask(foreignSpecialist, calibratedOpenSetStore).executeSingleShot(frame).toList().last()
        assertTrue(foreignOut.currencyResult?.hasRejectedNonVnd == true)
    }

    @Test
    fun objectTrackerEnforcesTwoOfThreePresenceAndKeepHysteresis() = runTest {
        var nextDetections: List<DetectionBox> = emptyList()
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = nextDetections
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val store = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
            override suspend fun isBundleVerified(bundleId: BundleId) = true
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(modelId, minConfidenceScore = 0.40f, artifactRootPath = "/tmp/m")
        }
        val coco = listOf(CocoEntry(41, "cup", "cốc", listOf("cốc")))
        val tracker = ObjectTracker(specialist, store, coco, SessionTimingPolicy(finderFrameTtlMs = 10_000L))
        val target = TargetLexiconMatch(41, "cốc", "cup", "cốc")
        val centerBoxHigh = DetectionBox(41, "cup", 0.50f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f))
        val centerBoxKeep = DetectionBox(41, "cup", 0.32f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f)) // >= 0.75 * 0.40 = 0.30

        // Single spike above tau_c (0.40) must NOT activate tracking yet (1-of-3)
        nextDetections = listOf(centerBoxHigh)
        val u1 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 1L), target, 200L)!!
        assertEquals(SpatialZone.NOT_FOUND, u1.zone)

        // Second hit within window activates tracking (2-of-3)
        nextDetections = listOf(centerBoxHigh)
        val u2 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 2L), target, 300L)!!
        assertEquals(SpatialZone.CENTER, u2.zone)

        // While active, 0.32f (>= 0.75 * 0.40 = 0.30f) is kept by keep hysteresis
        nextDetections = listOf(centerBoxKeep)
        val u3 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 3L), target, 400L)!!
        assertEquals(SpatialZone.CENTER, u3.zone)
        assertEquals(1, u3.matchingCount)

        // FR-FIND-08: even the first miss invalidates the last spoken direction.
        nextDetections = emptyList()
        val u4 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 4L), target, 500L)!!
        assertEquals(SpatialZone.NOT_FOUND, u4.zone)
        assertTrue(u4.zoneChanged)
        val u5 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 5L), target, 600L)!!
        assertEquals(SpatialZone.NOT_FOUND, u5.zone)
    }

    @Test
    fun objectTrackerUsesCalibratedPerClassThresholdAndScalesKeepHysteresis() = runTest {
        var nextDetections: List<DetectionBox> = emptyList()
        val seenDescriptors = mutableListOf<ModelDescriptor>()
        val specialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>): List<DetectionBox> {
                seenDescriptors.add(descriptor)
                return nextDetections
            }
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val bottleThresholds = MutableList(80) { 0.12f }.apply { this[39] = 0.2448f }
        val store = object : ModelStore {
            override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
            override suspend fun isBundleVerified(bundleId: BundleId) = true
            override suspend fun getDescriptor(modelId: ModelRole) =
                ModelDescriptor(
                    modelId = modelId,
                    minConfidenceScore = 0.12f,
                    perClassThresholds = bottleThresholds,
                    artifactRootPath = "/tmp/m",
                )
        }
        val coco = (0 until 80).map { idx ->
            if (idx == 39) CocoEntry(39, "bottle", "chai nước", listOf("chai nước"))
            else CocoEntry(idx, "cls_$idx", "vật_$idx", listOf("vật_$idx"))
        }
        val tracker = ObjectTracker(specialist, store, coco, SessionTimingPolicy(finderFrameTtlMs = 10_000L))
        val target = TargetLexiconMatch(39, "chai nước", "bottle", "chai nước")
        val belowTauBox = DetectionBox(39, "bottle", 0.22f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f))
        val aboveTauBox = DetectionBox(39, "bottle", 0.28f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f))
        val keepHysteresisBox = DetectionBox(39, "bottle", 0.20f, RectNorm(0.4f, 0.3f, 0.6f, 0.7f))

        // 0.22f >= 0.12f global floor, but < 0.2448f calibrated bottle tau_c -> NOT counted
        nextDetections = listOf(belowTauBox)
        tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 1L), target, 200L)
        nextDetections = listOf(aboveTauBox)
        val u2 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 2L), target, 300L)!!
        assertEquals(SpatialZone.NOT_FOUND, u2.zone)

        // Second hit above 0.2448f activates tracking
        nextDetections = listOf(aboveTauBox)
        val u3 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 3L), target, 400L)!!
        assertEquals(SpatialZone.CENTER, u3.zone)

        // While actively tracking, keep score 0.20f >= 0.75 * 0.2448f (= 0.1836f) succeeds and scales descriptor passed to engine
        nextDetections = listOf(keepHysteresisBox)
        val u4 = tracker.processFrame(FrameBuffer(4, 4, ByteArray(48), 100L, 4L), target, 500L)!!
        assertEquals(SpatialZone.CENTER, u4.zone)
        assertEquals(1, u4.matchingCount)
        assertEquals(0.2448f * 0.75f, seenDescriptors.last().perClassThresholds[39], 1e-4f)
    }

    @Test
    fun sceneDescribeStreamsClausesThroughSplitterWhileOcrPreservesSourceText() = runTest {
        var chunks = listOf("Trên vỉa hè có cây xanh. ", "Phía bên phải ", "có ghế đá.")
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> = flowOf(*chunks.toTypedArray())
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }

        val sceneOut = SceneDescribeTask(vlm, FakeStore(), prompts).executeSingleShot(frame).toList()
        val sceneClauses = sceneOut.mapNotNull { it.latestClauseForTts }
        assertTrue(sceneClauses.any { "cây xanh" in it })
        assertTrue(sceneClauses.any { "ghế đá" in it })
        assertTrue(sceneOut.last().isFinal)
        assertEquals("Trên vỉa hè có cây xanh. Phía bên phải có ghế đá.", sceneOut.last().streamText)

        chunks = listOf("Giá 200.000đ. ", "Quán mở cửa.")
        val ocrOut = OcrReadTask(vlm, FakeStore(), prompts).executeSingleShot(frame).toList()
        assertEquals("Giá 200.000đ. Quán mở cửa.", ocrOut.last().streamText)
    }

    @Test
    fun signInterpretBlocksYoloClass54And55DeterministicallyAndFallsBackCleanly() = runTest {
        var vlmCalls = 0
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                vlmCalls++
                return flowOf("Lối thoát hiểm.")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }

        // Class IDs 54 & 55 block deterministically even if SignEntry.blockedSafetyClass is false
        val lightEntries = listOf(
            SignEntry(54, "Signal A", "S.1", "Tín hiệu A", "Tín hiệu A", "", blockedSafetyClass = false),
            SignEntry(55, "Signal B", "S.2", "Tín hiệu B", "Tín hiệu B", "", blockedSafetyClass = false),
        )
        for (classId in listOf(54, 55)) {
            val lightSpecialist = object : SpecialistVisionEngine {
                override suspend fun load(descriptor: ModelDescriptor) = true
                override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                    listOf(DetectionBox(classId, "Signal", 0.91f, RectNorm(0.2f, 0.2f, 0.3f, 0.4f)))
                override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
                override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
                override fun unload(modelId: ModelRole) = Unit
                override fun unloadAll() = Unit
            }
            val blocked = SignInterpretTask(lightSpecialist, vlm, FakeStore(), lightEntries, prompts)
                .executeSingleShot(frame).toList().last()
            assertEquals(SignResult.SafetyLightBlocked, blocked.signResult)
        }
        assertEquals(0, vlmCalls)

        // Zero-magic-string VLM fallback streams raw clauses through splitter and emits PublicSignDescription directly
        val placardSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(boxes = emptyList(), placardEdgePassed = true, hadAmbiguousMargin = false)
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val signEntries = listOf(SignEntry(0, "Stop", "P.102", "Dừng lại", "Dừng lại", "", false))
        val fallbackOut = SignInterpretTask(placardSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(frame).toList()
        assertEquals(1, vlmCalls)
        assertEquals(SignResult.PublicSignDescription("Lối thoát hiểm."), fallbackOut.last().signResult)
        assertTrue(fallbackOut.any { it.latestClauseForTts == "Lối thoát hiểm." })
    }

    @Test
    fun signRoiCropUses20PercentPaddingClampsBoundsAndWipesTempFrame() = runTest {
        val w = 1000
        val h = 1000
        val bytes = ByteArray(w * h * 3) { idx ->
            val px = (idx / 3) % w
            val py = (idx / 3) / w
            if (px in 360 until 640 && py in 360 until 640) 77 else 11
        }
        val largeFrame = FrameBuffer(w, h, bytes, captureMonotonicMs = 10L, frameSeq = 2L)

        // Centered 200x200 box -> +20% padding adds 40px each side -> 280x280 centered crop
        val centered = SignInterpretTask.cropRgbWithContextPadding(
            largeFrame,
            RectNorm(0.40f, 0.40f, 0.60f, 0.60f),
        )
        assertNotNull(centered)
        assertEquals(280, centered!!.widthPx)
        assertEquals(280, centered.heightPx)
        assertEquals(77.toByte(), centered.rgbBytes[0])
        centered.closeZeroFill()

        // Edge box clamps cleanly within [0, 1]
        val corner = SignInterpretTask.cropRgbWithContextPadding(
            largeFrame,
            RectNorm(0.0f, 0.0f, 0.25f, 0.20f),
        )
        assertNotNull(corner)
        assertEquals(300, corner!!.widthPx)
        assertEquals(240, corner.heightPx)
        corner.closeZeroFill()

        // Tiny candidate box expands to minCropDimPx = 160 to avoid upscaling noise
        val tiny = SignInterpretTask.cropRgbWithContextPadding(
            largeFrame,
            RectNorm(0.49f, 0.49f, 0.51f, 0.51f),
        )
        assertNotNull(tiny)
        assertEquals(160, tiny!!.widthPx)
        assertEquals(160, tiny.heightPx)
        tiny.closeZeroFill()

        // Full SignInterpretTask passes cropped frame on candidateRoiBox and wipes it after generation,
        // while keeping full frame on zero-box placard fallback.
        val capturedDims = mutableListOf<Pair<Int, Int>>()
        val capturedRefs = mutableListOf<FrameBuffer>()
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                assertEquals(VlmEnhanceMode.ENHANCE_NONE, enhanceMode)
                assertEquals(64, maxTokensOverride)
                capturedDims += frame.widthPx to frame.heightPx
                capturedRefs += frame
                return flowOf("Cấm dừng đỗ.")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val signEntries = listOf(SignEntry(0, "Stop", "P.102", "Dừng lại", "Dừng lại", "", false))

        val roiSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(
                    boxes = emptyList(),
                    placardEdgePassed = false,
                    hadAmbiguousMargin = true,
                    candidateRoiBox = RectNorm(0.40f, 0.40f, 0.60f, 0.60f),
                )
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val roiOut = SignInterpretTask(roiSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(largeFrame).toList().last()
        assertEquals(SignResult.PublicSignDescription("Cấm dừng đỗ."), roiOut.signResult)
        assertEquals(280 to 280, capturedDims.single())
        assertTrue(capturedRefs.single().isWiped)
        assertTrue(largeFrame.isUsable)

        val zeroBoxSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(boxes = emptyList(), placardEdgePassed = true, hadAmbiguousMargin = false, candidateRoiBox = null)
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        SignInterpretTask(zeroBoxSpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(largeFrame).toList()
        assertEquals(1000 to 1000, capturedDims.last())
        assertSame(largeFrame, capturedRefs.last())

        // #125A: Natural blank sky (placardEdgePassed=false, hadAmbiguousMargin=false, candidateRoiBox=null) -> 0 VLM loads
        val vlmCallsBeforeBlank = capturedDims.size
        val blankSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(
                    boxes = emptyList(),
                    placardEdgePassed = false,
                    hadAmbiguousMargin = false,
                    candidateRoiBox = null,
                )
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val blankOut = SignInterpretTask(blankSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(largeFrame).toList().last()
        assertEquals(SignResult.NoSignDetected, blankOut.signResult)
        assertEquals(vlmCallsBeforeBlank, capturedDims.size)

        largeFrame.closeZeroFill()
        assertNull(SignInterpretTask.cropRgbWithContextPadding(largeFrame, RectNorm(0.2f, 0.2f, 0.8f, 0.8f)))
    }

    @Test
    fun pack125a_naturalPoleOrderLightBlackoutAndMixedTwoStepStreaming() = runTest {
        // 1. Natural reading order groups vertical pole signs top-to-bottom despite small horizontal offset
        val poleTop = DetectionBox(0, "Max50", 0.9f, RectNorm(0.45f, 0.20f, 0.60f, 0.35f))
        val poleBottom = DetectionBox(1, "NoPark", 0.88f, RectNorm(0.42f, 0.42f, 0.57f, 0.58f))
        val rightPole = DetectionBox(2, "Stop", 0.85f, RectNorm(0.75f, 0.24f, 0.90f, 0.40f))
        val sortedSameRowPoles = SignInterpretTask.sortSignsNaturalReadingOrder(listOf(rightPole, poleBottom, poleTop))
        assertEquals(listOf(poleTop, poleBottom, rightPole), sortedSameRowPoles)

        val gantry = DetectionBox(3, "Highway", 0.9f, RectNorm(0.60f, 0.05f, 0.85f, 0.18f))
        val ground = DetectionBox(4, "KeepRight", 0.87f, RectNorm(0.15f, 0.60f, 0.30f, 0.82f))
        assertEquals(listOf(gantry, ground), SignInterpretTask.sortSignsNaturalReadingOrder(listOf(ground, gantry)))

        // Build 1000x1000 image filled with non-zero bright color (200)
        val w = 1000
        val h = 1000
        val coloredFrame = FrameBuffer(w, h, ByteArray(w * h * 3) { 200.toByte() }, captureMonotonicMs = 10L, frameSeq = 3L)

        // 2. Physical pixel blackout of traffic light L (Case 3: K=empty, L!=empty, U!=empty)
        var capturedVlmFrameCopy: ByteArray? = null
        var capturedVlmWidth = 0
        var vlmLoadedOk = true
        var lastUserPrompt = ""
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = vlmLoadedOk
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ): Flow<String> {
                lastUserPrompt = userPromptVi
                capturedVlmFrameCopy = frame.rgbBytes.copyOf()
                capturedVlmWidth = frame.widthPx
                return flowOf("Lối thoát hiểm.")
            }
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val signEntries = listOf(
            SignEntry(0, "Stop", "P.102", "Biển dừng", "Dừng lại", "", blockedSafetyClass = false),
            SignEntry(54, "Red Light", "S.1", "Đèn", "Đèn đỏ", "", blockedSafetyClass = true),
        )
        // L at [0.20..0.30, 0.20..0.30], U union at [0.40..0.60, 0.20..0.50] with +15% padding overlaps up to x=0.37,
        // or if L overlaps edge inside U frame, L region pixels are physically zeroed black (0x00)
        val lightAndUnionSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(
                    boxes = listOf(DetectionBox(54, "Red Light", 0.9f, RectNorm(0.38f, 0.25f, 0.42f, 0.35f))),
                    placardEdgePassed = false,
                    hadAmbiguousMargin = true,
                    candidateRoiBox = RectNorm(0.45f, 0.20f, 0.65f, 0.50f),
                    candidateIsUnion = true,
                )
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val case3Outputs = SignInterpretTask(lightAndUnionSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(coloredFrame).toList()
        assertEquals(SignResult.PublicSignDescription("Lối thoát hiểm."), case3Outputs.last().signResult)
        // Mask check: original frame remains untouched (200), while masked copy blacks out L without touching protected K/U pixels
        val protectedK = RectNorm(0.39f, 0.27f, 0.44f, 0.36f)
        val lightL = RectNorm(0.35f, 0.25f, 0.41f, 0.35f)
        val maskedOnly = SignInterpretTask.maskBoxesBlackCopy(coloredFrame, listOf(lightL), protectBoxes = listOf(protectedK))!!
        val blackIdx = (300 * w + 360) * 3        // inside L, outside K -> must be 0
        val protectedIdx = (300 * w + 400) * 3    // intersection of L and K -> must remain 200
        val cleanIdx = (300 * w + 600) * 3
        assertEquals(0.toByte(), maskedOnly.rgbBytes[blackIdx])
        assertEquals(200.toByte(), maskedOnly.rgbBytes[protectedIdx])
        assertEquals(200.toByte(), maskedOnly.rgbBytes[cleanIdx])
        assertEquals(200.toByte(), coloredFrame.rgbBytes[blackIdx])
        maskedOnly.closeZeroFill()

        // 3. Case 4 Mixed (K != empty && U != empty): Step 1 emits K immediately, Step 2 streams cue + U VLM without K
        val mixedSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(
                    boxes = listOf(
                        DetectionBox(0, "Stop", 0.92f, RectNorm(0.10f, 0.20f, 0.30f, 0.50f)),
                        DetectionBox(54, "Red Light", 0.90f, RectNorm(0.31f, 0.10f, 0.35f, 0.20f)),
                    ),
                    placardEdgePassed = false,
                    hadAmbiguousMargin = true,
                    candidateRoiBox = RectNorm(0.60f, 0.20f, 0.80f, 0.50f),
                    candidateIsUnion = false,
                )
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val mixedOut = SignInterpretTask(mixedSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(coloredFrame).toList()
        assertFalse(mixedOut.first().isFinal)
        assertEquals("Dừng lại.", mixedOut.first().latestClauseForTts)
        val cueOut = mixedOut.firstOrNull { it.latestClauseForTts == SignInterpretTask.SIGN_MIXED_SECOND_PASS_CUE_VI }
        assertNotNull(cueOut)
        assertTrue(cueOut!!.isWaitingForSecondaryVlm)
        assertTrue(mixedOut.any { it.latestClauseForTts == "Lối thoát hiểm." })
        assertTrue(lastUserPrompt.contains("Đã nhận diện biển Dừng lại"))
        assertTrue(lastUserPrompt.contains("không lặp lại"))
        // U crop (+10% pad) width is 0.58..0.82 -> 240px, completely excluding K (0.10..0.30)
        assertNotNull(capturedVlmFrameCopy)
        assertEquals(240, capturedVlmWidth)
        val mixedFinal = mixedOut.last().signResult as? SignResult.RoadSignsDetected
        assertNotNull(mixedFinal)
        assertEquals(1, mixedFinal!!.signs.size)
        assertEquals("Lối thoát hiểm.", mixedFinal.extraSignDescription)
        assertEquals("Dừng lại.\nLối thoát hiểm.", mixedOut.last().streamText)

        // Adjacent U (0.31..0.60) next to K (0.10..0.30): +10% crop clamps left boundary at K.right (0.30 -> 329px width)
        val adjacentMixedSpecialist = object : SpecialistVisionEngine by mixedSpecialist {
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(
                    boxes = listOf(DetectionBox(0, "Stop", 0.92f, RectNorm(0.10f, 0.20f, 0.30f, 0.50f))),
                    placardEdgePassed = false,
                    hadAmbiguousMargin = true,
                    candidateRoiBox = RectNorm(0.31f, 0.20f, 0.60f, 0.50f),
                    candidateIsUnion = false,
                )
        }
        SignInterpretTask(adjacentMixedSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(coloredFrame).toList()
        assertEquals(329, capturedVlmWidth)

        // Graceful degradation if Step 2 VLM fails: keeps valid K intact
        vlmLoadedOk = false
        val degradedOut = SignInterpretTask(mixedSpecialist, vlm, FakeStore(), signEntries, prompts)
            .executeSingleShot(coloredFrame).toList().last()
        val degradedRes = degradedOut.signResult as? SignResult.RoadSignsDetected
        assertNotNull(degradedRes)
        assertNull(degradedRes!!.extraSignDescription)
        assertEquals(1, degradedRes.signs.size)

        coloredFrame.closeZeroFill()
    }

    @Test
    fun bugApp18_signInterpretVlmFallbackPreservesTruncatedValidDescriptionAsPartial() = runTest {
        val placardSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectSignsWithGate(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                SignDetectionResult(boxes = emptyList(), placardEdgePassed = true, hadAmbiguousMargin = false)
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val vlm = object : VlmEngine {
            override val isLoaded = true
            override val isKvCacheClean = true
            override val lastGenerationTruncated = true
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(
                frame: FrameBuffer,
                systemPromptVi: String,
                userPromptVi: String,
                resetKvCache: Boolean,
                maxTokensOverride: Int?,
                enhanceMode: Int,
            ) = flowOf("Khu vực đang ")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val signEntries = listOf(SignEntry(0, "Stop", "P.102", "Dừng lại", "Dừng lại", "", false))
        val out = SignInterpretTask(placardSpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(frame).toList()
        val last = out.last()
        val desc = last.signResult as? SignResult.PublicSignDescription
        assertEquals("Khu vực đang", desc?.text)
        assertEquals(true, desc?.isPartialTruncated)
        assertTrue(last.isPartialTruncated)
    }

    @Test
    fun sortSignsNaturalReadingOrder_isStrictlyTransitiveWithoutTimSortCycleCrash() {
        // 3-pole y-overlap cycle: A=[0.10,0.20] cx=0.80, B=[0.15,0.85] cx=0.50, C=[0.80,0.90] cx=0.20
        val baseCycle = listOf(
            DetectionBox(0, "A", 0.9f, RectNorm(0.75f, 0.10f, 0.85f, 0.20f)),
            DetectionBox(1, "B", 0.9f, RectNorm(0.45f, 0.15f, 0.55f, 0.85f)),
            DetectionBox(2, "C", 0.9f, RectNorm(0.15f, 0.80f, 0.25f, 0.90f)),
        )
        val singleSorted = SignInterpretTask.sortSignsNaturalReadingOrder(baseCycle)
        // Connected components group A, B, C into one y-overlapping band sorted strictly left-to-right (C, B, A).
        assertEquals(listOf(2, 1, 0), singleSorted.map { it.classId })

        // >= 32 narrow distinct poles spanning non-transitive overlap intervals must never crash TimSort.
        val manyCycles = (0 until 40).map { idx ->
            val left = 0.01f + (idx % 10) * 0.09f + (idx / 10) * 0.015f
            val right = left + 0.008f
            val (top, bottom) = when (idx % 3) {
                0 -> 0.10f to 0.20f
                1 -> 0.15f to 0.85f
                else -> 0.80f to 0.90f
            }
            DetectionBox(idx, "S$idx", 0.9f, RectNorm(left, top, right, bottom))
        }.reversed()
        val ordered = SignInterpretTask.sortSignsNaturalReadingOrder(manyCycles)
        assertEquals(40, ordered.size)
        for (i in 1 until ordered.size) {
            assertTrue(ordered[i - 1].boxNorm.centerX <= ordered[i].boxNorm.centerX + 1e-6f)
        }
    }

    @Test
    fun signInterpretFlagsBorderClippedSignWithinTwoPercentMargin() = runTest {
        val edgeSignSpecialist = object : SpecialistVisionEngine {
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
                listOf(DetectionBox(0, "Stop", 0.92f, RectNorm(0.70f, 0.015f, 0.985f, 0.40f)))
            override suspend fun detectObjects(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) = emptyList<DetectionBox>()
            override suspend fun detectAndClassifyNotes(frame: FrameBuffer, descriptor: ModelDescriptor) = emptyList<NoteCandidate>()
            override fun unload(modelId: ModelRole) = Unit
            override fun unloadAll() = Unit
        }
        val signEntries = listOf(SignEntry(0, "Stop", "P.122", "Dừng lại", "Dừng lại", "", false))
        val vlm = object : VlmEngine {
            override val isLoaded = false
            override val isKvCacheClean = false
            override val lastGenerationTruncated = false
            override suspend fun load(descriptor: ModelDescriptor) = true
            override suspend fun unload() = Unit
            override fun markKvCacheDirty() = Unit
            override fun generateStream(frame: FrameBuffer, systemPromptVi: String, userPromptVi: String, resetKvCache: Boolean, maxTokensOverride: Int?, enhanceMode: Int) = flowOf("")
            override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?) = flowOf("")
            override fun abortGeneration() = Unit
        }
        val out = SignInterpretTask(edgeSignSpecialist, vlm, FakeStore(), signEntries, prompts).executeSingleShot(frame).toList().last()
        val res = out.signResult as? SignResult.RoadSignsDetected
        assertNotNull(res)
        assertTrue(res!!.hasEdgeClippedSigns)
    }

    private class FakeStore : ModelStore {
        override suspend fun loadCatalog() = ModelCatalog(3, "1", bundles = emptyList())
        override suspend fun isBundleVerified(bundleId: BundleId) = true
        override suspend fun getDescriptor(modelId: ModelRole) = ModelDescriptor(modelId, artifactRootPath = "/tmp/m")
    }
}
