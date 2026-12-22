package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeArchiveTest {
    private val name = "espeak-ng-data/vi_dict"
    private val payload = ByteArray(128 * 1024) { it.toByte() }

    private fun archive(): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { tar ->
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = payload.size.toLong() })
            tar.write(payload)
            tar.closeArchiveEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun aTruncatedExtractionMustNotTruncateTheActiveRuntimeThroughAHardLink() = runTest {
        val root = createTempDirectory("runtime-link").toFile()
        try {
            val active = File(root, "active/$name").apply { requireNotNull(parentFile).mkdirs(); writeBytes(payload) }
            val members = mapOf(name to InstalledFile(active.length(), Sha256StreamVerifier.computeHex(active)))
            val dir = File(root, "pending")
            val pending = File(dir, name)
            val reused = ReuseModels().stage(mapOf(name to active), members, dir, members)
            assertEquals(active.length(), reused)
            assertTrue(Files.isSameFile(active.toPath(), pending.toPath()))
            val full = archive()
            val interrupted = full.copyOf(full.size / 2)
            assertThrows(IOException::class.java) {
                RuntimeArchive.extract(interrupted.inputStream(), "runtime.tar", dir)
            }
            assertEquals("active runtime length after interrupted unpack", payload.size.toLong(), active.length())
            assertArrayEquals(payload, active.readBytes())
            RuntimeArchive.extract(full.inputStream(), "runtime.tar", dir)
            assertFalse(Files.isSameFile(active.toPath(), pending.toPath()))
            assertArrayEquals(payload, pending.readBytes())
            assertArrayEquals(payload, active.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }
}
