package com.visionassistant.infrastructure.android.delivery.ota

import com.sun.net.httpserver.HttpServer
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.infrastructure.android.delivery.ota.OtaTestChannel.sha256
import com.visionassistant.infrastructure.android.delivery.ota.OtaTestChannel.signedManifestJson
import com.visionassistant.infrastructure.android.delivery.ota.OtaTestChannel.testPubHex
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SignedModelOtaTest {
    private val bundledCatalogFile = File("src/main/assets/releases/catalog.json")
    private val bundledCatalogBytes by lazy { bundledCatalogFile.readBytes() }
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun otaCatalogJson(
        version: String = "1.0.1",
        repo: String = ReleasePin.REPOSITORY,
        qairtAbi: String = ReleasePin.QNN_SDK_ABI,
    ): ByteArray = """
        {
          "schemaVersion": 1,
          "version": "$version",
          "repository": "$repo",
          "toolchain": { "qairt": "$qairtAbi" },
          "runtimePackages": {},
          "bundles": {}
        }
    """.trimIndent().toByteArray(Charsets.UTF_8)

    @Test
    fun enforcesEd25519RollbackCompatibilityAndFallsBackToApkReleasePin(): Unit = runBlocking {
        val dir = createTempDirectory("signed-ota-").toFile()
        val manifestBody = AtomicReference("")
        val catalogBody = AtomicReference(ByteArray(0))
        val statusCode = AtomicReference(200)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/channels/stable.json") { ex ->
                val code = statusCode.get()
                val bytes = manifestBody.get().toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(code, if (code == 200) bytes.size.toLong() else -1L)
                if (code == 200) ex.responseBody.use { it.write(bytes) } else ex.close()
            }
            createContext("/") { ex ->
                val code = statusCode.get()
                val bytes = catalogBody.get()
                ex.sendResponseHeaders(code, if (code == 200) bytes.size.toLong() else -1L)
                if (code == 200) ex.responseBody.use { it.write(bytes) } else ex.close()
            }
            start()
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val stateFile = File(dir, "ota/state.json")
            val store = OtaReleaseStore(
                stateFile = stateFile,
                baseConfig = OtaGateConfig(
                    pinnedPublicKeyHex = testPubHex,
                    appVersionCode = 2L,
                    channelUrl = "$baseUrl/channels/stable.json",
                    allowLoopbackForTests = true,
                ),
            )
            val source = HttpReleaseModelSource(
                releaseBaseUrl = ReleasePin.BASE_URL,
                initialCatalog = BundledCatalog { bundledCatalogBytes },
                otaStore = store,
                allowLoopbackForTests = true,
            )

            fun assertNoUiJargon(msg: String) {
                for (forbidden in listOf("Ed25519", "ABI", "catalogSeq", "versionCode", "HTTPS", "mô hình", "đã ký", "dữ liệu", "1.0.1", ReleasePin.VERSION)) {
                    assertFalse("UI message leaked '$forbidden': $msg", msg.contains(forbidden, ignoreCase = true))
                }
            }

            // 1. Offline / HTTP 503 initially -> offline fallback preserves APK-embedded ReleasePin catalog
            statusCode.set(503)
            val offline = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.OFFLINE_FALLBACK, offline.status)
            assertNoUiJargon(offline.messageVi)
            assertEquals(ReleasePin.VERSION, source.activeReleaseVersion())
            assertEquals(ReleasePin.VERSION, source.fetchActiveCatalog().version)

            // 2. Tampered Ed25519 signature -> rejected, keeps APK-embedded ReleasePin
            statusCode.set(200)
            val v2Cat = otaCatalogJson(version = "1.0.1")
            catalogBody.set(v2Cat)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = v2Cat, tamperSig = true))
            val badSig = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, badSig.status)
            assertNoUiJargon(badSig.messageVi)
            assertEquals(1L, store.currentGateConfig().minAcceptedCatalogSeq)
            assertEquals(ReleasePin.VERSION, source.fetchActiveCatalog().version)

            // 3. Newer incompatible QNN SDK ABI -> rejected, keeps APK-embedded ReleasePin
            val newerAbiCat = otaCatalogJson(version = "1.0.1", qairtAbi = "2.99.0")
            catalogBody.set(newerAbiCat)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = newerAbiCat, qnnAbi = "2.99.0"))
            val newerAbi = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, newerAbi.status)
            assertNoUiJargon(newerAbi.messageVi)
            assertEquals(ReleasePin.VERSION, source.activeReleaseVersion())

            // 4. App versionCode bounds enforced cleanly (minAppVersionCode & maxAppVersionCode)
            catalogBody.set(v2Cat)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = v2Cat, minAppVc = 3L))
            val lowVc = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, lowVc.status)
            assertNoUiJargon(lowVc.messageVi)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = v2Cat, minAppVc = 1L, maxAppVc = 1L))
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, source.checkSignedOtaUpdate().status)

            // 5. Valid signed OTA (seq = 2) -> verified & staged as pending WITHOUT raising rollback floor or switching active catalog before Apply!
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = v2Cat, minAppVc = 1L, maxAppVc = 5L))
            val updated = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, updated.status)
            assertNoUiJargon(updated.messageVi)
            assertEquals("1.0.1", updated.activeVersion)
            assertEquals(2L, updated.catalogSeq)
            assertEquals(1L, store.currentGateConfig().minAcceptedCatalogSeq)
            assertEquals(ReleasePin.VERSION, source.activeReleaseVersion())
            assertEquals(ReleasePin.VERSION, source.fetchActiveCatalog().version)

            // Re-checking before tapping Apply still reports UPDATE_AVAILABLE (must not prematurely report UP_TO_DATE).
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, source.checkSignedOtaUpdate().status)

            // Metadata layer only. Bundle readiness is enforced by ModelSets before this compare-and-commit.
            assertEquals("1.0.1", source.pendingReleaseVersion())
            assertTrue(source.activatePendingOta(requireNotNull(source.pendingGeneration())))
            assertNull(store.pendingOtaRelease())
            assertEquals(2L, store.currentGateConfig().minAcceptedCatalogSeq)
            assertEquals("1.0.1", source.activeReleaseVersion())
            assertEquals("1.0.1", source.fetchActiveCatalog().version)

            // 6. Re-checking at seq = 2 after Apply returns UP_TO_DATE
            val upToDate = source.checkSignedOtaUpdate()
            assertEquals(OtaCheckStatus.UP_TO_DATE, upToDate.status)
            assertNoUiJargon(upToDate.messageVi)

            // 7. Monotonic anti-rollback blocks validly signed seq = 1 AND equivocated seq = 2 with different catalog
            val v1Cat = otaCatalogJson(version = "1.0.0")
            catalogBody.set(v1Cat)
            manifestBody.set(signedManifestJson(seq = 1L, version = "1.0.0", catalogBytes = v1Cat))
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, source.checkSignedOtaUpdate().status)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1-alt", catalogBytes = otaCatalogJson(version = "1.0.1-alt")))
            assertEquals(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, source.checkSignedOtaUpdate().status)
            assertEquals("1.0.1", source.activeReleaseVersion())

            // 8. On-disk state tamper fails closed back to APK ReleasePin without crashing
            val rawState = stateFile.readText()
            stateFile.writeText(rawState.replace("1.0.1", "9.9.9"))
            assertNull(store.activeOtaRelease())
            assertEquals(ReleasePin.VERSION, source.activeReleaseVersion())
            val freshSource = HttpReleaseModelSource(ReleasePin.BASE_URL, initialCatalog = BundledCatalog { bundledCatalogBytes }, otaStore = store)
            assertEquals(ReleasePin.VERSION, freshSource.fetchActiveCatalog().version)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun httpsReleaseRepoLockRejectsCleartextWrongHostAndForeignRepository() {
        val repo = ReleasePin.REPOSITORY
        assertNotNull(
            SignedOtaValidator.validateReleaseEndpoint(
                "https://huggingface.co/$repo/resolve/main/channels/stable.json",
                repo,
                allowLoopbackForTests = false,
            ),
        )
        for (badUrl in listOf(
            "http://huggingface.co/$repo/resolve/main/channels/stable.json",
            "https://evil.example.com/$repo/resolve/main/channels/stable.json",
            "https://huggingface.co/otheruser/otherrepo/resolve/main/channels/stable.json",
            "https://user:pass@huggingface.co/$repo/resolve/main/channels/stable.json",
        )) {
            try {
                SignedOtaValidator.validateReleaseEndpoint(badUrl, repo, allowLoopbackForTests = false)
                fail("Expected URL rejection for $badUrl")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Manifest pointing to foreign repository even if validly signed must be rejected.
        val cat = otaCatalogJson(version = "1.0.1", repo = "attacker/evil-repo")
        val dto = SignedChannelManifestDto(
            schemaVersion = 1,
            channel = "stable",
            status = "active",
            repository = "attacker/evil-repo",
            catalogSeq = 2L,
            activeVersion = "1.0.1",
            revision = "1234567890abcdef1234567890abcdef12345678",
            activeCatalog = "manifests/catalog-v1.0.1.json",
            catalogSha256 = sha256(cat),
            minAppVersionCode = 1L,
            qnnSdkAbi = ReleasePin.QNN_SDK_ABI,
        )
        val sig = OtaTestChannel.sign(requireNotNull(SignedOtaValidator.canonicalPayload(dto)))
        val res = SignedOtaValidator.validateManifest(
            dto.copy(signatureEd25519 = sig),
            OtaGateConfig(pinnedPublicKeyHex = testPubHex),
        )
        assertTrue(res is ManifestVerificationResult.Rejected)
        assertFalse(res is ManifestVerificationResult.UpdateReady)
    }

    @Test
    fun otaStoreWriteFailureCleansTempFileAndReturnsFalseWithoutException() {
        val root = Files.createTempDirectory("ota-write-fail-").toFile()
        try {
            // Make stateFile target a non-empty directory so Files.move cannot replace it.
            val blockedTarget = File(root, "state.json").apply { mkdirs() }
            File(blockedTarget, "keep.txt").writeText("locked")
            val store = OtaReleaseStore(
                blockedTarget,
                OtaGateConfig(appVersionCode = 2L, pinnedPublicKeyHex = testPubHex, allowLoopbackForTests = true),
            )
            val cat = otaCatalogJson(version = "1.0.1")
            val manifestRaw = signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = cat)
            val manifest = json.decodeFromString(SignedChannelManifestDto.serializer(), manifestRaw)
            val staged = store.stagePendingOta(manifestRaw, manifest, cat, "https://huggingface.co/${ReleasePin.REPOSITORY}/resolve/main")
            assertFalse(staged)
            val accepted = store.acceptPendingOta(OtaGeneration(manifest))
            assertFalse(accepted)
            assertFalse("Temp state.tmp must be cleaned on move failure", File(root, "state.tmp").exists())
            assertNull(store.activeOtaRelease())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedPendingOtaTransferPreservesActiveInstallAndMinCatalogSeq(): Unit = runBlocking {
        val dir = createTempDirectory("signed-ota-rollback-").toFile()
        val manifestBody = AtomicReference("")
        val catalogBody = AtomicReference(ByteArray(0))
        val failTransfer = AtomicReference(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/channels/stable.json") { ex ->
                val bytes = manifestBody.get().toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            createContext("/failed-bundle/file.bin") { ex ->
                if (failTransfer.get()) {
                    ex.sendResponseHeaders(503, -1L)
                    ex.close()
                } else {
                    val bytes = "ok".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            }
            createContext("/") { ex ->
                val bytes = catalogBody.get()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val stateFile = File(dir, "ota/state.json")
            val store = OtaReleaseStore(
                stateFile = stateFile,
                baseConfig = OtaGateConfig(
                    pinnedPublicKeyHex = testPubHex,
                    appVersionCode = 2L,
                    channelUrl = "$baseUrl/channels/stable.json",
                    allowLoopbackForTests = true,
                ),
            )
            val source = HttpReleaseModelSource(
                releaseBaseUrl = ReleasePin.BASE_URL,
                initialCatalog = BundledCatalog { bundledCatalogBytes },
                otaStore = store,
                allowLoopbackForTests = true,
            )

            // Promote seq=2 (1.0.1) as active baseline.
            val cat101 = otaCatalogJson(version = "1.0.1")
            catalogBody.set(cat101)
            manifestBody.set(signedManifestJson(seq = 2L, version = "1.0.1", catalogBytes = cat101))
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, source.checkSignedOtaUpdate().status)
            assertTrue(source.activatePendingOta(requireNotNull(source.pendingGeneration())))
            assertEquals("1.0.1", source.activeReleaseVersion())
            assertEquals(2L, store.currentGateConfig().minAcceptedCatalogSeq)

            // Stage seq=3 (1.0.2) as pending, switch to pending transfer mode, then simulate download failure.
            val cat102 = otaCatalogJson(version = "1.0.2")
            catalogBody.set(cat102)
            manifestBody.set(signedManifestJson(seq = 3L, version = "1.0.2", catalogBytes = cat102))
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, source.checkSignedOtaUpdate().status)
            source.setPendingTransferMode(true)
            assertEquals("1.0.2", source.transferReleaseVersion())
            assertEquals("1.0.2", source.fetchTransferCatalog().version)
            assertEquals("1.0.1", source.activeReleaseVersion())
            assertEquals(2L, store.currentGateConfig().minAcceptedCatalogSeq)

            // Abandoning failed OTA transfer must restore active version/catalog/seq untouched.
            failTransfer.set(true)
            source.setPendingTransferMode(false)
            assertEquals("1.0.1", source.activeReleaseVersion())
            assertEquals("1.0.1", source.fetchActiveCatalog().version)
            assertEquals("1.0.1", source.fetchTransferCatalog().version)
            assertEquals(2L, store.currentGateConfig().minAcceptedCatalogSeq)
            assertEquals("1.0.1", store.activeOtaRelease()?.manifest?.activeVersion)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }
}
