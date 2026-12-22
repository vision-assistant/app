package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.ProvisionStatus
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class OtaPublicationTest {
    private fun installation(test: suspend (File, OtaInstallFixture) -> Unit) = runBlocking {
        val root = createTempDirectory("va-ota-").toFile()
        try {
            val initial = OtaInstallFixture(root)
            assertTrue(initial.stage(2))
            assertEquals(ProvisionStatus.READY, initial.apply())
            initial.verify(2)
            assertEquals(BundleId.entries, initial.transfers)
            assertTrue(initial.stage(3))
            test(root, initial)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun interruptionOfEachBundleLeavesTheFullPreviousSetAvailableOffline() = installation { root, _ ->
        for (id in BundleId.entries) {
            val attempt = OtaInstallFixture(root).apply { failOn = id }
            assertEquals(ProvisionStatus.NETWORK_ERROR, attempt.apply())
            val restart = OtaInstallFixture(root).apply { offline = true }
            restart.verify(2)
            assertFalse(restart.stage(2))
            assertEquals(3L, restart.source.pendingGeneration()?.sequence)
        }
        val retry = OtaInstallFixture(root)
        assertEquals(ProvisionStatus.READY, retry.apply())
        assertEquals(listOf(BundleId.VLM), retry.transfers)
        retry.verify(3)
        assertFalse(retry.stage(2))
        assertFalse(retry.stage(3))
    }

    @Test fun failedAtomicRenameRetainsTheFloorAndCompleteRetryNeedsNoNetwork() = installation { root, initial ->
        val attempt = OtaInstallFixture(root) { if (it == "synced") throw IOException("commit blocked") }
        assertEquals(ProvisionStatus.INTEGRITY_ERROR, attempt.apply())
        assertFalse(File(root, "ota/state.tmp").exists())
        val retry = OtaInstallFixture(root).apply { offline = true }
        retry.verify(2)
        val prior = initial.store.healthRevision()
        val old = checkNotNull(retry.source.activeGeneration())
        val oldDir = File(root, "model-sets/${old.directoryName}")
        assertEquals(ProvisionStatus.READY, retry.apply())
        assertTrue(retry.transfers.isEmpty())
        retry.verify(3)
        retry.store.retireAfterSmoke(prior)
        assertTrue(oldDir.isDirectory)
        retry.store.retireAfterSmoke(retry.store.healthRevision())
        assertFalse(oldDir.exists())
        OtaInstallFixture(root).verify(3)
    }

    @Test fun resumedBundleIsRehashedAndCannotTrustASameLengthCorruption() = installation { root, initial ->
        val crash = OtaInstallFixture(root) { if (it == "synced") throw IOException("power lost") }
        assertEquals(ProvisionStatus.INTEGRITY_ERROR, crash.apply())
        val generation = checkNotNull(initial.source.pendingGeneration())
        val dir = File(root, "model-sets/${generation.directoryName}/${BundleId.RUNTIME.wireId}")
        val path = File(dir, "espeak-ng-data/phondata")
        path.writeBytes(ByteArray(path.length().toInt()))
        val retry = OtaInstallFixture(root).apply { offline = true }
        assertEquals(ProvisionStatus.NETWORK_ERROR, retry.apply())
        retry.verify(2)
        retry.offline = false
        assertEquals(ProvisionStatus.READY, retry.apply())
        assertEquals(listOf(BundleId.RUNTIME), retry.transfers)
        retry.verify(3)
    }

    @Test fun supersededPendingCatalogAndIncompleteReceiptsCannotCommit() = installation { root, initial ->
        val candidate = initial.store.beginUpdate()
        assertFalse(initial.store.commitUpdate(candidate))
        val expected = checkNotNull(initial.source.pendingGeneration())
        assertTrue(initial.stage(4))
        assertFalse(initial.source.activatePendingOta(expected))
        assertFalse(initial.store.commitUpdate(candidate))
        val restart = OtaInstallFixture(root)
        restart.verify(2)
        assertEquals(4L, restart.source.pendingGeneration()?.sequence)
        assertEquals(ProvisionStatus.READY, restart.apply())
        restart.verify(4)
        assertFalse(restart.stage(3))
    }

    @Test fun upgradeOfFlatInstallRetainsAllOldFilesUntilSmokeAcceptsNewRevision() = installation { root, initial ->
        // Simulate an installation predating the local selector. The signed manifest stays unchanged.
        val previous = checkNotNull(initial.source.activeGeneration())
        val legacy = File(root, "models")
        if (legacy.exists()) assertTrue(legacy.delete())
        assertTrue(File(root, "model-sets/${previous.directoryName}").renameTo(legacy))
        val document = Json.parseToJsonElement(initial.state.readText()).jsonObject
        assertTrue(document.containsKey("groupedStorage"))
        initial.state.writeText(JsonObject(document - "groupedStorage").toString())
        val interrupted = OtaInstallFixture(root).apply { failOn = BundleId.VLM }
        interrupted.verify(2, flat = true)
        val oldRevision = interrupted.store.healthRevision()
        assertEquals(ProvisionStatus.NETWORK_ERROR, interrupted.apply())
        val restart = OtaInstallFixture(root)
        restart.verify(2, flat = true)
        assertEquals(ProvisionStatus.READY, restart.apply())
        restart.verify(3)
        restart.store.retireAfterSmoke(oldRevision)
        assertTrue(BundleId.entries.all { File(legacy, it.wireId).isDirectory })
        restart.store.retireAfterSmoke(restart.store.healthRevision())
        assertTrue(BundleId.entries.none { File(legacy, it.wireId).exists() })
        OtaInstallFixture(root).verify(3)
    }

    @Test fun receiptChangedAfterSealingPreventsTheSwitch() = installation { root, initial ->
        val generation = checkNotNull(initial.source.pendingGeneration())
        val runtime = File(root, "model-sets/${generation.directoryName}/${BundleId.RUNTIME.wireId}")
        val attempt = OtaInstallFixture(root) { checkpoint ->
            if (checkpoint == "unsealed-VLM") {
                val receipt = File(runtime, "receipt.json")
                assertTrue(receipt.isFile)
                receipt.writeText("{}")
            }
        }
        assertEquals(ProvisionStatus.INTEGRITY_ERROR, attempt.apply())
        attempt.verify(2)
        val retry = OtaInstallFixture(root)
        assertEquals(ProvisionStatus.READY, retry.apply())
        assertEquals(listOf(BundleId.RUNTIME), retry.transfers)
        retry.verify(3)
    }

    @Test fun identicalPayloadWithNewSequenceInvalidatesHealthCacheAndDoesNotRewritePriorFiles() =
        installation { root, initial ->
            val previous = checkNotNull(initial.source.activeGeneration())
            val before = initial.store.healthRevision()
            assertTrue(initial.stage(4, contentSequence = 2))
            assertEquals(ProvisionStatus.READY, initial.apply())
            val current = checkNotNull(initial.source.activeGeneration())
            assertEquals(previous.sha, current.sha)
            assertEquals(4L, current.sequence)
            assertNotEquals(before, initial.store.healthRevision())
            assertTrue(File(root, "model-sets/${previous.directoryName}").isDirectory)
            val fresh = OtaInstallFixture(root).apply { offline = true }
            fresh.verify(4, contentSequence = 2)
            assertFalse(fresh.stage(3))
        }

    @Test fun restartingAfterActivationChecksTheExactRevisionOfflineWithoutAnotherTransfer() = installation { root, old ->
        val selected = checkNotNull(old.source.pendingGeneration()).revision
        assertEquals(ProvisionStatus.READY, old.apply())
        val resumed = OtaInstallFixture(root).apply { offline = true }
        val outcome = resumed.provisioner.ensureUpdateReady(selected, wifiOnly = true).last()
        assertEquals(ProvisionStatus.READY, outcome.status)
        assertTrue(resumed.transfers.isEmpty())
        resumed.verify(3)
        assertNull(resumed.source.pendingGeneration())
    }

    @Test fun aReplacementCatalogCannotConsumeAnEarlierUpdateRequest() = installation { _, client ->
        val selected = checkNotNull(client.source.pendingGeneration()).revision
        val readyToCollect = client.provisioner.ensureUpdateReady(selected, wifiOnly = true)
        val transfersBefore = client.transfers.toList()
        assertTrue(client.stage(4))
        assertEquals(ProvisionStatus.INTEGRITY_ERROR, readyToCollect.last().status)
        assertFalse(client.source.isPendingTransferMode())
        assertEquals(ProvisionStatus.READY, client.provisioner.ensureAllBundlesReady(true).last().status)
        assertEquals(transfersBefore, client.transfers)
        client.verify(2)
        assertEquals(4L, client.source.pendingGeneration()?.sequence)
    }

    @Test fun anUnrelatedRequestCannotChooseTheRightSequenceWithTheWrongHashOrVersion() = installation { _, client ->
        val selected = checkNotNull(client.source.pendingGeneration()).revision
        val before = client.transfers.toList()
        for (wrong in listOf(selected.copy(sha256 = "0".repeat(64)), selected.copy(version = "1.0.0"))) {
            val outcome = client.provisioner.ensureUpdateReady(wrong, wifiOnly = false).last()
            assertEquals(ProvisionStatus.INTEGRITY_ERROR, outcome.status)
            assertFalse(client.source.isPendingTransferMode())
            assertEquals(before, client.transfers)
            client.verify(2)
        }
    }

    @Test fun processDeathBeforeRuntime() = haltAt("before-RUNTIME")
    @Test fun processDeathBeforeRuntimeSeal() = haltAt("unsealed-RUNTIME")
    @Test fun processDeathAfterRuntimeSeal() = haltAt("before-SPECIALISTS")
    @Test fun processDeathBeforeSpecialistsSeal() = haltAt("unsealed-SPECIALISTS")
    @Test fun processDeathAfterSpecialistsSeal() = haltAt("before-VLM")
    @Test fun processDeathBeforeVlmSeal() = haltAt("unsealed-VLM")
    @Test fun processDeathAfterAllSealsAndMetadataSync() = haltAt("synced")
    @Test fun processDeathAfterAtomicSwitchBeforeMemoryPublication() = haltAt("switched", switched = true)
    @Test fun processDeathAfterReady() = haltAt("ready", switched = true)

    private fun haltAt(point: String, switched: Boolean = false) = installation { root, _ ->
        val output = File(root, "writer.log")
        val executable = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(
            executable.path, "-Xmx192m", "-ea", "-cp", workerClassPath(),
            OtaCrashWriter::class.java.name, root.absolutePath, point,
        ).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Writer timed out at $point", process.waitFor(90, TimeUnit.SECONDS))
            assertEquals(output.readText(), OtaCrashWriter.KILLED, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
        val restart = OtaInstallFixture(root).apply { offline = true }
        val expected = if (switched) 3L else 2L
        restart.verify(expected)
        assertEquals(if (switched) null else 3L, restart.source.pendingGeneration()?.sequence)
        assertFalse(restart.stage(2))
        println("halt $point, restart offline seq=$expected, verified 3 bundles / 6 descriptors, rollback rejected")
    }

    private fun workerClassPath() = listOf(
        OtaCrashWriter::class.java, ModelPackageProvisioner::class.java, BundleId::class.java,
        com.visionassistant.application.port.delivery.ModelProvisioner::class.java,
        android.content.Context::class.java, Unit::class.java, kotlinx.coroutines.Job::class.java,
        kotlinx.serialization.json.Json::class.java, kotlinx.serialization.KSerializer::class.java,
        org.apache.commons.compress.archivers.tar.TarArchiveInputStream::class.java,
    ).map { File(checkNotNull(it.protectionDomain?.codeSource?.location).toURI()).absolutePath }.distinct().joinToString(File.pathSeparator)
}

/** A real child JVM. halt bypasses coroutine cancellation, finally blocks and shutdown hooks. */
internal object OtaCrashWriter {
    const val KILLED = 73

    @JvmStatic fun main(args: Array<String>) {
        val stop: (String) -> Unit = { if (it == args[1]) Runtime.getRuntime().halt(KILLED) }
        runBlocking {
            val fixture = OtaInstallFixture(File(args[0]), stop)
            check(fixture.apply() == ProvisionStatus.READY)
            stop("ready")
            error("Checkpoint not reached: ${args[1]}")
        }
    }
}
