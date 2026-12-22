package com.visionassistant.infrastructure.android.delivery.transport

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseHttpClientTest {
    @Test
    fun productionTransportRejectsTheLocalChannelBeforeAnyConnection() {
        val client = ReleaseHttpClient(DownloadTransferPolicy())
        assertThrows(IllegalArgumentException::class.java) {
            client.open("http://127.0.0.1/channels/stable.json", null, null)
        }
    }

    @Test
    fun cachesRedirectTargetAndRefreshesOn403And410AndTtlExpiry() {
        val originHits = AtomicInteger(0)
        val cdnV1Hits = AtomicInteger(0)
        val cdnV2Hits = AtomicInteger(0)
        val cdnV3Hits = AtomicInteger(0)
        val cdnV1Status = AtomicInteger(200)
        val cdnV2Status = AtomicInteger(200)
        val clock = AtomicLong(1_000L)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/origin/model.bin") { ex ->
            val hit = originHits.incrementAndGet()
            val target = when (hit) {
                1 -> "/cdn/v1/model.bin"
                2 -> "/cdn/v2/model.bin"
                else -> "/cdn/v3/model.bin"
            }
            val code = if (hit == 1) 302 else 307
            ex.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}$target")
            ex.sendResponseHeaders(code, -1)
            ex.close()
        }
        server.createContext("/cdn/v1/model.bin") { ex ->
            cdnV1Hits.incrementAndGet()
            val st = cdnV1Status.get()
            if (st == 200) {
                val body = "v1".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                ex.sendResponseHeaders(st, -1)
            }
            ex.close()
        }
        server.createContext("/cdn/v2/model.bin") { ex ->
            cdnV2Hits.incrementAndGet()
            val st = cdnV2Status.get()
            if (st == 200) {
                val body = "v2".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                ex.sendResponseHeaders(st, -1)
            }
            ex.close()
        }
        server.createContext("/cdn/v3/model.bin") { ex ->
            cdnV3Hits.incrementAndGet()
            val body = "v3".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()

        try {
            val policy = DownloadTransferPolicy(redirectCacheTtlMs = 5_000L)
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val source = ReleaseHttpClient(
                allowLoopback = true,
                policy = policy,
                clockMs = { clock.get() },
            )
            val originUrl = "$baseUrl/origin/model.bin"

            // 1. Initial call resolves 302 -> /cdn/v1 and caches it.
            source.open(originUrl, null, null).let { conn ->
                assertEquals(200, conn.responseCode)
                assertEquals("v1", conn.inputStream.readBytes().toString(Charsets.UTF_8))
                conn.disconnect()
            }
            assertEquals(1, originHits.get())
            assertEquals(1, cdnV1Hits.get())

            // 2. Second call uses cached /cdn/v1 directly without hitting /origin.
            source.open(originUrl, null, null).let { conn ->
                assertEquals(200, conn.responseCode)
                assertEquals("v1", conn.inputStream.readBytes().toString(Charsets.UTF_8))
                conn.disconnect()
            }
            assertEquals(1, originHits.get())
            assertEquals(2, cdnV1Hits.get())

            // 3. Cached /cdn/v1 returns 403 -> evicts cache and re-resolves /origin -> /cdn/v2.
            cdnV1Status.set(403)
            source.open(originUrl, null, null).let { conn ->
                assertEquals(200, conn.responseCode)
                assertEquals("v2", conn.inputStream.readBytes().toString(Charsets.UTF_8))
                conn.disconnect()
            }
            assertEquals(2, originHits.get())
            assertEquals(3, cdnV1Hits.get())
            assertEquals(1, cdnV2Hits.get())

            // 4. Cached /cdn/v2 returns 410 -> evicts cache and re-resolves /origin -> /cdn/v3.
            cdnV2Status.set(410)
            source.open(originUrl, null, null).let { conn ->
                assertEquals(200, conn.responseCode)
                assertEquals("v3", conn.inputStream.readBytes().toString(Charsets.UTF_8))
                conn.disconnect()
            }
            assertEquals(3, originHits.get())
            assertEquals(2, cdnV2Hits.get())
            assertEquals(1, cdnV3Hits.get())

            // 5. After TTL expires, origin is resolved again cleanly.
            clock.addAndGet(6_000L)
            source.open(originUrl, null, null).let { conn ->
                assertEquals(200, conn.responseCode)
                conn.disconnect()
            }
            assertEquals(4, originHits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun parallelRangeChunksFollow302RedirectToCdnHostWithoutLeakingAuthHeaders() = runBlocking {
        val payload = ByteArray(1_048_579) { (it * 19 + 5).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 256L * 1024L,
            bufferBytes = 32 * 1024,
        )

        val originHits = AtomicInteger(0)
        val cdnHits = AtomicInteger(0)
        val cdnSawAuthHeader = AtomicInteger(0)
        val cdnRanges = mutableListOf<String>()
        val cdnEncodings = mutableListOf<String?>()

        val executor = Executors.newCachedThreadPool()
        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdnServer.executor = executor
        cdnServer.createContext("/cas-bridge/token-v1/model.gguf") { ex ->
            cdnHits.incrementAndGet()
            if (ex.requestHeaders.containsKey("Authorization") || ex.requestHeaders.containsKey("Cookie")) {
                cdnSawAuthHeader.incrementAndGet()
            }
            val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
            val encoding = ex.requestHeaders.getFirst("Accept-Encoding")
            synchronized(cdnRanges) {
                cdnRanges += rangeHdr
                cdnEncodings += encoding
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(rangeHdr)
            if (match == null) {
                ex.sendResponseHeaders(400, -1)
                ex.close()
                return@createContext
            }
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            val slice = payload.copyOfRange(start, end + 1)
            // Also verify case-insensitive Content-Range ("Bytes ...") compliance.
            ex.responseHeaders.add("Content-Range", "Bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        cdnServer.start()

        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        originServer.executor = executor
        originServer.createContext("/resolve/model.gguf") { ex ->
            originHits.incrementAndGet()
            ex.responseHeaders.add(
                "Location",
                "http://127.0.0.1:${cdnServer.address.port}/cas-bridge/token-v1/model.gguf",
            )
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        originServer.start()

        val tmp = createTempDirectory("va_302_range_cdn_").toFile()
        try {
            val originBase = "http://127.0.0.1:${originServer.address.port}"
            val source = ReleaseHttpClient(policy, allowLoopback = true)
            val transfer = ReleaseTransfer(policy, source)
            val dest = File(tmp, "model.gguf")
            transfer.download("$originBase/resolve/model.gguf", dest, payload.size.toLong(), sha) { _, _ -> }

            assertEquals(4, cdnHits.get())
            assertEquals(4, cdnRanges.size)
            assertEquals(0, cdnSawAuthHeader.get())
            assertTrue(cdnEncodings.all { it == "identity" })
            assertArrayEquals(payload, dest.readBytes())

            // Verify redirect cache hits CDN directly without re-hitting origin on next Range request.
            val originBeforeSecond = originHits.get()
            source.open("$originBase/resolve/model.gguf", 0L, 1023L).let { conn ->
                assertEquals(206, conn.responseCode)
                conn.inputStream.readBytes()
                conn.disconnect()
            }
            assertEquals(originBeforeSecond, originHits.get())
            assertEquals(5, cdnHits.get())
        } finally {
            originServer.stop(0)
            cdnServer.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun midTransferExpired403And410RedirectReResolvesAndResumesChunksCleanly() = runBlocking {
        val payload = ByteArray(600_000) { (it * 23 + 9).toByte() }
        val sha = sha256Hex(payload)
        val policy = DownloadTransferPolicy(
            chunkCount = 4,
            minParallelFileBytes = 200_000L,
            bufferBytes = 16 * 1024,
            maxAttempts = 2,
            retryBackoffMs = 10L,
        )

        val activeCdn = AtomicInteger(1)
        val cdn1ExpiredStatus = AtomicInteger(200) // 200 means serve; 403/410 means expired
        val originHits = AtomicInteger(0)
        val cdn2Ranges = mutableListOf<String>()
        val threeChunksReceived = CountDownLatch(1)
        val failChunk2Once = AtomicInteger(1)

        val executor = Executors.newCachedThreadPool()
        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdnServer.executor = executor
        cdnServer.createContext("/cdn/v1/model.bin") { ex ->
            val expired = cdn1ExpiredStatus.get()
            if (expired != 200) {
                ex.sendResponseHeaders(expired, -1)
                ex.close()
                return@createContext
            }
            val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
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

            if (start == 300_000 && failChunk2Once.getAndDecrement() > 0) {
                assertTrue(threeChunksReceived.await(5, TimeUnit.SECONDS))
                // Expire CDN v1 right as chunk 2 drops mid-stream, so retry hits 403 -> origin -> CDN v2.
                cdn1ExpiredStatus.set(403)
                activeCdn.set(2)
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { out ->
                    out.write(slice, 0, slice.size / 2)
                    out.flush()
                }
                ex.close()
                return@createContext
            }

            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        cdnServer.createContext("/cdn/v2/model.bin") { ex ->
            val rangeHdr = ex.requestHeaders.getFirst("Range").orEmpty()
            synchronized(cdn2Ranges) { cdn2Ranges += rangeHdr }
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
        cdnServer.start()

        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        originServer.executor = executor
        originServer.createContext("/resolve/model.bin") { ex ->
            originHits.incrementAndGet()
            val path = if (activeCdn.get() == 1) "/cdn/v1/model.bin" else "/cdn/v2/model.bin"
            ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}$path")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        originServer.start()

        val tmp = createTempDirectory("va_expired_302_resume_").toFile()
        try {
            val originBase = "http://127.0.0.1:${originServer.address.port}"
            val source = ReleaseHttpClient(policy, allowLoopback = true)
            val transfer = ReleaseTransfer(policy, source)
            val dest = File(tmp, "model.bin")
            transfer.download("$originBase/resolve/model.bin", dest, payload.size.toLong(), sha) { done, _ ->
                if (done >= 450_000L) {
                    threeChunksReceived.countDown()
                }
            }

            assertArrayEquals(payload, dest.readBytes())
            assertTrue("Expected origin re-resolution after 403", originHits.get() >= 2)
            assertEquals(listOf("bytes=375000-449999"), cdn2Ranges)
            assertFalse(File(tmp, "model.bin.part").exists())
            assertFalse(File(tmp, "model.bin.part.chunks").exists())
        } finally {
            originServer.stop(0)
            cdnServer.stop(0)
            executor.shutdownNow()
            tmp.deleteRecursively()
        }
    }
}
