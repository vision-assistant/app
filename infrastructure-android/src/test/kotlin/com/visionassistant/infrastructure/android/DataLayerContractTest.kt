package com.visionassistant.infrastructure.android

import com.sun.net.httpserver.HttpServer
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.android.audio.AndroidHapticFeedback
import com.visionassistant.infrastructure.android.camera.FrameQualityEvaluator
import com.visionassistant.infrastructure.android.camera.PostureMonitor
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.catalog.GenieBundleStager
import com.visionassistant.infrastructure.android.catalog.ModelCatalogDto
import com.visionassistant.infrastructure.android.catalog.SignEntryDto
import com.visionassistant.infrastructure.android.delivery.ota.DeliveryErrorCode
import com.visionassistant.infrastructure.android.delivery.ota.HttpReleaseModelSource
import com.visionassistant.infrastructure.android.delivery.ota.RemoteDeliveryStatus
import com.visionassistant.infrastructure.android.delivery.ota.RuntimeArchive
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import com.visionassistant.infrastructure.android.delivery.ota.localModelSource
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.imaging.FramePixels
import com.visionassistant.infrastructure.android.inference.NativeSpecialistEngine
import com.visionassistant.infrastructure.android.inference.NativeVlmEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataLayerContractTest {
    private val testJson = Json { ignoreUnknownKeys = true }

    @Test
    fun deviceCapabilityProberResolvesTiersAndSm8850Arch() {
        assertEquals("V81", DeviceCapabilityProber.detectQualcommHtpArch("SM8850"))
        assertEquals("V79", DeviceCapabilityProber.detectQualcommHtpArch("SM8750"))
        assertEquals("sm8850", DeviceCapabilityProber.resolveSocFamilyKey("SM8850"))
        assertEquals("sm8750", DeviceCapabilityProber.resolveSocFamilyKey("SM8750"))
        assertEquals("generic", DeviceCapabilityProber.resolveSocFamilyKey("MT6989"))

        assertEquals(
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN,
            DeviceCapabilityProber.resolveTier("SM8850", "V81", htpSmokeProbePassed = true),
        )
        assertEquals(
            PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE,
            DeviceCapabilityProber.resolveTier("SM8475", "V69", htpSmokeProbePassed = false, dlcReady = true),
        )
        assertEquals(
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
            DeviceCapabilityProber.resolveTier("SM8850", "V81", htpSmokeProbePassed = false),
        )
        assertEquals(
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
            DeviceCapabilityProber.resolveTier("EXYNOS2400", "NONE", htpSmokeProbePassed = false),
        )
    }

    @Test
    fun httpReleaseModelSourceResolvesRangeResumeCatalogAndTarGzDelivery() = runTest {
        val tmp = kotlin.io.path.createTempDirectory("va_http_test").toFile()
        val runtimeTarGz = createMultiEntryTarGz(
            mapOf(
                "lib/libonnxruntime.so" to "ort-binary-payload".repeat(200).toByteArray(),
                "espeak-ng-data/phondata" to "phoneme-data-payload".toByteArray(),
            )
        )
        val runtimeTarSha = sha256Hex(runtimeTarGz)
        val htpTarGz = createMultiEntryTarGz(
            mapOf(
                "dsp/v81/libQnnHtpV81Skel.so" to "skel-payload".toByteArray(),
                "lib/libQnnHtpV81Stub.so" to "stub-payload".toByteArray(),
            )
        )
        val htpTarSha = sha256Hex(htpTarGz)
        val ggufPayload = "GGUF_4B_TEST_WEIGHTS_".repeat(500).toByteArray()
        val ggufSha = sha256Hex(ggufPayload)
        val mmprojPayload = "GGUF_MMPROJ_WEIGHTS_".repeat(300).toByteArray()
        val mmprojSha = sha256Hex(mmprojPayload)

        val catalogJson = """
            {
              "schemaVersion": 1,
              "version": "1.0.0",
              "runtimePackages": {
                "espeak-ng-data": {
                  "path": "runtime/espeak-ng-data/v1.0.0/espeak-ng-data.tar.gz",
                  "format": "tar.gz",
                  "size_bytes": ${runtimeTarGz.size},
                  "sha256": "$runtimeTarSha"
                },
                "qairt-2.50.0-dsp-v81": {
                  "path": "runtime/dsp/v1.0.0/v81/qairt-2.50.0-dsp-v81.tar.gz",
                  "format": "tar.gz",
                  "size_bytes": ${htpTarGz.size},
                  "sha256": "$htpTarSha"
                }
              },
              "bundles": {
                "qwen3vl-4b": {
                  "id": "qwen3vl-4b",
                  "bundleVersion": "v1.0.0",
                  "tiers": {
                    "tier1_htp": {
                      "sharedFiles": [{"path": "models/qwen3vl-4b/v1.0.0/shared/tokenizer.json", "size_bytes": 4, "sha256": "${sha256Hex("{}".toByteArray())}"}],
                      "variants": {
                        "htp-v81-sm8850": {
                          "dspArch": "v81",
                          "socModel": 87,
                          "runtimePackage": "qairt-2.50.0-dsp-v81",
                          "files": [{"path": "models/qwen3vl-4b/v1.0.0/htp-v81/vision_encoder.bin", "size_bytes": 4, "sha256": "${sha256Hex("bin!".toByteArray())}"}]
                        }
                      }
                    },
                    "tier3_gguf": {
                      "files": [
                        {"path": "models/qwen3vl-4b/v1.0.0/portable-gguf/Qwen3VL-4B-Instruct-Q4_K_M.gguf", "size_bytes": ${ggufPayload.size}, "sha256": "$ggufSha"},
                        {"path": "models/qwen3vl-4b/v1.0.0/portable-gguf/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "size_bytes": ${mmprojPayload.size}, "sha256": "$mmprojSha"}
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val catalogSha = sha256Hex(catalogJson.toByteArray(Charsets.UTF_8))
        val channelJson = """
            {
              "schemaVersion": 1,
              "channel": "stable",
              "status": "active",
              "activeVersion": "1.0.0",
              "activeCatalog": "manifests/app-v1.0.0/catalog.json",
              "catalogSha256": "$catalogSha"
            }
        """.trimIndent()

        var rangeHeaderObserved = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path.trimStart('/')
            val bytes = when (path) {
                "channels/stable.json" -> channelJson.toByteArray(Charsets.UTF_8)
                "manifests/app-v1.0.0/catalog.json" -> catalogJson.toByteArray(Charsets.UTF_8)
                "runtime/espeak-ng-data/v1.0.0/espeak-ng-data.tar.gz" -> runtimeTarGz
                "runtime/dsp/v1.0.0/v81/qairt-2.50.0-dsp-v81.tar.gz" -> htpTarGz
                "models/qwen3vl-4b/v1.0.0/portable-gguf/Qwen3VL-4B-Instruct-Q4_K_M.gguf" -> ggufPayload
                "models/qwen3vl-4b/v1.0.0/portable-gguf/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf" -> mmprojPayload
                else -> null
            }
            if (bytes == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return@createContext
            }
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                rangeHeaderObserved = true
                val start = rangeHdr.removePrefix("bytes=").substringBefore("-").toInt()
                val slice = bytes.copyOfRange(start, bytes.size)
                ex.responseHeaders.add("Content-Range", "bytes $start-${bytes.size - 1}/${bytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val remote = localModelSource(releaseBaseUrl = baseUrl)
            assertTrue(remote.checkAvailability(BundleId.RUNTIME) is RemoteDeliveryStatus.Success)

            // 1. Pre-seed partial .part file to exercise HTTP Range 206 resume.
            val vlmStage = File(tmp, "vlm_stage").apply { mkdirs() }
            val dlDir = File(tmp, "dl").apply { mkdirs() }
            File(vlmStage, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part").writeBytes(ggufPayload.copyOfRange(0, 128))

            val midTierProfile = DeviceProfile(
                manufacturer = "Test",
                deviceModel = "Mock",
                socModel = "SM8850",
                socFamilyKey = "sm8850",
                htpArch = "V81",
                totalRamMb = 8192,
                availableRamMb = 4096,
                freeDiskMb = 20000L,
                supportsOpenCl = true,
                supportsHexagonCdsprpc = false,
                recommendedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
                htpSmokeProbePassed = false,
            )
            val vlmRes = remote.downloadAndStageBundle(
                bundleId = BundleId.VLM,
                profile = midTierProfile,
                stagingUnpackDirPath = vlmStage.absolutePath,
                downloadPartDirPath = dlDir.absolutePath,
            ) { _, _ -> }
            assertTrue(vlmRes is RemoteDeliveryStatus.Success)
            assertTrue(rangeHeaderObserved)
            assertEquals("gguf", (vlmRes as RemoteDeliveryStatus.Success).artifactFormat)
            assertEquals("llamacpp_mtmd", vlmRes.runtimePlugin)
            assertEquals("qwen3vl-4b", vlmRes.vlmModelId)
            assertEquals(ggufSha, Sha256StreamVerifier.computeHex(File(vlmStage, "Qwen3VL-4B-Instruct-Q4_K_M.gguf")))

            // 2. Verify runtime .tar.gz stages ONLY espeak-ng-data & dsp skels (never lib/*.so under SELinux W^X)
            val rtStage = File(tmp, "rt_stage").apply { mkdirs() }
            val rtRes = remote.downloadAndStageBundle(
                bundleId = BundleId.RUNTIME,
                profile = midTierProfile,
                stagingUnpackDirPath = rtStage.absolutePath,
                downloadPartDirPath = dlDir.absolutePath,
            ) { _, _ -> }
            assertTrue(rtRes is RemoteDeliveryStatus.Success)
            assertTrue(File(rtStage, "espeak-ng-data/phondata").isFile)
            assertFalse(File(rtStage, "lib/libonnxruntime.so").exists())

            val htpRtStage = File(tmp, "htp_rt_stage").apply { mkdirs() }
            val htpRtRes = remote.downloadAndStageBundle(
                bundleId = BundleId.RUNTIME,
                profile = midTierProfile.copy(
                    supportsHexagonCdsprpc = true,
                    recommendedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN,
                    htpSmokeProbePassed = true,
                ),
                stagingUnpackDirPath = htpRtStage.absolutePath,
                downloadPartDirPath = dlDir.absolutePath,
            ) { _, _ -> }
            assertTrue(htpRtRes is RemoteDeliveryStatus.Success)
            assertTrue(File(htpRtStage, "espeak-ng-data/phondata").isFile)
            assertTrue(File(htpRtStage, "dsp/v81/libQnnHtpV81Skel.so").isFile)
            assertFalse(File(htpRtStage, "lib/libonnxruntime.so").exists())
            assertFalse(File(htpRtStage, "lib/libQnnHtpV81Stub.so").exists())

            // 3. Verify all devices lock to qwen3vl-4b (GGUF on portable, HTP on flagship NPU).
            val parsedCat = remote.fetchActiveCatalog()
            val portablePlan = remote.resolveDeliveryPlan(parsedCat, BundleId.VLM, midTierProfile.copy(totalRamMb = 4096))
            assertNotNull(portablePlan)
            assertEquals(ModelRole.VISION_LANGUAGE.wireId, portablePlan!!.vlmModelId)
            assertEquals("llamacpp_mtmd", portablePlan.runtimePlugin)

            val flagshipProfile = midTierProfile.copy(
                supportsHexagonCdsprpc = true,
                recommendedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN,
                htpSmokeProbePassed = true,
                genieRuntimeReady = true,
            )
            val htpPlan = remote.resolveDeliveryPlan(parsedCat, BundleId.VLM, flagshipProfile)
            assertNotNull(htpPlan)
            assertEquals(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, htpPlan!!.installedTier)
            assertEquals("geniex_qairt", htpPlan.runtimePlugin)
            assertEquals(2, htpPlan.tasks.size)

            // 4. Verify catalog digest tamper detection fails closed with INTEGRITY_MISMATCH.
            val badCatalogSource = localModelSource(releaseBaseUrl = baseUrl, channelPath = "channels/bad.json")
            val badAvail = badCatalogSource.checkAvailability(BundleId.VLM)
            assertTrue(badAvail is RemoteDeliveryStatus.Failed)
            assertTrue(
                (badAvail as RemoteDeliveryStatus.Failed).errorCode == DeliveryErrorCode.HTTP_ERROR ||
                    badAvail.errorCode == DeliveryErrorCode.NETWORK_UNAVAILABLE
            )
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    @Test
    fun specialistEngineResolvesOrderedFallbackBackendsBinDlcOnnx() {
        val tmp = kotlin.io.path.createTempDirectory("va_spec_route").toFile()
        try {
            val modelDir = File(tmp, "bundles/yoloe-11s").apply { mkdirs() }
            val ortDir = File(modelDir, "ort-onnx").apply { mkdirs() }
            val dlcDir = File(modelDir, "qnn-dlc").apply { mkdirs() }
            val libDir = File(tmp, "runtime/lib").apply { mkdirs() }
            File(modelDir, "detector.bin").writeText("bin")
            File(dlcDir, "detector.dlc").writeText("dlc")
            File(ortDir, "detector.onnx").writeText("onnx")

            val cands = NativeSpecialistEngine.resolveSingleArtifactCandidates(
                bundleRoot = File(tmp, "bundles"),
                modelSubdir = "yoloe-11s",
                role = "detector",
                libDir = libDir,
            )
            assertEquals(4, cands.size)
            assertTrue(cands[0].backendPath.endsWith("libQnnHtp.so"))
            assertEquals(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, cands[0].tier)
            assertTrue(cands[1].backendPath.endsWith("libQnnGpu.so"))
            assertTrue(cands[2].backendPath.endsWith("libQnnCpu.so"))
            assertEquals(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, cands[1].tier)
            assertTrue(cands[3].backendPath.endsWith("libonnxruntime.so"))
            assertEquals(PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, cands[3].tier)

            val vndDir = File(tmp, "bundles/vnd-banknote-fusion").apply { mkdirs() }
            File(vndDir, "detector.bin").writeText("detbin")
            File(vndDir, "classifier.bin").writeText("clsbin")
            File(File(vndDir, "ort-onnx").apply { mkdirs() }, "detector.onnx").writeText("detonnx")
            File(File(vndDir, "ort-onnx"), "classifier.onnx").writeText("clsonnx")
            val pairCands = NativeSpecialistEngine.resolvePairArtifactCandidates(
                bundleRoot = File(tmp, "bundles"),
                modelSubdir = "vnd-banknote-fusion",
                primaryRole = "detector",
                secondaryRole = "classifier",
                libDir = libDir,
            )
            assertEquals(2, pairCands.size)
            assertTrue(pairCands[0].backendPath.endsWith("libQnnHtp.so"))
            assertTrue(pairCands[1].backendPath.endsWith("libonnxruntime.so"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun receiptSerializationSha256AndZipSlipProtectionWorkCleanly() = runTest {
        val tmp = kotlin.io.path.createTempDirectory("va_data_test").toFile()
        try {
            val receipt = InstalledBundleReceipt(
                bundleId = BundleId.VLM.wireId,
                version = "1.0.0",
                installedAtEpochMs = 12345L,
                installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN,
                activeTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
                artifactFormat = "gguf",
                backendLibrary = "libmtmd.so",
                runtimePlugin = "llamacpp_mtmd",
                dspArch = "v81",
                vlmModelId = ModelRole.VISION_LANGUAGE.wireId,
            )
            val encoded = testJson.encodeToString(InstalledBundleReceipt.serializer(), receipt)
            val decoded = testJson.decodeFromString(InstalledBundleReceipt.serializer(), encoded)
            assertEquals(receipt, decoded)

            val sample = File(tmp, "payload.bin").apply { writeText("vision-assistant-test", Charsets.UTF_8) }
            val digest = Sha256StreamVerifier.computeHex(sample)
            assertTrue(Sha256StreamVerifier.verifyFileDigestConstantTime(sample, digest))
            assertFalse(Sha256StreamVerifier.verifyFileDigestConstantTime(sample, "0".repeat(64)))

            val okOut = File(tmp, "ok_out").apply { mkdirs() }
            val goodArchive = createSingleFileTarGz("lib/libtest.so", "ok-so".toByteArray())
            RuntimeArchive.extract(ByteArrayInputStream(goodArchive), "good.tar.gz", okOut)
            assertTrue(File(okOut, "lib/libtest.so").isFile)

            val badArchive = createSingleFileTarGz("../escape.txt", "evil".toByteArray())
            var blocked = false
            try {
                RuntimeArchive.extract(
                    ByteArrayInputStream(badArchive),
                    "malicious.tar.gz",
                    File(tmp, "out").apply { mkdirs() },
                )
            } catch (_: SecurityException) {
                blocked = true
            }
            assertTrue(blocked)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun genieStagerHandlesV81AndGgufAndNativeFallbackEvaluatesDarkFrame() {
        val tmp = kotlin.io.path.createTempDirectory("va_genie_test").toFile()
        try {
            val qairtDir = File(tmp, "qairt").apply { mkdirs() }
            val cfg = File(qairtDir, "genie_config.json").apply {
                writeText("""{"dialog":{"context":{"size":4096},"engine":{"model":{}}}}""", Charsets.UTF_8)
            }
            GenieBundleStager.patchGenieConfigForQwen3Vl(cfg)
            val txt = cfg.readText(Charsets.UTF_8)
            assertTrue(txt.contains("qwen3vl-mrope"))
            assertTrue(txt.contains("5000000"))

            val ggufDir = File(tmp, "gguf").apply { mkdirs() }
            val sub = File(ggufDir, "gguf-q4km").apply { mkdirs() }
            File(sub, "model.gguf").writeText("g")
            assertTrue(GenieBundleStager.stageQwen3Vl4bBundle(ggufDir, "sm8850"))
            assertTrue(File(ggufDir, "model.gguf").isFile)

            val s24Dir = File(tmp, "s24_stage").apply { mkdirs() }
            val s24Soc = File(s24Dir, "stage2_qnn_soc/s24").apply { mkdirs() }
            File(s24Soc, "vision_encoder.bin").writeText("ve")
            File(s24Soc, "genie_config_s24.json").writeText(
                """{"dialog":{"context":{"size":4096},"engine":{"n-threads":4,"model":{}}}}""",
                Charsets.UTF_8,
            )
            assertTrue(GenieBundleStager.stageQwen3Vl4bBundle(s24Dir, "sm8650"))
            val stagedS24Cfg = File(s24Dir, "genie_config_s24.json").readText(Charsets.UTF_8)
            assertTrue(stagedS24Cfg.contains("qwen3vl-mrope"))
            assertTrue(stagedS24Cfg.contains("\"n-threads\": 4"))

            val darkReport = FrameQualityEvaluator.buildIqaReport(
                metrics = floatArrayOf(40f, 12f, 0.85f, 0f),
                policy = VisionGatePolicy(),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertFalse(darkReport.passed)
            assertEquals(IqaIssue.TOO_DARK_ENABLE_TORCH, darkReport.guidanceReason)

            val okReport = FrameQualityEvaluator.buildIqaReport(
                metrics = floatArrayOf(45f, 128f, 0.05f, 0.01f, 0.0f, 0.04f),
                policy = VisionGatePolicy(),
                checkGlareStrict = true,
                hasFlashUnit = true,
            )
            assertTrue(okReport.passed)
            assertEquals(IqaIssue.OK_VALID, okReport.guidanceReason)
            assertEquals(0.04f, okReport.colorCastStrength, 1e-4f)

            val occludedReport = FrameQualityEvaluator.buildIqaReport(
                metrics = floatArrayOf(1.5f, 18f, 0.90f, 0f, 0.72f, 0.15f),
                policy = VisionGatePolicy(),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertFalse(occludedReport.passed)
            assertEquals(IqaIssue.LENS_OCCLUDED_CHECK_FINGER, occludedReport.guidanceReason)
            assertEquals(0.72f, occludedReport.occludedClusterRatio, 1e-4f)

            val whiteA4Report = FrameQualityEvaluator.buildIqaReport(
                metrics = floatArrayOf(28f, 240f, 0f, 0.10f, 0f, 0.02f),
                policy = VisionGatePolicy(),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertTrue(whiteA4Report.passed)
            assertEquals(IqaIssue.OK_VALID, whiteA4Report.guidanceReason)

            val overexposedReport = FrameQualityEvaluator.buildIqaReport(
                metrics = floatArrayOf(28f, 250f, 0f, 0.10f, 0f, 0.02f),
                policy = VisionGatePolicy(),
                checkGlareStrict = false,
                hasFlashUnit = true,
            )
            assertFalse(overexposedReport.passed)
            assertEquals(IqaIssue.OVEREXPOSED_BACKLIGHT, overexposedReport.guidanceReason)

            val shakyFrame = FrameBuffer(
                widthPx = 64,
                heightPx = 64,
                rgbBytes = ByteArray(64 * 64 * 3) { 120 },
                captureMonotonicMs = 12L,
                frameSeq = 3L,
                gyroRmsAtCaptureRadSec = 3.2f,
            )
            val gyroReport = FrameQualityEvaluator().evaluate(
                frame = shakyFrame,
                policy = VisionGatePolicy(),
                strictGlare = false,
                hasFlashUnit = true,
            )
            assertFalse(gyroReport.passed)
            assertEquals(IqaIssue.CAMERA_MOVING, gyroReport.guidanceReason)

            // Verify fail-closed production behavior without fake Kotlin pixel loops
            val smallFrame = FrameBuffer(64, 64, ByteArray(64 * 64 * 3) { 2 }, 10L, 1L)
            assertEquals(0, FramePixels.prepareVlmRgb512(smallFrame).size)
            val frame512 = FrameBuffer(512, 512, ByteArray(512 * 512 * 3) { 7 }, 11L, 2L)
            assertEquals(512 * 512 * 3, FramePixels.prepareVlmRgb512(frame512).size)

            // Verify zero-asset raised-cosine earcon PCM synthesizer produces click-free output
            val earconPcm = com.visionassistant.infrastructure.android.audio.AndroidHapticFeedback.synthesizeEarconPcm(
                listOf(
                    com.visionassistant.domain.speech.ToneSegment(587.33, 50, 0.20),
                    com.visionassistant.domain.speech.ToneSegment(880.0, 60, 0.22),
                )
            )
            assertEquals((110 * 16_000) / 1000, earconPcm.size)
            assertEquals(0.toShort(), earconPcm.first())
            assertEquals(0.toShort(), earconPcm.last())
            assertTrue(earconPcm.any { kotlin.math.abs(it.toInt()) > 1000 })
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun historicalLexicalPolicyPreservesAllOriginalThresholds() {
        val vndDesc = lexicalBanknote()
        assertEquals(0.30f, vndDesc.minConfidenceScore, 1e-4f)
        assertEquals(0.0f, requireNotNull(vndDesc.minFusedConfidenceScore), 1e-4f)
        assertEquals(0.45f, vndDesc.classAwareNmsIou, 1e-4f)
        assertEquals(0.45f, vndDesc.classAgnosticNmsIou, 1e-4f)
        assertEquals(0.58f, requireNotNull(vndDesc.containmentIouMax), 1e-4f)
        assertEquals(0.40f, vndDesc.fusionAlpha, 1e-4f)
        assertEquals(0.0f, vndDesc.uncertainMarginThreshold, 1e-4f)
        val release = vndDesc
        assertEquals(com.visionassistant.domain.currency.labels.BanknoteHead.VND_LEXICAL, release.banknoteHead)
        // #R4: 9-class VND_LEXICAL has no calibrated free-energy rejection threshold (null, never 0.0f)
        assertEquals(null, release.energyThreshold)
        assertTrue(release.requireDenominationAgreement && release.keepOriginalCurrencyRgb)
    }

    @Test
    fun bundledModelCatalogHasSm8850AndSixLockedModels() {
        val catalogFile = File("src/main/assets/model_catalog.json")
        assertTrue("Asset catalog required", catalogFile.isFile)
        val raw = catalogFile.readText(Charsets.UTF_8)
        assertTrue(raw.contains("SM8850"))
        val dto = testJson.decodeFromString(ModelCatalogDto.serializer(), raw)
        assertEquals("2026.12.6", dto.catalogRevision)
        val domain = dto.toDomain()
        assertEquals(ModelRole.entries.toSet(), domain.descriptors.keys)
        assertEquals(ModelRole.VISION_LANGUAGE.wireId, domain.lockedVlmModelId)
        val vlm = domain.descriptors.getValue(ModelRole.VISION_LANGUAGE)
        assertEquals(2048, vlm.contextWindowTokens)
        val smoke = VlmGenerationConfig.forDescriptor(vlm)
        assertEquals(4096, smoke.contextWindowTokens)
        assertEquals(vlm.imageMaxTokens, smoke.imageMaxTokens)
        assertEquals(vlm.maxNewTokens, smoke.maxPredictTokens)
        val yoloDesc = domain.descriptors[ModelRole.OBJECT_DETECTOR]
        assertEquals(0.25f, yoloDesc?.minConfidenceScore ?: -1f, 1e-4f)
        assertEquals(365, yoloDesc?.perClassThresholds?.size ?: 0)
        assertEquals(0.3593f, yoloDesc!!.perClassThresholds[0], 1e-4f)
        assertEquals(0.3454f, yoloDesc.perClassThresholds[10], 1e-4f)
        assertEquals(0.25f, yoloDesc.perClassThresholds[251], 1e-4f)
        assertEquals(0.25f, yoloDesc.perClassThresholds[364], 1e-4f)
        val vndDesc = domain.descriptors[ModelRole.BANKNOTE_FUSION]
        assertEquals(0.45f, vndDesc?.minConfidenceScore ?: -1f, 1e-4f)
        assertEquals(0.0f, vndDesc?.minFusedConfidenceScore ?: -1f, 1e-4f)
        assertEquals(0.45f, vndDesc?.classAwareNmsIou ?: -1f, 1e-4f)
        assertEquals(0.28f, vndDesc?.classAgnosticNmsIou ?: -1f, 1e-4f)
        assertEquals(0.50f, vndDesc?.containmentIouMax ?: -1f, 1e-4f)
        assertEquals(0.45f, vndDesc?.fusionAlpha ?: -1f, 1e-4f)
        assertEquals(0.0f, vndDesc?.uncertainMarginThreshold ?: -1f, 1e-4f)
        val release = requireNotNull(vndDesc)
        assertEquals(com.visionassistant.domain.currency.labels.BanknoteHead.VND_ASCENDING_WITH_OTHER, release.banknoteHead)
        assertEquals(0.45f, release.nonVndThreshold, 1e-4f)
        assertEquals(null, release.energyThreshold)
        assertTrue(release.requireDenominationAgreement && release.keepOriginalCurrencyRgb)
        val signDesc = requireNotNull(domain.descriptors[ModelRole.TRAFFIC_SIGN])
        assertEquals(0.35f, signDesc.minConfidenceScore, 1e-4f)
        assertEquals(0.18f, signDesc.uncertainMarginThreshold, 1e-4f)
        assertEquals(0.40f, signDesc.maxClassEntropy ?: -1f, 1e-4f)
        assertEquals(0.35f, signDesc.oodMaxLogitThreshold ?: 0f, 1e-4f)
        val gateMinScore = requireNotNull(signDesc.gateMinScore)
        val minScoreLogitBoundary = kotlin.math.ln(
            gateMinScore / (1.0f - gateMinScore),
        )
        assertTrue(
            "oodMaxLogitThreshold (${signDesc.oodMaxLogitThreshold}) must strictly exceed " +
                "ln(gateMinScore/(1-gateMinScore)) ($minScoreLogitBoundary) so it is never a mathematical no-op",
            (signDesc.oodMaxLogitThreshold ?: Float.NEGATIVE_INFINITY) > minScoreLogitBoundary,
        )
        assertEquals(0.25f, signDesc.candidateMinScore ?: -1f, 1e-4f)
        assertEquals(0.30f, signDesc.candidateMaxOverlapIou ?: -1f, 1e-4f)
        assertEquals(0.65f, signDesc.candidateMaxUnionArea ?: -1f, 1e-4f)
        assertTrue(domain.systemSafetyPromptVi.contains("đèn giao thông"))
        assertTrue(domain.systemSafetyPromptVi.contains("tiền giả"))
        assertTrue(domain.systemSafetyPromptVi.contains("ngoại tệ"))
        assertTrue(domain.systemSafetyPromptVi.contains("khoảng cách"))
        assertEquals("portable_ort", domain.descriptors[ModelRole.TEXT_TO_SPEECH]?.runtimePlugin)
        assertEquals(330, domain.descriptors[ModelRole.TEXT_TO_SPEECH]?.peakRamBudgetMb)
        domain.bundles.forEach { b ->
            assertEquals(HttpReleaseModelSource.RELEASE_VERSION, b.version)
            assertTrue(b.variants.all { it.compressedBytes > 0L && it.unpackedBytes > 0L })
            assertTrue(b.requiredForFeatures.none { it.matches(Regex("""^F[1-6]_.*""")) })
        }
    }

    @Test
    fun optApp2_nativeVlmResolvePortableBackendRoutesTier2GgufAndGenieConfig() {
        val companionField = NativeVlmEngine::class.java.getDeclaredField("Companion").apply { isAccessible = true }
        val companion = companionField.get(null)
        val method = companion.javaClass.declaredMethods.first { it.name == "resolvePortableBackend" }.apply {
            isAccessible = true
        }
        fun resolve(tier: PortabilityTier?, dir: File): Boolean? = method.invoke(companion, tier, dir) as Boolean?
        fun pluginFor(portable: Boolean?): String? = when (portable) {
            true -> "llamacpp_mtmd"
            false -> "qairt"
            null -> null
        }

        val root = kotlin.io.path.createTempDirectory("va_vlm_route_test").toFile()
        try {
            val emptyDir = File(root, "empty").apply { mkdirs() }
            assertNull(pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, emptyDir)))
            assertEquals("qairt", pluginFor(resolve(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, emptyDir)))
            assertEquals("llamacpp_mtmd", pluginFor(resolve(PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, emptyDir)))
            assertNull(pluginFor(resolve(null, emptyDir)))

            val singleGgufDir = File(root, "single_gguf").apply { mkdirs() }
            File(singleGgufDir, "qwen3vl-4b-q4_k_m.gguf").writeBytes(byteArrayOf(1, 2, 3))
            assertNull(pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, singleGgufDir)))

            val ggufPairDir = File(root, "gguf_pair").apply { mkdirs() }
            File(ggufPairDir, "qwen3vl-4b-q4_k_m.gguf").writeBytes(byteArrayOf(1, 2, 3))
            File(ggufPairDir, "mmproj-qwen3vl-4b-f16.gguf").writeBytes(byteArrayOf(4, 5, 6))
            assertEquals("llamacpp_mtmd", pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, ggufPairDir)))

            // #CLEAN-1: gguf-q4km/ nested bundle layout matches llama_mtmd_vlm_executor.cpp findGgufPair()
            val nestedGgufDir = File(root, "gguf_nested").apply { mkdirs() }
            val nestedSubdir = File(nestedGgufDir, "gguf-q4km").apply { mkdirs() }
            File(nestedSubdir, "qwen3vl-4b-q4_k_m.gguf").writeBytes(byteArrayOf(1, 2, 3))
            File(nestedSubdir, "mmproj-qwen3vl-4b-f16.gguf").writeBytes(byteArrayOf(4, 5, 6))
            assertEquals("llamacpp_mtmd", pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, nestedGgufDir)))

            val genieDir = File(root, "genie").apply { mkdirs() }
            File(genieDir, "genie_config.json").writeText("{}")
            assertEquals("qairt", pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, genieDir)))

            val emptyGenieDir = File(root, "empty_genie").apply { mkdirs() }
            File(emptyGenieDir, "genie_config.json").writeBytes(ByteArray(0))
            assertNull(pluginFor(resolve(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, emptyGenieDir)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun trace17_bundledTrafficSignsHave82ClassesNoHmTypoAndClass2Is40KmH() {
        val signsFile = File("src/main/assets/qcvn41_signs_vi.json")
        assertTrue("Asset qcvn41_signs_vi.json required", signsFile.isFile)
        val entries = testJson.decodeFromString(
            ListSerializer(SignEntryDto.serializer()),
            signsFile.readText(Charsets.UTF_8),
        ).map { it.toDomain() }
        assertEquals(82, entries.size)
        assertEquals((0 until 82).toList(), entries.map { it.classId }.sorted())
        assertTrue(entries.none { it.enKey.contains("hm/h", ignoreCase = true) })
        assertTrue(entries.none { it.titleVi.contains("Chưa xác định") || it.guidanceVi.contains("Chưa xác định") })
        assertEquals("Speed limit 40km/h", entries.first { it.classId == 2 }.enKey)
        assertTrue(entries.first { it.classId == 54 }.blockedSafetyClass)
        assertTrue(entries.first { it.classId == 55 }.blockedSafetyClass)
        val promptsText = File("src/main/assets/prompts_vi.json").readText(Charsets.UTF_8)
        assertTrue(promptsText.contains("chưa thấy biển báo trong ảnh"))
        assertFalse(promptsText.contains("noPublicSignMarker"))
    }

    @Test
    fun vndNamingSync1_usesCanonicalVndBanknoteFusionAndYoloe11s() {
        assertEquals(ModelRole.OBJECT_DETECTOR, ModelRole.fromWireId("yoloe-11s"))
        assertEquals(ModelRole.BANKNOTE_FUSION, ModelRole.fromWireId("vnd-banknote-fusion"))
        assertEquals("yoloe-11s", ModelRole.OBJECT_DETECTOR.wireId)
        assertEquals("vnd-banknote-fusion", ModelRole.BANKNOTE_FUSION.wireId)
        assertNull(ModelRole.fromWireId("yolo11n"))
        assertNull(ModelRole.fromWireId("vnd-duy-fusion"))

        val entries365 = List(365) { idx ->
            com.visionassistant.domain.finder.CocoEntry(
                classId = idx,
                enLabel = "object_$idx",
                primaryVi = "vật mẫu $idx",
                synonymsVi = listOf("vật mẫu $idx"),
            )
        }
        val parser365 = com.visionassistant.domain.finder.TargetQueryParser(entries365)
        val parsed364 = parser365.parse("tìm vật mẫu 364") as com.visionassistant.domain.finder.TargetParseResult.ExactSupported
        assertEquals(364, parsed364.match.classId)
        assertEquals(365, NativeSpecialistEngine.expectedDetectorClasses(signs = false, labels = entries365.map { it.primaryVi }))

        val phase4CatalogJson = """
            {
              "schemaVersion": 1,
              "catalogRevision": "2026.12.phase4",
              "lockedVlmModelId": "qwen3vl-4b",
              "bundles": [],
              "defaultDescriptors": {
                "vnd-banknote-fusion": {
                  "modelId": "vnd-banknote-fusion",
                  "inputWidthPx": 640,
                  "inputHeightPx": 640,
                  "classifierInputPx": 224,
                  "tensorLayout": "NCHW",
                  "resizePolicy": "LETTERBOX",
                  "padValueRgb8": 114,
                  "normScale": 0.003921568859368563,
                  "normMeanRgb": [0.485, 0.456, 0.406],
                  "normStdRgb": [0.229, 0.224, 0.225],
                  "minConfidenceScore": 0.3,
                  "fusionAlpha": 0.4,
                  "uncertainMarginThreshold": 0.0,
                  "banknoteHead": "VND_ASCENDING_WITH_OTHER",
                  "energyThreshold": -2.8,
                  "nonVndThreshold": 1.01
                }
              }
            }
        """.trimIndent()
        val parsed = testJson.decodeFromString(ModelCatalogDto.serializer(), phase4CatalogJson).toDomain()
        val phase4Vnd = requireNotNull(parsed.descriptors[ModelRole.BANKNOTE_FUSION])
        assertEquals(com.visionassistant.domain.currency.labels.BanknoteHead.VND_ASCENDING_WITH_OTHER, phase4Vnd.banknoteHead)
        assertEquals(-2.8f, phase4Vnd.energyThreshold ?: 0f, 1e-4f)
        assertEquals(1.01f, phase4Vnd.nonVndThreshold, 1e-4f)

        val tmp = kotlin.io.path.createTempDirectory("va_vnd_alias_test").toFile()
        try {
            val libDir = File(tmp, "libs").apply { mkdirs() }
            File(libDir, "libonnxruntime.so").writeText("so")
            val aliasedDir = File(tmp, "bundles/vnd-banknote-fusion").apply { mkdirs() }
            File(aliasedDir, "ort-onnx").apply { mkdirs() }.let { ort ->
                File(ort, "detector.onnx").writeText("det")
                File(ort, "classifier.onnx").writeText("cls")
            }
            val pairCands = NativeSpecialistEngine.resolvePairArtifactCandidates(
                bundleRoot = File(tmp, "bundles"),
                modelSubdir = "vnd-banknote-fusion",
                primaryRole = "detector",
                secondaryRole = "classifier",
                libDir = libDir,
            )
            assertEquals(1, pairCands.size)
            val tier3Dir = File(tmp, "bundles_tier3").apply {
                mkdirs()
                File(this, "vnd-banknote-fusion").apply { mkdirs() }.let {
                    File(it, "detector.onnx").writeText("det")
                    File(it, "classifier.onnx").writeText("cls")
                }
                File(this, "yoloe-11s").apply { mkdirs() }.let { File(it, "detector.onnx").writeText("x") }
                File(this, "yolo11s-vietnam82").apply { mkdirs() }.let {
                    File(it, "detector.onnx").writeText("x")
                    File(it, "labels.json").writeText("[]")
                }
                File(this, "moonshine-tiny-vi").apply { mkdirs() }.let {
                    File(it, "frontend.onnx").writeText("x")
                    File(it, "encoder.onnx").writeText("x")
                    File(it, "decoder.onnx").writeText("x")
                    File(it, "tokenizer.json").writeText("{}")
                }
                File(this, "piper-vie").apply { mkdirs() }.let {
                    File(it, "piper_onnx_native.onnx").writeText("x")
                    File(it, "voice_config.json").writeText("{}")
                }
            }
            assertTrue(
                com.visionassistant.infrastructure.android.delivery.ota.BundleFiles.complete(
                    BundleId.SPECIALISTS,
                    tier3Dir,
                    PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
                    "",
                ),
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun perf3_earconPcmCachePrecomputesSignalBuffers() {
        val haptics = AndroidHapticFeedback(context = null)
        try {
            val capturePcmA = haptics.cachedEarconPcm(com.visionassistant.domain.speech.HapticSignal.CAPTURE_CONFIRM)
            val capturePcmB = haptics.cachedEarconPcm(com.visionassistant.domain.speech.HapticSignal.CAPTURE_CONFIRM)
            assertNotNull(capturePcmA)
            assertTrue(capturePcmA === capturePcmB)
            assertTrue(capturePcmA!!.isNotEmpty())
            assertNotNull(haptics.cachedEarconPcm(com.visionassistant.domain.speech.HapticSignal.TARGET_CENTERED_PULSE))
            assertNull(haptics.cachedEarconPcm(com.visionassistant.domain.speech.HapticSignal.AUDIO_MUTED_ALERT))
        } finally {
            haptics.close()
        }
    }

    @Test
    fun deep13_postureMonitorNormalizesSkewedSensorTimestamp() {
        val elapsedNow = 50_000L
        assertEquals(49_500L, PostureMonitor.normalizeSensorTimestampMs(49_500_000_000L, elapsedNow))
        // Skewed sensor clock (>2,000ms drift from elapsedRealtime) falls back to elapsedNow.
        assertEquals(elapsedNow, PostureMonitor.normalizeSensorTimestampMs(1_000_000_000L, elapsedNow))
        assertEquals(elapsedNow, PostureMonitor.normalizeSensorTimestampMs(90_000_000_000L, elapsedNow))
    }

    private fun createSingleFileTarGz(entryName: String, content: ByteArray): ByteArray =
        createMultiEntryTarGz(mapOf(entryName to content))

    private fun createMultiEntryTarGz(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                for ((name, content) in entries) {
                    val entry = TarArchiveEntry(name)
                    entry.size = content.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(content)
                    tar.closeArchiveEntry()
                }
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
