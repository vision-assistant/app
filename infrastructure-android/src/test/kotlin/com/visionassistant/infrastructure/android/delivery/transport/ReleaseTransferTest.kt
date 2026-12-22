package com.visionassistant.infrastructure.android.delivery.transport

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ReleaseTransferTest {
    private val payload = ByteArray(300_017) { (it * 17 + it / 117).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    private val size = payload.size.toLong()
    private val prefix = 19_241
    private val target = "model.gguf"
    private val virtual = "https://example.invalid/model"

    private inner class Response(
        private val from: Int = 0,
        private val status: Int = if (from == 0) 200 else 206,
        private val data: ByteArray = payload.copyOfRange(from, payload.size),
        private val range: String = "bytes $from-${payload.lastIndex}/$size",
    ) : HttpURLConnection(URL(virtual)) {
        var closed = false
        override fun disconnect() { closed = true }
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String) = if (name == "Content-Range") range else null
        override fun getInputStream(): InputStream = ByteArrayInputStream(data)
    }

    private fun exercise(block: suspend (File, File) -> Unit) = runTest {
        val folder = createTempDirectory("va-transfer-").toFile()
        try {
            block(File(folder, target), File(folder, "$target.part"))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun lostConnectionBeforeHeadersThenShortBodyResumesOnlyMissingBytes() = exercise { dest, part ->
        val offsets = mutableListOf<Long?>()
        val responses = mutableListOf<Response>()
        val engine = ReleaseTransfer { _, offset ->
            offsets.add(offset)
            when (offsets.size) {
                1 -> throw IOException("Connection interrupted before headers")
                2 -> Response(data = payload.copyOf(prefix))
                else -> Response(from = requireNotNull(offset).toInt())
            }.also { responses += it }
        }
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertEquals(listOf(null, null, prefix.toLong()), offsets)
        assertTrue(responses.all { it.closed })
        assertArrayEquals(payload, dest.readBytes())
        assertFalse(part.exists())
    }

    @Test fun serverIgnoringRangeReplacesRatherThanAppends() = exercise { dest, part ->
        part.writeBytes(ByteArray(prefix))
        val engine = ReleaseTransfer { _, offset ->
            assertEquals(prefix.toLong(), offset)
            Response()
        }
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertTrue(Sha256StreamVerifier.verifyFileDigestConstantTime(dest, sha))
        assertFalse(part.exists())
    }

    @Test fun cancelDuringReadKeepsPrefixAndRestartsWithoutDuplicatingIt() = exercise { dest, part ->
        var calls = 0
        val engine = ReleaseTransfer { _, offset ->
            calls++
            Response(from = offset?.toInt() ?: 0)
        }
        try {
            engine.download(virtual, dest, size, sha) { done, _ ->
                if (done >= prefix) throw CancellationException("background")
            }
            fail("resume expected")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
        assertTrue(part.length() in 1 until size)
        assertFalse(dest.exists())
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertEquals(2, calls)
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun badPrefixWrongOffsetExcessAndBadDigestCannotPublish() = exercise { dest, part ->
        File(dest.parentFile, "other.bin").writeBytes(payload)
        for (case in 0..3) {
            if (case <= 1) part.writeBytes(ByteArray(prefix))
            val invalid = ReleaseTransfer { _, _ -> when (case) {
                0 -> Response(from = prefix)
                1 -> Response(from = prefix + 1)
                2 -> Response(data = payload + byteArrayOf(1))
                else -> Response(data = payload.copyOf().apply { this[lastIndex]++ })
            } }
            try {
                invalid.download(virtual, dest, size, sha) { _, _ -> }
                fail("unverified case $case")
            } catch (_: DigestMismatchException) { }
            assertFalse(dest.exists())
            assertFalse(part.exists())
            assertArrayEquals(payload, File(dest.parentFile, "other.bin").readBytes())
        }
    }

    @Test fun rejectedRangeRestartsOnceAndMissingReleaseDoesNotRetry() = exercise { dest, part ->
        part.writeBytes(payload.copyOf(prefix))
        val offsets = mutableListOf<Long?>()
        val engine = ReleaseTransfer { _, offset ->
            offsets.add(offset)
            if (offset != null) Response(status = 416) else Response()
        }
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertEquals(listOf(prefix.toLong(),null), offsets)
        assertArrayEquals(payload, dest.readBytes())
        var attempts = 0
        val absent = ReleaseTransfer { _, _ -> attempts++; Response(status = 404) }
        try {
            absent.download(virtual, File(dest.parentFile, "other.gguf"), size, sha) { _, _ -> }
            fail("404 must stop")
        } catch (err: HttpStatusException) { assertEquals(404,err.code) }
        assertEquals(1, attempts)
    }

    @Test fun completedFilesRevalidateOfflineAndObsoletePartialDoesNotPoisonSeal() = exercise { dest, part ->
        val engine = ReleaseTransfer { _, _ -> error("No network request expected") }
        part.writeBytes(payload)
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertArrayEquals(payload, dest.readBytes())
        part.writeBytes(payload.copyOf(prefix))
        engine.download(virtual, dest, size, sha) { _, _ -> }
        assertFalse(part.exists())
        assertArrayEquals(payload, dest.readBytes())
    }
}
