package com.visionassistant.infrastructure.android.delivery.transport

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DownloadTransferTest {
    @Test
    fun transferPolicyCentralizesDefaultsAndValidatesBounds() {
        val policy = DownloadTransferPolicy()
        assertEquals(4, policy.chunkCount)
        assertEquals(16L * 1024 * 1024, policy.minParallelFileBytes)
        assertEquals(256 * 1024, policy.bufferBytes)
        assertEquals(3, policy.maxConcurrentFiles)
        assertEquals(5, policy.maxAttempts)
        assertEquals(500L, policy.retryBackoffMs)
        assertEquals(15_000, policy.connectTimeoutMs)
        assertEquals(60_000, policy.readTimeoutMs)
        assertEquals(10L * 60_000L, policy.redirectCacheTtlMs)
        assertEquals(6, policy.maxRedirects)
        assertEquals(30L * 60_000L, policy.wakeLockTimeoutMs)
        assertEquals(1_000L, policy.networkRecheckMs)

        listOf(
            { DownloadTransferPolicy(chunkCount = 0) },
            { DownloadTransferPolicy(chunkCount = 9) },
            { DownloadTransferPolicy(minParallelFileBytes = 0L) },
            { DownloadTransferPolicy(bufferBytes = 1024) },
            { DownloadTransferPolicy(maxConcurrentFiles = 0) },
            { DownloadTransferPolicy(maxAttempts = 0) },
            { DownloadTransferPolicy(retryBackoffMs = -1L) },
            { DownloadTransferPolicy(connectTimeoutMs = 0) },
            { DownloadTransferPolicy(readTimeoutMs = 0) },
            { DownloadTransferPolicy(redirectCacheTtlMs = -1L) },
            { DownloadTransferPolicy(maxRedirects = -1) },
            { DownloadTransferPolicy(wakeLockTimeoutMs = 0L) },
            { DownloadTransferPolicy(networkRecheckMs = 0L) },
        ).forEach { invalid ->
            try {
                invalid()
                fail("Expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun multiConnectionRangeDownloadsAllChunksConcurrentlyAndSendsIdentityEncoding() = runBlocking {
        val payload = ByteArray(1_048_579) { (it * 31 + it / 97).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 256L * 1024L,
            bufferBytes = 32 * 1024,
        )

        val concurrentBarrier = CountDownLatch(policy.chunkCount)
        val activeConnections = AtomicInteger(0)
        val maxConcurrentConnections = AtomicInteger(0)
        val observedRanges = mutableListOf<String>()
        val observedEncodings = mutableListOf<String?>()

        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/model.gguf") { ex ->
            val encoding = ex.requestHeaders.getFirst("Accept-Encoding")
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            synchronized(observedRanges) {
                observedEncodings += encoding
                if (rangeHdr != null) observedRanges += rangeHdr
            }
            val nowActive = activeConnections.incrementAndGet()
            maxConcurrentConnections.updateAndGet { maxOf(it, nowActive) }
            concurrentBarrier.countDown()
            assertTrue("Expected all ${policy.chunkCount} Range requests simultaneously",
                concurrentBarrier.await(5, TimeUnit.SECONDS))

            try {
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr.orEmpty())
                if (match == null) {
                    ex.sendResponseHeaders(400, -1)
                    return@createContext
                }
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt()
                val slice = payload.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } finally {
                activeConnections.decrementAndGet()
                ex.close()
            }
        }
        server.start()

        val tmp = createTempDirectory("va_parallel_range_").toFile()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val source = ReleaseHttpClient(policy, allowLoopback = true)
            val transfer = ReleaseTransfer(policy, source)
            val dest = File(tmp, "model.gguf")
            val progressSamples = mutableListOf<Long>()
            transfer.download("$baseUrl/model.gguf", dest, payload.size.toLong(), sha) { done, total ->
                assertEquals(payload.size.toLong(), total)
                progressSamples += done
            }

            assertEquals(policy.chunkCount, maxConcurrentConnections.get())
            assertEquals(policy.chunkCount, observedRanges.size)
            assertTrue(observedEncodings.all { it == "identity" })
            assertArrayEquals(payload, dest.readBytes())
            assertFalse(File(tmp, "model.gguf.part").exists())
            assertFalse(File(tmp, "model.gguf.part.chunks").exists())
            assertEquals(payload.size.toLong(), progressSamples.last())
            assertEquals(progressSamples.sorted(), progressSamples)
        } finally {
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun midTransferDisconnectResumesOnlyUnfinishedChunksFromSidecar() = runBlocking {
        val payload = ByteArray(600_000) { (it * 13 + 7).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 200_000L,
            bufferBytes = 16 * 1024,
            maxAttempts = 1,
        )

        val requestRanges = mutableListOf<String>()
        val failThirdChunkOnce = AtomicInteger(1)
        val threeChunksReceived = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/shard.bin") { ex ->
            val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
            synchronized(requestRanges) { requestRanges += rangeHdr }
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr)
            if (match == null) {
                ex.sendResponseHeaders(400, -1)
                ex.close()
                return@createContext
            }
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")

            // Chunk 2 (start == 300_000) drops mid-stream after chunks 0, 1, 3 are fully received by client.
            if (start == 300_000 && failThirdChunkOnce.getAndDecrement() > 0) {
                assertTrue(threeChunksReceived.await(5, TimeUnit.SECONDS))
                val truncatedLen = slice.size / 2
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { out ->
                    out.write(slice, 0, truncatedLen)
                    out.flush()
                }
                ex.close()
                return@createContext
            }

            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        server.start()

        val tmp = createTempDirectory("va_chunk_resume_").toFile()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val source = ReleaseHttpClient(policy, allowLoopback = true)
            val transfer = ReleaseTransfer(policy, source)
            val dest = File(tmp, "shard.bin")
            val part = File(tmp, "shard.bin.part")
            val chunks = File(tmp, "shard.bin.part.chunks")

            try {
                transfer.download("$baseUrl/shard.bin", dest, payload.size.toLong(), sha) { done, _ ->
                    if (done >= 450_000L) {
                        threeChunksReceived.countDown()
                    }
                }
                fail("Expected IOException from truncated chunk")
            } catch (_: IOException) {
            }

            assertFalse(dest.exists())
            assertTrue(part.isFile)
            assertTrue(chunks.isFile)
            assertEquals(4, requestRanges.size)

            requestRanges.clear()
            transfer.download("$baseUrl/shard.bin", dest, payload.size.toLong(), sha) { _, _ -> }

            // Only the interrupted chunk's remaining suffix should be requested on resume!
            assertEquals(1, requestRanges.size)
            assertEquals("bytes=375000-449999", requestRanges.single())
            assertArrayEquals(payload, dest.readBytes())
            assertFalse(part.exists())
            assertFalse(chunks.exists())
        } finally {
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToSingleStreamWhenServerReturns200OrOmitsContentRange() = runBlocking {
        val payload = ByteArray(512_000) { (it * 7 + 3).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 128_000L,
            bufferBytes = 32 * 1024,
        )

        for (mode in listOf("200_ok", "206_no_content_range")) {
            val sawUnrangedFallback = AtomicInteger(0)
            val executor = Executors.newCachedThreadPool()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.executor = executor
            server.createContext("/fallback.bin") { ex ->
                val rangeHdr = ex.requestHeaders.getFirst("Range")
                if (rangeHdr == null) {
                    sawUnrangedFallback.incrementAndGet()
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                } else if (mode == "200_ok") {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                } else {
                    // 206 without Content-Range triggers fallback
                    ex.sendResponseHeaders(206, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
                ex.close()
            }
            server.start()

            val tmp = createTempDirectory("va_fallback_").toFile()
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val source = ReleaseHttpClient(policy, allowLoopback = true)
                val transfer = ReleaseTransfer(policy, source)
                val dest = File(tmp, "fallback.bin")
                transfer.download("$baseUrl/fallback.bin", dest, payload.size.toLong(), sha) { _, _ -> }

                assertTrue("Expected single-stream fallback request for $mode", sawUnrangedFallback.get() >= 1)
                assertArrayEquals(payload, dest.readBytes())
                assertFalse(File(tmp, "fallback.bin.part").exists())
                assertFalse(File(tmp, "fallback.bin.part.chunks").exists())
            } finally {
                server.stop(0)
                executor.shutdownNow()
                tmp.deleteRecursively()
            }
        }
    }

    @Test
    fun preallocatedPartWithoutChunksSidecarRecoversIntoParallelChunking() = runBlocking {
        val payload = ByteArray(1_048_579) { (it * 29 + 11).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 256L * 1024L,
            bufferBytes = 32 * 1024,
        )

        val observedRanges = mutableListOf<String>()
        val concurrentBarrier = CountDownLatch(policy.chunkCount)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/prealloc.gguf") { ex ->
            val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
            synchronized(observedRanges) { observedRanges += rangeHdr }
            concurrentBarrier.countDown()
            assertTrue(concurrentBarrier.await(5, TimeUnit.SECONDS))

            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr)
            if (match == null) {
                ex.sendResponseHeaders(400, -1)
                ex.close()
                return@createContext
            }
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        server.start()

        val tmp = createTempDirectory("va_prealloc_recovery_").toFile()
        try {
            val dest = File(tmp, "prealloc.gguf")
            val part = File(tmp, "prealloc.gguf.part")
            val chunksFile = File(tmp, "prealloc.gguf.part.chunks")
            // Simulate crash right after pre-allocating .part before .part.chunks was created.
            RandomAccessFile(part, "rw").use { it.setLength(payload.size.toLong()) }
            assertFalse(chunksFile.exists())

            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val source = ReleaseHttpClient(policy, allowLoopback = true)
            val transfer = ReleaseTransfer(policy, source)
            transfer.download("$baseUrl/prealloc.gguf", dest, payload.size.toLong(), sha) { _, _ -> }

            assertEquals(policy.chunkCount, observedRanges.size)
            assertArrayEquals(payload, dest.readBytes())
            assertFalse(part.exists())
            assertFalse(chunksFile.exists())
        } finally {
            server.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun singleStreamCancellationImmediatelyDisconnectsBlockedConnection() = runBlocking {
        val readEntered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val payloadSize = 64_000L
        val sha = "a".repeat(64)

        val blockingConn = object : HttpURLConnection(URI("https://example.invalid/small.bin").toURL()) {
            override fun connect() {}
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun disconnect() {
                disconnected.countDown()
            }
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    readEntered.countDown()
                    if (!disconnected.await(10, TimeUnit.SECONDS)) return -1
                    throw IOException("Socket closed on disconnect")
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    readEntered.countDown()
                    if (!disconnected.await(10, TimeUnit.SECONDS)) return -1
                    throw IOException("Socket closed on disconnect")
                }
            }
        }

        val tmp = createTempDirectory("va_single_cancel_").toFile()
        try {
            val transfer = ReleaseTransfer(
                DownloadTransferPolicy(minParallelFileBytes = 1024L * 1024L, maxAttempts = 1)
            ) { _, _, _ -> blockingConn }
            val dest = File(tmp, "small.bin")
            val job = launch(Dispatchers.IO) {
                transfer.download("https://example.invalid/small.bin", dest, payloadSize, sha) { _, _ -> }
            }
            assertTrue("Expected single-stream read to start", readEntered.await(5, TimeUnit.SECONDS))
            job.cancel()
            assertTrue("Expected immediate disconnect() on coroutine cancel", disconnected.await(2, TimeUnit.SECONDS))
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(dest.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
