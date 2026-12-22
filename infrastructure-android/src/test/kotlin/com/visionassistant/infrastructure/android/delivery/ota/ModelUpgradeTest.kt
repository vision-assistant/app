package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ModelUpgradeTest {
    private val vlm = BundleId.VLM
    private val graph = "Qwen3VL-4B-Instruct-Q4_K_M.gguf"
    private val projector = "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf"

    private suspend fun spec(file: File) = InstalledFile(file.length(), Sha256StreamVerifier.computeHex(file))

    @Test fun upgradeRechecksBothFilesAndSurvivesAnInterruptedReceiptRename() = runTest {
        val root = createTempDirectory("release").toFile()
        try {
            val live = File(root, vlm.wireId).apply { mkdirs() }
            val payload = File(live,graph).apply { writeText("old1") }
            val mirror = File(live,projector).apply { writeText("old2") }
            val expected = mapOf(graph to spec(payload), projector to spec(mirror))
            val previous = InstalledBundleReceipt(vlm.wireId, "prior", 123L,
                catalogSha256 = "e".repeat(64), members = expected)
            val receipt = File(live, "receipt.json").apply {
                writeText(Json.encodeToString(InstalledBundleReceipt.serializer(),previous))
            }
            val files = BundleFiles(root) { id, value -> id == vlm && value.members == expected &&
                value.version == ReleasePin.VERSION && value.catalogSha256 == ReleasePin.CATALOG_SHA }
            assertNull(files.validate(vlm))
            val saved = receipt.readText()
            payload.writeText("bad1")
            assertNull(files.recover(vlm))
            assertEquals(saved, receipt.readText())
            payload.writeText("old1")
            val residue = File(live,"receipt.tmp").apply { writeText("interrupted") }
            val unexpected = File(live, "stale").apply { writeText("old1") }
            assertNull(files.recover(vlm))
            assertEquals(saved, receipt.readText())
            unexpected.delete()
            val upgraded = requireNotNull(files.recover(vlm))
            assertFalse(residue.exists())
            assertEquals(ReleasePin.VERSION, upgraded.version)
            assertEquals(ReleasePin.CATALOG_SHA, upgraded.catalogSha256)
            assertEquals(previous.members, upgraded.members)
            assertEquals(upgraded, files.validate(vlm))
            assertEquals("old1",payload.readText())
            assertEquals("old2",mirror.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun differentReleaseWithChangedGraphsMustNotRebindItsOldReceipt() = runTest {
        val root = createTempDirectory("release").toFile()
        try {
            val live = File(root, vlm.wireId).apply { mkdirs() }
            val payload = File(live,graph).apply { writeText("old1") }
            val mirror = File(live,projector).apply { writeText("old2") }
            val old = mapOf(graph to spec(payload), projector to spec(mirror))
            val fresh = old + (projector to InstalledFile(4,"1".repeat(64)))
            val previous = InstalledBundleReceipt(vlm.wireId, "prior", 123L,
                catalogSha256="f".repeat(64), members=old)
            File(live,"receipt.json").writeText(Json.encodeToString(InstalledBundleReceipt.serializer(),previous))
            val files = BundleFiles(root) { _, meta -> meta.members == fresh }
            assertNull(files.recover(vlm))
            assertEquals(previous, files.receipt(live))
            val temp = File(root,"stage")
            assertEquals(4L,files.reuse(vlm,temp,fresh))
            assertEquals("old1",File(temp,graph).readText())
            assertFalse(File(temp,projector).exists())
            assertTrue(File(temp,graph).delete())
            assertEquals("old1",payload.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fallbackCopyPreservesTheReserveBeforeTheDownloadPreflight() = runTest {
        val root = createTempDirectory("low-space").toFile()
        try {
            val source = File(root, "input").apply { writeText("data") }
            val meta = mapOf(graph to spec(source))
            val installed = mapOf(graph to source)
            val staging = File(root, "staging")
            var free = InstallationSpace.RESERVE_BYTES + source.length() - 1L
            val copier = ReuseModels(availableBytes = { free }) { _, _ ->
                throw UnsupportedOperationException("No hard links")
            }
            assertEquals(0L, copier.stage(installed, meta, staging, meta))
            assertFalse(File(staging, graph).exists())
            assertFalse(File(staging, "$graph.part").exists())
            ++free
            assertEquals(4L, copier.stage(installed, meta, staging, meta))
            assertEquals("data", File(staging, graph).readText())
            assertFalse(InstallationSpace.canCopy(Long.MAX_VALUE, Long.MAX_VALUE))
            assertFalse(InstallationSpace.canCopy(-1L, source.length()))
            assertFalse(InstallationSpace.canCopy(Long.MIN_VALUE, source.length()))
            assertEquals("data", source.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun stageSkipsChangedCorruptAndPartialFilesAndWorksWithoutHardLinks() = runTest {
        val root = createTempDirectory("reuse").toFile()
        try {
            val src = File(root,"source").apply { mkdirs() }
            val files = listOf("ok","bad","partial","changed").associateWith {
                File(src,it).apply { writeText(it) }
            }
            val prior = files.mapValues { spec(it.value) }
            val required = mapOf("sub/renamed" to prior.getValue("ok"), "bad" to prior.getValue("bad"),
                "partial" to prior.getValue("partial"), "changed" to InstalledFile(7,"0".repeat(64)))
            files.getValue("bad").writeText("???")
            for (hardLinks in listOf(true,false)) {
                val out = File(root,if (hardLinks) "linked" else "copy").apply { mkdirs() }
                val partial = File(out,"partial.part").apply { writeText("par") }
                val via = if (hardLinks) ReuseModels() else ReuseModels(availableBytes = { Long.MAX_VALUE }) { _,_ -> throw IOException("Links unsupported") }
                assertEquals(2L,via.stage(files,prior,out,required))
                assertEquals(0L,via.stage(files,prior,out,required))
                val ready = File(out,"sub/renamed")
                assertEquals("ok",ready.readText())
                assertEquals("par",partial.readText())
                if (!hardLinks) assertFalse(Files.isSameFile(ready.toPath(), files.getValue("ok").toPath()))
                for (refused in listOf("bad","partial","changed")) assertFalse(File(out,refused).exists())
                val result = runCatching { via.stage(files,prior,out,mapOf("../outside" to prior.getValue("ok"))) }
                assertTrue(result.exceptionOrNull() is IllegalArgumentException)
                assertFalse(File(root,"outside").exists())
                assertTrue(ready.delete())
                assertEquals("ok",files.getValue("ok").readText())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun verifyHandlesNonHexAndAbort() = runTest {
        val dir = createTempDirectory("abort").toFile()
        try {
            val path = File(dir,"test").apply { writeText("abc") }
            val known = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertEquals(known, Sha256StreamVerifier.computeHex(path))
            assertTrue(Sha256StreamVerifier.verifyFileDigestConstantTime(path, known.uppercase()))
            assertFalse(Sha256StreamVerifier.verifyFileDigestConstantTime(path,"?".repeat(64)))
            var finished = false
            val job = launch {
                cancel()
                Sha256StreamVerifier.computeHex(path)
                finished = true
            }
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(finished)
        } finally {
            dir.deleteRecursively()
        }
    }
}
