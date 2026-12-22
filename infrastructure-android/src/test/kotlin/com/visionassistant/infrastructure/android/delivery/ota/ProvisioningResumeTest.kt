package com.visionassistant.infrastructure.android.delivery.ota

import com.sun.net.httpserver.HttpServer
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.sha256Hex
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisioningResumeTest {
    @Test
    fun provisionerWatchdogExitsPromptlyOnStalledNetworkDropAndPreservesChunksForResume() = runBlocking {
        val tmp = createTempDirectory("va_provision_watchdog_").toFile()
        val shardBytes = ByteArray(512_000) { (it * 7 + 1).toByte() }
        val shardSha = sha256Hex(shardBytes)
        val espeakPayload = "phon".toByteArray()
        val espeakSha = sha256Hex(espeakPayload)
        val runtimeTar = createMultiEntryTarGz(
            mapOf(
                "espeak-ng-data/phondata" to espeakPayload,
                "espeak-ng-data/phontab" to espeakPayload,
                "espeak-ng-data/phonindex" to espeakPayload,
                "espeak-ng-data/vi_dict" to espeakPayload,
            )
        )
        val runtimeSha = sha256Hex(runtimeTar)
        val tinySha = sha256Hex("ok".toByteArray())
        val runtimeMembersJson = """
            {
              "$runtimeSha": {
                "espeak-ng-data/phondata": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/phontab": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/phonindex": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/vi_dict": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"}
              }
            }
        """.trimIndent()
        val catalogJson = """
            {
              "schemaVersion": 1,
              "version": "${HttpReleaseModelSource.RELEASE_VERSION}",
              "runtimePackages": {
                "espeak-ng-data": {
                  "path": "runtime/espeak-ng-data.tar.gz",
                  "format": "tar.gz",
                  "size_bytes": ${runtimeTar.size},
                  "sha256": "$runtimeSha"
                }
              },
              "bundles": {
                "yoloe-11s": {"id":"yoloe-11s","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/yoloe-11s/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"}]}}},
                "yolo11s-vietnam82": {"id":"yolo11s-vietnam82","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/yolo11s-vietnam82/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/yolo11s-vietnam82/v1/portable-ort/labels.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "vnd-banknote-fusion": {"id":"vnd-banknote-fusion","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/vnd-banknote-fusion/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/vnd-banknote-fusion/v1/portable-ort/classifier.onnx","size_bytes":2,"sha256":"$tinySha"}]}}},
                "moonshine-tiny-vi": {"id":"moonshine-tiny-vi","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/moonshine-tiny-vi/v1/portable-ort/frontend.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/encoder.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/decoder.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/tokenizer.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "piper-vie": {"id":"piper-vie","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/piper-vie/v1/portable-ort/piper_onnx_native.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/piper-vie/v1/portable-ort/voice_config.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "qwen3vl-4b": {
                  "id": "qwen3vl-4b",
                  "bundleVersion": "v1",
                  "tiers": {
                    "tier3_gguf": {
                      "files": [
                        {"path": "bundles/qwen3vl-4b/v1/Qwen3VL-4B-Instruct-Q4_K_M.gguf", "size_bytes": ${shardBytes.size}, "sha256": "$shardSha"},
                        {"path": "bundles/qwen3vl-4b/v1/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "size_bytes": 2, "sha256": "$tinySha"}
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

        val stallStarted = CountDownLatch(1)
        val releaseStalledSocket = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { ex ->
            val path = ex.requestURI.path.trimStart('/')
            if (path == "bundles/qwen3vl-4b/v1/Qwen3VL-4B-Instruct-Q4_K_M.gguf") {
                val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr)
                if (match == null) {
                    ex.sendResponseHeaders(200, shardBytes.size.toLong())
                    ex.responseBody.use { it.write(shardBytes) }
                } else {
                    val start = match.groupValues[1].toInt()
                    val end = match.groupValues[2].toInt()
                    val slice = shardBytes.copyOfRange(start, end + 1)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${shardBytes.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    // Stall chunk 0 mid-stream after writing 16 KB so socket blocks silently.
                    if (start == 0) {
                        ex.responseBody.write(slice, 0, 16 * 1024)
                        ex.responseBody.flush()
                        stallStarted.countDown()
                        releaseStalledSocket.await(10, TimeUnit.SECONDS)
                        ex.close()
                        return@createContext
                    }
                    ex.responseBody.use { it.write(slice) }
                }
                ex.close()
                return@createContext
            }

            val body = when (path) {
                "channels/stable.json" -> channelJson.toByteArray()
                "manifests/catalog.json" -> catalogJson.toByteArray()
                "runtime/espeak-ng-data.tar.gz" -> runtimeTar
                "bundles/qwen3vl-4b/v1/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf" -> "ok".toByteArray()
                else -> "ok".toByteArray()
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()

        try {
            val testContext = object : android.content.ContextWrapper(null) {
                override fun getApplicationContext() = this
                override fun getNoBackupFilesDir(): File = tmp
                override fun getSystemService(name: String): Any? = null
            }
            val policy = DownloadTransferPolicy(
                chunkCount = 4,
                minParallelFileBytes = 256_000L,
                bufferBytes = 16 * 1024,
                readTimeoutMs = 30_000,
                networkRecheckMs = 50L,
            )
            val profile = DeviceProfile(
                manufacturer = "Test",
                deviceModel = "Device",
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
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val remote = localModelSource(releaseBaseUrl = baseUrl, policy = policy)
            val releases = ReleaseIndex(remote, { profile }) { runtimeMembersJson.toByteArray() }
            val store = LocalModelStore(testContext, releases)
            val prober = DeviceCapabilityProber(testContext)
            val gateStatus = AtomicReference<ProvisionStatus?>(null)
            val provisioner = ModelPackageProvisioner(
                context = testContext,
                prober = prober,
                store = store,
                remoteSource = remote,
                releases = releases,
                transferPolicy = policy,
                networkGateOverride = { gateStatus.get() },
                freeDiskBytesProvider = { 10L * 1024 * 1024 * 1024 },
            )

            val events = java.util.concurrent.CopyOnWriteArrayList<ProvisionStatus>()
            val startMs = System.currentTimeMillis()
            val watcher = launch(Dispatchers.IO) {
                val stalled = stallStarted.await(5, TimeUnit.SECONDS)
                assertTrue("stallStarted timed out; observed events=$events", stalled)
                gateStatus.set(ProvisionStatus.WIFI_REQUIRED)
            }
            provisioner.ensureAllBundlesReady(wifiOnly = true).collect { events.add(it.status) }
            watcher.join()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertEquals(ProvisionStatus.WIFI_REQUIRED, events.last())
            // Must transition out via watchdog in << readTimeoutMs (30s)!
            assertTrue("Expected rapid exit via watchdog, took ${elapsedMs}ms", elapsedMs < 5_000L)

            // Verify .part and .part.chunks were preserved in staging for clean resume.
            val vlmStaging = File(
                store.stagingVaultRoot,
                "${BundleId.VLM.wireId}-${PortabilityTier.TIER_3_PORTABLE_ORT_LITERT.name}-${HttpReleaseModelSource.CATALOG_SHA.take(16)}",
            )
            assertTrue(File(vlmStaging, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part").isFile)
            assertTrue(File(vlmStaging, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part.chunks").isFile)
        } finally {
            releaseStalledSocket.countDown()
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun staleStagingDirectoriesFromOldCatalogOrTierArePurgedBeforeDownload() = runBlocking {
        runProvisionerDiskLifecycleScenario(
            stallOnVlm = true,
            onDownloadRequest = { stagingRoot ->
                // Stale dirs must already be deleted before any download request begins.
                assertFalse(File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_3_PORTABLE_ORT_LITERT.name}-0000000000000000").exists())
                assertFalse(File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN.name}-${HttpReleaseModelSource.CATALOG_SHA.take(16)}").exists())
                assertFalse(File(stagingRoot, "leftover.tmp").exists())
            },
        ) { stagingRoot, _, events, _ ->
            assertEquals(ProvisionStatus.WIFI_REQUIRED, events.last().status)
            assertFalse(File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_3_PORTABLE_ORT_LITERT.name}-0000000000000000").exists())
            assertFalse(File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN.name}-${HttpReleaseModelSource.CATALOG_SHA.take(16)}").exists())
            assertFalse(File(stagingRoot, "leftover.tmp").exists())
        }
    }

    @Test
    fun currentSessionStagingDirIsPreservedForResumeBeforeReady() = runBlocking {
        runProvisionerDiskLifecycleScenario(
            stallOnVlm = true,
            seedCurrentVlmResumeState = true,
        ) { _, currentVlmDir, events, _ ->
            assertEquals(ProvisionStatus.WIFI_REQUIRED, events.last().status)
            assertTrue(File(currentVlmDir, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part").isFile)
            assertTrue(File(currentVlmDir, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part.chunks").isFile)
        }
    }

    @Test
    fun stagingVaultRootIsEmptyOnceAllRequiredBundlesReachReady() = runBlocking {
        runProvisionerDiskLifecycleScenario(
            stallOnVlm = false,
        ) { stagingRoot, _, events, provisioner ->
            assertEquals(ProvisionStatus.READY, events.last().status)
            assertEquals(100, events.last().percent)
            assertTrue(
                "Expected empty stagingVaultRoot after READY, found=${stagingRoot.listFiles()?.map { it.name }}",
                stagingRoot.listFiles().orEmpty().isEmpty(),
            )

            // Re-running when all bundles are already verified also prunes stray staging artifacts.
            File(stagingRoot, "stray_cache.tmp").writeText("leftover")
            val recheckEvents = provisioner.ensureAllBundlesReady(wifiOnly = false).toList()
            assertEquals(ProvisionStatus.READY, recheckEvents.last().status)
            assertTrue(
                "Expected empty stagingVaultRoot after already-verified READY, found=${stagingRoot.listFiles()?.map { it.name }}",
                stagingRoot.listFiles().orEmpty().isEmpty(),
            )
        }
    }

    private suspend fun runProvisionerDiskLifecycleScenario(
        stallOnVlm: Boolean,
        seedCurrentVlmResumeState: Boolean = false,
        onDownloadRequest: (File) -> Unit = {},
        verify: suspend (
            stagingRoot: File,
            currentVlmDir: File,
            events: List<ProvisionProgress>,
            provisioner: ModelPackageProvisioner,
        ) -> Unit,
    ) = coroutineScope {
        val tmp = createTempDirectory("va_provision_disk_gc_").toFile()
        val shardBytes = ByteArray(512_000) { (it * 7 + 1).toByte() }
        val shardSha = sha256Hex(shardBytes)
        val espeakPayload = "phon".toByteArray()
        val espeakSha = sha256Hex(espeakPayload)
        val runtimeTar = createMultiEntryTarGz(
            mapOf(
                "espeak-ng-data/phondata" to espeakPayload,
                "espeak-ng-data/phontab" to espeakPayload,
                "espeak-ng-data/phonindex" to espeakPayload,
                "espeak-ng-data/vi_dict" to espeakPayload,
            )
        )
        val runtimeSha = sha256Hex(runtimeTar)
        val tinyBytes = "ok".toByteArray()
        val tinySha = sha256Hex(tinyBytes)
        val runtimeMembersJson = """
            {
              "$runtimeSha": {
                "espeak-ng-data/phondata": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/phontab": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/phonindex": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"},
                "espeak-ng-data/vi_dict": {"bytes": ${espeakPayload.size}, "sha256": "$espeakSha"}
              }
            }
        """.trimIndent()
        val catalogJson = """
            {
              "schemaVersion": 1,
              "version": "${HttpReleaseModelSource.RELEASE_VERSION}",
              "runtimePackages": {
                "espeak-ng-data": {
                  "path": "runtime/espeak-ng-data.tar.gz",
                  "format": "tar.gz",
                  "size_bytes": ${runtimeTar.size},
                  "sha256": "$runtimeSha"
                }
              },
              "bundles": {
                "yoloe-11s": {"id":"yoloe-11s","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/yoloe-11s/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"}]}}},
                "yolo11s-vietnam82": {"id":"yolo11s-vietnam82","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/yolo11s-vietnam82/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/yolo11s-vietnam82/v1/portable-ort/labels.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "vnd-banknote-fusion": {"id":"vnd-banknote-fusion","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/vnd-banknote-fusion/v1/portable-ort/detector.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/vnd-banknote-fusion/v1/portable-ort/classifier.onnx","size_bytes":2,"sha256":"$tinySha"}]}}},
                "moonshine-tiny-vi": {"id":"moonshine-tiny-vi","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/moonshine-tiny-vi/v1/portable-ort/frontend.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/encoder.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/decoder.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/moonshine-tiny-vi/v1/portable-ort/tokenizer.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "piper-vie": {"id":"piper-vie","bundleVersion":"v1","tiers":{"tier3_ort_onnx":{"files":[{"path":"models/piper-vie/v1/portable-ort/piper_onnx_native.onnx","size_bytes":2,"sha256":"$tinySha"},{"path":"models/piper-vie/v1/portable-ort/voice_config.json","size_bytes":2,"sha256":"$tinySha"}]}}},
                "qwen3vl-4b": {
                  "id": "qwen3vl-4b",
                  "bundleVersion": "v1",
                  "tiers": {
                    "tier3_gguf": {
                      "files": [
                        {"path": "bundles/qwen3vl-4b/v1/Qwen3VL-4B-Instruct-Q4_K_M.gguf", "size_bytes": ${shardBytes.size}, "sha256": "$shardSha"},
                        {"path": "bundles/qwen3vl-4b/v1/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "size_bytes": 2, "sha256": "$tinySha"}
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

        val testContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir(): File = tmp
            override fun getSystemService(name: String): Any? = null
        }
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 256_000L,
            bufferBytes = 16 * 1024,
            readTimeoutMs = 30_000,
            networkRecheckMs = 50L,
        )
        val profile = DeviceProfile(
            manufacturer = "Test",
            deviceModel = "Device",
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
        val stagingRoot = File(tmp, "staging").apply { mkdirs() }
        // Seed stale entries from old catalog SHA, old tier, and an orphaned file.
        File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_3_PORTABLE_ORT_LITERT.name}-0000000000000000").apply {
            mkdirs()
            File(this, "stale.part").writeText("old-sha-junk")
        }
        File(stagingRoot, "${BundleId.VLM.wireId}-${PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN.name}-${HttpReleaseModelSource.CATALOG_SHA.take(16)}").apply {
            mkdirs()
            File(this, "old_tier.bin").writeText("old-tier-junk")
        }
        File(stagingRoot, "leftover.tmp").writeText("orphan")

        val currentVlmDir = File(
            stagingRoot,
            "${BundleId.VLM.wireId}-${PortabilityTier.TIER_3_PORTABLE_ORT_LITERT.name}-${HttpReleaseModelSource.CATALOG_SHA.take(16)}",
        )
        if (seedCurrentVlmResumeState) {
            currentVlmDir.mkdirs()
            RandomAccessFile(File(currentVlmDir, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part"), "rw").use {
                it.setLength(shardBytes.size.toLong())
                it.write(shardBytes, 0, 16 * 1024)
            }
            val halfChunkManifest = """
                {
                  "version": 1,
                  "expectedSize": ${shardBytes.size},
                  "expectedSha256Hex": "$shardSha",
                  "chunkCount": 4,
                  "chunks": [
                    {"index": 0, "start": 0, "end": 127999, "completed": ${16 * 1024}},
                    {"index": 1, "start": 128000, "end": 255999, "completed": 0},
                    {"index": 2, "start": 256000, "end": 383999, "completed": 0},
                    {"index": 3, "start": 384000, "end": 511999, "completed": 0}
                  ]
                }
            """.trimIndent()
            File(currentVlmDir, "Qwen3VL-4B-Instruct-Q4_K_M.gguf.part.chunks").writeText(halfChunkManifest)
        }

        val stallStarted = CountDownLatch(1)
        val releaseStalledSocket = CountDownLatch(1)
        val checkedBeforeDownload = AtomicBoolean(false)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { ex ->
            val path = ex.requestURI.path.trimStart('/')
            if (path.startsWith("runtime/") || path.startsWith("bundles/")) {
                if (checkedBeforeDownload.compareAndSet(false, true)) {
                    onDownloadRequest(stagingRoot)
                }
            }
            if (path == "bundles/qwen3vl-4b/v1/Qwen3VL-4B-Instruct-Q4_K_M.gguf") {
                val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr)
                if (match == null) {
                    ex.sendResponseHeaders(200, shardBytes.size.toLong())
                    ex.responseBody.use { it.write(shardBytes) }
                } else {
                    val start = match.groupValues[1].toInt()
                    val end = match.groupValues[2].toInt()
                    val slice = shardBytes.copyOfRange(start, end + 1)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${shardBytes.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    if (stallOnVlm && start in 0 until 128_000) {
                        val prefix = minOf(16 * 1024, slice.size)
                        ex.responseBody.write(slice, 0, prefix)
                        ex.responseBody.flush()
                        stallStarted.countDown()
                        releaseStalledSocket.await(10, TimeUnit.SECONDS)
                        ex.close()
                        return@createContext
                    }
                    ex.responseBody.use { it.write(slice) }
                }
                ex.close()
                return@createContext
            }

            val body = when (path) {
                "channels/stable.json" -> channelJson.toByteArray()
                "manifests/catalog.json" -> catalogJson.toByteArray()
                "runtime/espeak-ng-data.tar.gz" -> runtimeTar
                else -> tinyBytes
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val remote = localModelSource(releaseBaseUrl = baseUrl, policy = policy)
            val releases = ReleaseIndex(remote, { profile }) { runtimeMembersJson.toByteArray() }
            val store = LocalModelStore(testContext, releases)
            val prober = DeviceCapabilityProber(testContext)
            val gateStatus = AtomicReference<ProvisionStatus?>(null)
            val provisioner = ModelPackageProvisioner(
                context = testContext,
                prober = prober,
                store = store,
                remoteSource = remote,
                releases = releases,
                transferPolicy = policy,
                networkGateOverride = { gateStatus.get() },
                freeDiskBytesProvider = { 10L * 1024 * 1024 * 1024 },
            )

            val events = CopyOnWriteArrayList<ProvisionProgress>()
            val watcher = if (stallOnVlm) {
                launch(Dispatchers.IO) {
                    val stalled = stallStarted.await(5, TimeUnit.SECONDS)
                    assertTrue("stallStarted timed out; observed events=$events", stalled)
                    gateStatus.set(ProvisionStatus.WIFI_REQUIRED)
                }
            } else null

            provisioner.ensureAllBundlesReady(wifiOnly = stallOnVlm).collect { events.add(it) }
            watcher?.join()
            verify(stagingRoot, currentVlmDir, events, provisioner)
        } finally {
            releaseStalledSocket.countDown()
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }
}
