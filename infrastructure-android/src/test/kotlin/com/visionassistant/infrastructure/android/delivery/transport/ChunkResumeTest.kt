package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChunkResumeTest {
    @get:Rule val temp = TemporaryFolder()
    private val policy = DownloadTransferPolicy(chunkCount = 2, minParallelFileBytes = 1L, retryBackoffMs = 0)
    private val bytes = ByteArray(72) { (it + 1).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private val ranges = Collections.synchronizedList(mutableListOf<LongRange>())
    private val progress = mutableListOf<Long>()

    private fun resume(count: Int, prefix: Int = 0, rejectStart: Long? = null) = runBlocking {
        val dest = File(temp.root, "model.bin")
        val part = File(temp.root, "model.bin.part")
        val sidecar = File(temp.root, "model.bin.part.chunks")
        val interval = bytes.size / count
        part.writeBytes(ByteArray(bytes.size) { if (it % interval < prefix) bytes[it] else 0 })
        val rangesJson = (0 until count).joinToString { index ->
            val start = interval * index
            """{"index":$index,"start":$start,"end":${start + interval - 1},"completed":$prefix}"""
        }
        sidecar.writeText(
            """{"expectedSize":${bytes.size},"expectedSha256Hex":"$digest","chunkCount":$count,"chunks":[$rangesJson]}""",
        )
        val transfer = ReleaseTransfer(policy) { url, from, to ->
            val start = requireNotNull(from)
            val end = requireNotNull(to)
            ranges.add(start..end)
            object : HttpURLConnection(URI(url).toURL()) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = if (start == rejectStart) 416 else HTTP_PARTIAL
                override fun getHeaderField(name: String): String? =
                    if (name == "Content-Range") "bytes $start-$end/${bytes.size}" else null
                override fun getInputStream() = bytes.inputStream(start.toInt(), (end - start + 1).toInt())
            }
        }
        transfer.download("https://example.invalid/model.bin", dest, bytes.size.toLong(), digest) { value, size ->
            assertEquals(bytes.size.toLong(), size)
            progress += value
        }
        assertArrayEquals(bytes, dest.readBytes())
        assertFalse(part.exists())
        assertFalse(sidecar.exists())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(bytes.size.toLong(), progress.last())
    }

    @Test fun aSidecarOutsideTheSupportedRangeLimitCannotScheduleExtraRequests() {
        resume(count = DownloadTransferPolicy.MAX_CHUNK_COUNT + 1)
        assertEquals(listOf(0L..35L, 36L..71L), ranges.sortedBy { it.first })
    }

    @Test fun interruptedOlderLayoutResumesOnlyItsMissingSuffixes() {
        resume(count = 4, prefix = 15)
        assertEquals(listOf(15L..17L, 33L..35L, 51L..53L, 69L..71L), ranges.sortedBy { it.first })
        assertEquals(60L, progress.first())
    }

    @Test fun rangeRejectionResetsOnlyThatOffsetAndPreservesMonotonicProgress() {
        resume(count = 2, prefix = 12, rejectStart = 12L)
        assertEquals(listOf(0L..35L, 12L..35L, 48L..71L), ranges.sortedBy { it.first })
        assertEquals(24L, progress.first())
    }

    @Test fun delayedCheckpointCannotBlockProgressOrOverwriteANewerOffset() {
        val inWrite = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val snapshots = mutableListOf<List<Long>>()
        val writer = ChunkProgress(
            ChunkManifest.create(bytes.size.toLong(), digest, policy.chunkCount),
            publish = { state ->
                snapshots += state.chunks.map { it.completed }
                if (snapshots.size == 1) {
                    inWrite.countDown()
                    assertTrue(finishWrite.await(10, TimeUnit.SECONDS))
                }
            },
            onChunk = { done, _ -> progress += done },
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            writer.record(0, 12)
            val first = pool.submit { writer.checkpoint() }
            assertTrue(inWrite.await(5, TimeUnit.SECONDS))
            val second = pool.submit {
                writer.record(1, 24)
                writer.report()
            }
            second.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(36L), progress)
            val last = pool.submit { writer.checkpoint() }
            finishWrite.countDown()
            first.get(5, TimeUnit.SECONDS)
            last.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(listOf(12L, 0L), listOf(12L, 24L)), snapshots)
        } finally {
            finishWrite.countDown()
            pool.shutdownNow()
        }
    }
}
