package com.visionassistant.infrastructure.android.delivery.ota

import com.sun.net.httpserver.HttpServer
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.sha256Hex
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BundleStagingTest {
    @Test
    fun bundleTransferRunsIndependentFilesInParallelEvenWhenTarGzIsPresent() = runTest {
        val policy = DownloadTransferPolicy(maxConcurrentFiles = 3)
        val tasks = listOf(
            StagedDownloadTask("rt.tar.gz", "", 100L, "a".repeat(64), isTarGz = true),
            StagedDownloadTask("f1.bin", "f1.bin", 300L, "b".repeat(64)),
            StagedDownloadTask("f2.bin", "f2.bin", 200L, "c".repeat(64)),
            StagedDownloadTask("f3.bin", "f3.bin", 150L, "d".repeat(64)),
        )
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)

        val total = BundleTransfer.run(tasks, { _, _ -> }, policy = policy) { _, _ ->
            val cur = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, cur) }
            kotlinx.coroutines.delay(20)
            active.decrementAndGet()
        }

        assertEquals(750L, total)
        assertEquals(3, maxActive.get())
    }

    @Test
    fun bundleFilesSealSkipsRehashingPreVerifiedFilesWhileHashingExtractedAndCatchingTamper() = runTest {
        val tmp = createTempDirectory("va_single_pass_seal_").toFile()
        try {
            val id = BundleId.VLM
            val stage = File(tmp, "stage").apply { mkdirs() }
            val gguf = File(stage, "Qwen3VL-4B-Instruct-Q4_K_M.gguf").apply { writeText("gguf-body") }
            val mmproj = File(stage, "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf").apply { writeText("mmproj-body") }
            val expectedGgufDigest = "1".repeat(64)
            val realMmprojDigest = sha256Hex("mmproj-body".toByteArray())

            val expectedMembers = mapOf(
                gguf.name to InstalledFile(gguf.length(), expectedGgufDigest),
                mmproj.name to InstalledFile(mmproj.length(), realMmprojDigest),
            )
            val files = BundleFiles(tmp) { bundleId, receipt ->
                bundleId == id && receipt.members == expectedMembers
            }
            val meta = InstalledBundleReceipt(
                bundleId = id.wireId,
                version = HttpReleaseModelSource.RELEASE_VERSION,
                installedAtEpochMs = 1L,
                installedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
            )

            // Provide pre-verified digest ONLY for gguf (distinct sentinel hex proves seal() used
            // preVerified without re-reading gguf from disk), while mmproj is NOT in preVerified
            // so seal() MUST hash mmproj on disk (simulating a tar.gz-extracted or fallback member).
            val preVerified = mapOf(gguf.name to InstalledFile(gguf.length(), expectedGgufDigest))
            assertTrue(files.seal(stage, id, meta, preVerified))

            // Changing gguf file length causes size check to fail -> falls back to disk hash -> seal fails.
            gguf.writeText("gguf-body-tampered-size")
            assertFalse(files.seal(stage, id, meta, preVerified))

            // Restore exact size with real digest, seal, publish, and verify validate() catches same-size bit-flip.
            gguf.writeText("gguf-body")
            val realMembers = mapOf(
                gguf.name to InstalledFile(gguf.length(), sha256Hex("gguf-body".toByteArray())),
                mmproj.name to InstalledFile(mmproj.length(), realMmprojDigest),
            )
            val realFiles = BundleFiles(tmp) { bundleId, receipt ->
                bundleId == id && receipt.members == realMembers
            }
            val realPreVerified = mapOf(gguf.name to realMembers.getValue(gguf.name))
            assertTrue(realFiles.seal(stage, id, meta, realPreVerified))
            assertTrue(realFiles.publish(id, stage))
            assertNotNull(realFiles.validate(id))

            // Same-size tamper on disk MUST still be caught by validate()/recover() on restart!
            File(File(tmp, id.wireId), gguf.name).writeText("Xguf-body")
            assertNull(realFiles.validate(id))
            assertNull(realFiles.recover(id))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun downloadAndStageBundleWithTarGzAndRegularFilesTracksPreVerifiedDigestsCorrectly() = runTest {
        val tmp = createTempDirectory("va_stage_tar_and_regular_").toFile()
        val archiveBytes = createTarGz("espeak-ng-data/phondata", "phoneme".toByteArray())
        val archiveSha = sha256Hex(archiveBytes)
        val ggufBytes = ByteArray(128 * 1024) { it.toByte() }
        val ggufSha = sha256Hex(ggufBytes)
        val mmprojBytes = ByteArray(64 * 1024) { (it + 5).toByte() }
        val mmprojSha = sha256Hex(mmprojBytes)

        val catalogJson = """
            {
              "schemaVersion": 1,
              "version": "${HttpReleaseModelSource.RELEASE_VERSION}",
              "runtimePackages": {
                "espeak-ng-data": {
                  "path": "runtime/espeak-ng-data.tar.gz",
                  "format": "tar.gz",
                  "size_bytes": ${archiveBytes.size},
                  "sha256": "$archiveSha"
                }
              },
              "bundles": {
                "qwen3vl-4b": {
                  "id": "qwen3vl-4b",
                  "bundleVersion": "v1.0.0",
                  "tiers": {
                    "tier3_gguf": {
                      "files": [
                        {"path": "bundles/qwen3vl-4b/v1.0.0/Qwen3VL-4B-Instruct-Q4_K_M.gguf", "size_bytes": ${ggufBytes.size}, "sha256": "$ggufSha"},
                        {"path": "bundles/qwen3vl-4b/v1.0.0/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "size_bytes": ${mmprojBytes.size}, "sha256": "$mmprojSha"}
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val catalogSha = sha256Hex(catalogJson.toByteArray())
        val channelJson = """
            {
              "schemaVersion": 1,
              "channel": "stable",
              "status": "active",
              "activeVersion": "${HttpReleaseModelSource.RELEASE_VERSION}",
              "activeCatalog": "manifests/catalog.json",
              "catalogSha256": "$catalogSha"
            }
        """.trimIndent()

        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { ex ->
            val path = ex.requestURI.path.trimStart('/')
            val body = when (path) {
                "channels/stable.json" -> channelJson.toByteArray()
                "manifests/catalog.json" -> catalogJson.toByteArray()
                "runtime/espeak-ng-data.tar.gz" -> archiveBytes
                "bundles/qwen3vl-4b/v1.0.0/Qwen3VL-4B-Instruct-Q4_K_M.gguf" -> ggufBytes
                "bundles/qwen3vl-4b/v1.0.0/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf" -> mmprojBytes
                else -> null
            }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            ex.close()
        }
        server.start()

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val policy = DownloadTransferPolicy(minParallelFileBytes = 100_000L, chunkCount = 4, bufferBytes = 16 * 1024)
            val source = localModelSource(releaseBaseUrl = baseUrl, policy = policy)
            val profile = com.visionassistant.domain.task.model.DeviceProfile(
                manufacturer = "Test",
                deviceModel = "Mock",
                socModel = "GENERIC",
                socFamilyKey = "generic",
                htpArch = "NONE",
                totalRamMb = 8192,
                availableRamMb = 4096,
                freeDiskMb = 20_000L,
                supportsOpenCl = false,
                supportsHexagonCdsprpc = false,
                recommendedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
            )

            val vlmStage = File(tmp, "vlm_stage").apply { mkdirs() }
            val dlDir = File(tmp, "dl").apply { mkdirs() }
            val vlmRes = source.downloadAndStageBundle(
                BundleId.VLM,
                profile,
                vlmStage.absolutePath,
                dlDir.absolutePath,
            ) { _, _ -> }
            assertTrue(vlmRes is com.visionassistant.infrastructure.android.delivery.ota.RemoteDeliveryStatus.Success)
            val vlmPreVerified = source.takeVerifiedFiles(vlmStage.absolutePath)
            assertEquals(2, vlmPreVerified.size)
            assertEquals(ggufSha, vlmPreVerified.getValue("Qwen3VL-4B-Instruct-Q4_K_M.gguf").sha256)
            assertEquals(mmprojSha, vlmPreVerified.getValue("mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf").sha256)
            assertTrue(source.takeVerifiedFiles(vlmStage.absolutePath).isEmpty())

            val rtStage = File(tmp, "rt_stage").apply { mkdirs() }
            val rtRes = source.downloadAndStageBundle(
                BundleId.RUNTIME,
                profile,
                rtStage.absolutePath,
                dlDir.absolutePath,
            ) { _, _ -> }
            assertTrue(rtRes is com.visionassistant.infrastructure.android.delivery.ota.RemoteDeliveryStatus.Success)
            // TarGz extracted members are intentionally absent from preVerified so seal() hashes them on disk.
            assertTrue(source.takeVerifiedFiles(rtStage.absolutePath).isEmpty())
            assertTrue(File(rtStage, "espeak-ng-data/phondata").isFile)
        } finally {
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun installationProgressTracksMbBoundsWithoutExceedingTotal() {
        val progress = InstallationProgress(
            weights = mapOf(
                BundleId.RUNTIME to 10L * 1024 * 1024,
                BundleId.SPECIALISTS to 30L * 1024 * 1024,
                BundleId.VLM to 60L * 1024 * 1024,
            ),
            pending = setOf(BundleId.SPECIALISTS, BundleId.VLM),
        )
        assertEquals(100L, progress.totalMb)
        assertEquals(10L, progress.downloadedMb)
        assertEquals(10, progress.percent)
        progress.record(BundleId.SPECIALISTS, 20L * 1024 * 1024)
        assertEquals(30L, progress.downloadedMb)
        assertEquals(30, progress.percent)
    }
}
