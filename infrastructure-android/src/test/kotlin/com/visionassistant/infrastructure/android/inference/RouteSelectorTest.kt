package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.infrastructure.android.audio.OfflineSpeechEngine
import com.visionassistant.infrastructure.android.audio.SpeechRoute
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RouteSelectorTest {
    private val selector = RouteSelector()
    private val objectModel = ModelRole.OBJECT_DETECTOR
    private val routes = listOf("GPU", "CPU", "ORT")

    @Test
    fun emptyDetectionIsARealResult() = runTest {
        val attempted = mutableListOf<String>()
        val answer = selector.execute(objectModel, "a", routes, { it }) {
            attempted += it
            emptyList<Int>()
        }
        assertEquals(listOf("GPU"), attempted)
        assertTrue(answer.isEmpty())
    }

    @Test
    fun preferredRouteLivesForOneModelAndOneRevisionOnly() = runTest {
        val attempted = mutableListOf<String>()
        suspend fun probe(model: ModelRole, version: String, allowed: Set<String>) =
            selector.execute(model, version, routes, { it }) {
                attempted += it
                it.takeIf { path -> path in allowed }
            }
        assertEquals("ORT", probe(objectModel, "a", setOf("ORT")))
        assertEquals(routes, attempted)
        attempted.clear()
        assertEquals("ORT", probe(objectModel, "a", routes.toSet()))
        assertEquals(listOf("ORT"), attempted)
        assertEquals("GPU", probe(ModelRole.TRAFFIC_SIGN, "a", routes.toSet()))
        assertEquals("GPU", probe(objectModel, "b", routes.toSet()))
        selector.forget(objectModel)
        assertEquals("CPU", probe(objectModel, "b", setOf("CPU")))
    }

    @Test
    fun brokenPairIsRetriedAsAUnitWithoutCommittingPartialResults() = runTest {
        val path = selector.execute(ModelRole.BANKNOTE_FUSION, "a", routes, { it }) {
            when (it) {
                "GPU" -> throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
                "CPU" -> null
                else -> listOf(50_000)
            }
        }
        assertEquals(listOf(50_000), path)
    }

    @Test
    fun engineFailureAndInvalidSchemaAreDifferent() = runTest {
        for (bad in listOf(false, true)) {
            val error = runCatching {
                selector.execute<String, String>(objectModel, "a", routes, { it }) {
                    if (bad) throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
                    null
                }
            }.exceptionOrNull() as InferenceFailure
            assertEquals(if (bad) TaskFailureReason.INCOMPATIBLE_OUTPUT else TaskFailureReason.ENGINE_UNAVAILABLE, error.reason)
        }
    }

    @Test
    fun inconsistentDetectorPacketsAreNeverTreatedAsNoObject() {
        val labels = listOf("cup", "book")
        val good = floatArrayOf(1f, 0.9f, 0.25f, 0.25f, 0.75f, 0.75f)
        assertEquals("book", VisionPackets.boxes(good, labels).single().label)
        for (bad in listOf(good.copyOf(5), good.copyOf().apply { this[0] = 2f },
            good.copyOf().apply { this[1] = Float.NaN }, good.copyOf().apply { this[2] = 1f })) {
            assertThrows(InferenceFailure::class.java) { VisionPackets.boxes(bad, labels) }
        }
        assertTrue(VisionPackets.boxes(floatArrayOf(1f, 0f), labels, flags = true).isEmpty())
        assertThrows(InferenceFailure::class.java) { VisionPackets.boxes(floatArrayOf(), labels, flags = true) }

        val gateWithRoi = VisionPackets.signGatePacket(
            floatArrayOf(0f, 1f, 1f, 0.10f, 0.20f, 0.30f, 0.40f),
            labels,
        )
        assertFalse(gateWithRoi.placardEdgePassed)
        assertTrue(gateWithRoi.hadAmbiguousMargin)
        assertFalse(gateWithRoi.candidateIsUnion)
        assertTrue(gateWithRoi.boxes.isEmpty())
        assertEquals(RectNorm(0.10f, 0.20f, 0.30f, 0.40f), gateWithRoi.candidateRoiBox)

        val unionGateWithRoi = VisionPackets.signGatePacket(
            floatArrayOf(0f, 1f, 2f, 0.10f, 0.20f, 0.50f, 0.60f),
            labels,
        )
        assertTrue(unionGateWithRoi.candidateIsUnion)
        assertEquals(RectNorm(0.10f, 0.20f, 0.50f, 0.60f), unionGateWithRoi.candidateRoiBox)

        val legacyGate = VisionPackets.signGatePacket(floatArrayOf(1f, 0f, 0f, 0.9f, 0.1f, 0.1f, 0.5f, 0.5f), labels)
        assertTrue(legacyGate.placardEdgePassed)
        assertNull(legacyGate.candidateRoiBox)
        assertEquals(1, legacyGate.boxes.size)
        assertEquals("cup", legacyGate.boxes.single().label)
    }

    @Test
    fun indexMappingAndShapeAreCheckedBeforeComputingADenomination() {
        val note = FloatArray(17)
        note[2] = 1f
        note[3] = 1f
        note[4] = 0f
        note[5] = 0.91f
        note[6 + 6] = 0.9f
        note[15] = 0.1f
        note[16] = -3.41f
        val parsed = VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, note).single()
        assertEquals(100000L, parsed.detectorDenomVnd)
        assertEquals(0.9f, parsed.classifierProbsByDenom.getValue(100000L), 1e-6f)
        assertThrows(InferenceFailure::class.java) { VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, note.copyOf(16)) }
        assertThrows(InferenceFailure::class.java) { VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, note.copyOf().apply { this[4] = 9f }) }
        assertThrows(InferenceFailure::class.java) { VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, note.copyOf().apply { this[6] = 0.8f }) }
        assertThrows(InferenceFailure::class.java) { VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, note.copyOf().apply { this[16] = Float.NaN }) }
    }

    @Test
    fun qnnFallbackUnloadsFailedPrefixBeforeAttemptingNextRoute() = runTest {
        val ledger = StageLedger()
        val log = mutableListOf<String>()
        val htpCandidate = NativeSpecialistEngine.ExecutionCandidate(
            File("/tmp/det.bin"), File("/tmp/cls.bin"),
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, "/lib/libQnnHtp.so", "/lib/libQnnSystem.so", "yoloe11s_htp",
        )
        val ortCandidate = NativeSpecialistEngine.ExecutionCandidate(
            File("/tmp/det.onnx"), File("/tmp/cls.onnx"),
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, "/lib/libonnxruntime.so", "", "yoloe11s_onnx",
        )
        val candidates = listOf(htpCandidate, ortCandidate)
        val frame = FrameBuffer(4, 4, ByteArray(48), 1L, 1L)

        // 1. Detector null on QNN HTP -> immediately unloads candidate.jniKey before ORT runs
        val detSel = RouteSelector()
        val detCall = ledger.begin(ModelRole.OBJECT_DETECTOR, "r1")
        val detRes = NativeSpecialistEngine.executeDetectorAttemptLoop(
            runRoute = { onFailed, block -> detSel.execute(ModelRole.OBJECT_DETECTOR, "r1", candidates, { it.jniKey }, onFailed, block) },
            expectedClasses = 2,
            labels = listOf("cup", "book"),
            signs = false,
            signPolicy = null,
            thresholds = null,
            desc = ModelDescriptor(ModelRole.OBJECT_DETECTOR, bundleVersion = "r1"),
            frame = frame,
            call = detCall,
            unloadPrefix = { prefix -> log += "unload:$prefix" },
            runSignsWithGate = { _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _ -> null },
            runYoloDetector = { key, _, _, _, _, _, _, _, _, _, _, _, _ ->
                log += "run:$key"
                if (key == "yoloe11s_htp") null else floatArrayOf(0f, 0.9f, 0.1f, 0.1f, 0.5f, 0.5f)
            },
        )
        assertEquals(1, detRes.boxes.size)
        assertEquals(listOf("run:yoloe11s_htp", "unload:yoloe11s_htp", "run:yoloe11s_onnx"), log)

        // 2. VND fusion INCOMPATIBLE_OUTPUT (stats[2] == 1L) on QNN HTP -> immediately unloads "vnd_" before ORT runs
        log.clear()
        val vndSel = RouteSelector()
        val vndCall = ledger.begin(ModelRole.BANKNOTE_FUSION, "r1")
        val validNote = FloatArray(17).apply {
            this[2] = 1f; this[3] = 1f; this[4] = 0f; this[5] = 0.91f
            this[6 + 6] = 0.9f; this[15] = 0.1f; this[16] = -3.41f
        }
        val notes = NativeSpecialistEngine.executeFusionAttemptLoop(
            runRoute = { onFailed, block -> vndSel.execute(ModelRole.BANKNOTE_FUSION, "r1", candidates, { it.jniKey }, onFailed, block) },
            head = BanknoteHead.VND_ASCENDING_WITH_OTHER,
            descriptor = ModelDescriptor(ModelRole.BANKNOTE_FUSION, bundleVersion = "r1"),
            rgbBytes = frame.rgbBytes,
            widthPx = frame.widthPx,
            heightPx = frame.heightPx,
            call = vndCall,
            unloadPrefix = { prefix -> log += "unload:$prefix" },
            runVndFusion = { detPath, _, backend, _, _, _, _, _, _, _, _, _, stats ->
                val isHtp = backend.endsWith("libQnnHtp.so")
                log += "vnd:${if (isHtp) "htp" else "ort"}:${File(detPath).name}"
                stats[0] = 1L
                stats[1] = 1L
                if (isHtp) {
                    stats[2] = 1L // invalid / INCOMPATIBLE_OUTPUT
                    null
                } else {
                    stats[2] = 0L
                    stats[3] = 1L
                    validNote
                }
            },
        )
        assertEquals(1, notes.size)
        assertEquals(listOf("vnd:htp:det.bin", "unload:vnd_", "vnd:ort:det.onnx"), log)

        // 3. OfflineSpeechEngine Moonshine QNN DLC routes failing -> unloads "stt_" before next route, ORT never unloads
        log.clear()
        val sttSel = RouteSelector()
        val sttText = OfflineSpeechEngine.executeRecognitionRoutes(
            selector = sttSel,
            modelId = ModelRole.SPEECH_TO_TEXT,
            revision = "r1",
            tier = PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE,
            artifactRootPath = "/tmp/stt",
            samples = FloatArray(1600),
            lib = { it },
            unloadPrefix = { prefix -> log += "unload:$prefix" },
            transcribe = { _, mainLib, _, _, _, metrics ->
                log += "stt:$mainLib"
                metrics[0] = 1L
                if (mainLib == "libonnxruntime.so") "xin chao" else null
            },
            onTrace = { _, _, _ -> },
            nextAttempt = { 1 },
        )
        assertEquals("xin chao", sttText)
        assertEquals(
            listOf(
                "stt:libQnnGpu.so", "unload:stt_",
                "stt:libQnnCpu.so", "unload:stt_",
                "stt:libonnxruntime.so",
            ),
            log,
        )
        assertNull(NativeSpecialistEngine.failedQnnPrefix(ModelRole.OBJECT_DETECTOR, ortCandidate))
        assertNull(OfflineSpeechEngine.failedQnnPrefix(SpeechRoute.ORT))

        // Dynamic label size supports COCO-80 and Objects365-365 seamlessly
        assertEquals(82, NativeSpecialistEngine.expectedDetectorClasses(signs = true, labels = emptyList()))
        assertEquals(80, NativeSpecialistEngine.expectedDetectorClasses(signs = false, labels = emptyList()))
        assertEquals(80, NativeSpecialistEngine.expectedDetectorClasses(signs = false, labels = List(80) { "c$it" }))
        assertEquals(365, NativeSpecialistEngine.expectedDetectorClasses(signs = false, labels = List(365) { "o$it" }))

        // YOLOE-11s alias subdir unloads both wire prefix and active jniKey prefixes
        val preparedPlans = java.util.concurrent.ConcurrentHashMap<ModelRole, NativeSpecialistEngine.Plan>()
        val yoloeHtp = htpCandidate.copy(jniKey = "yoloe-11s-o365_htp")
        val yoloeOrt = ortCandidate.copy(jniKey = "yoloe-11s-o365_ort")
        preparedPlans[ModelRole.OBJECT_DETECTOR] = NativeSpecialistEngine.Plan("r3-o365", listOf(yoloeHtp, yoloeOrt))
        val releasedPrefixes = mutableListOf<String>()
        NativeSpecialistEngine.unloadPrepared(
            prepared = preparedPlans,
            router = detSel,
            modelId = ModelRole.OBJECT_DETECTOR,
            nativeLoaded = true,
        ) { releasedPrefixes += it }
        assertFalse(preparedPlans.containsKey(ModelRole.OBJECT_DETECTOR))
        assertTrue(releasedPrefixes.any { it.startsWith("yoloe-11s-o365_") })
        assertTrue("yoloe-11s-o365_htp" in releasedPrefixes && "yoloe-11s-o365_ort" in releasedPrefixes)
    }
}
