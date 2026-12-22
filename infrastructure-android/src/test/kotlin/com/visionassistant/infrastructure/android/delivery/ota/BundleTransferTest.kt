package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BundleTransferTest {
    private fun item(name: String, size: Long, archive: Boolean = false, embedded: Boolean = false) =
        StagedDownloadTask(name, name, size, "a".repeat(64), isTarGz = archive, embedded = embedded)

    @Test fun largestFilesStartFirstAndProgressNeverDoubleCountsRanges() = runTest {
        val policy = DownloadTransferPolicy()
        val tasks = listOf(item("x", 10), item("y", 20), item("long", 4_000_000_000), item("z", 40))
        val started = mutableListOf<String>()
        val samples = mutableListOf<Long>()
        var concurrent = 0
        var maximum = 0
        val size = BundleTransfer.run(tasks, { done, total ->
            assertEquals(4_000_000_070L, total)
            samples += done
        }, policy = policy) { task, notify ->
            started += task.remotePath
            val bytes = task.expectedSizeBytes
            concurrent++
            maximum = maxOf(maximum, concurrent)
            delay(10)
            notify(bytes / 2, bytes)
            notify(1, bytes)
            notify(bytes, bytes)
            concurrent--
        }
        assertEquals(policy.maxConcurrentFiles, maximum)
        assertEquals(listOf("long", "z", "y", "x"), started)
        assertEquals(4_000_000_070L, size)
        assertEquals(size, samples.last())
        assertEquals(samples.sorted(), samples)
    }

    @Test fun extractionKeepsOrderWhileIndependentAssetsRunConcurrentlyWithoutChargingEmbeddedBytes() = runTest {
        val tasks = listOf(
            item("arm", 11, archive = true),
            item("archive", 19, archive = true),
            item("in-apk", 99, embedded = true),
            item("index", 14),
        )
        val tarOrder = mutableListOf<String>()
        var tarBusy = false
        var active = 0
        var maxActive = 0
        val total = BundleTransfer.run(tasks, { done, size -> assertTrue(done in 0..size) }) { item, _ ->
            active++
            maxActive = maxOf(maxActive, active)
            if (item.isTarGz) {
                assertFalse(tarBusy)
                tarOrder += item.remotePath
                tarBusy = true
                delay(10)
                tarBusy = false
            } else {
                delay(10)
            }
            active--
        }
        assertEquals(44L, total)
        assertEquals(listOf("arm", "archive"), tarOrder)
        assertTrue(maxActive >= 2)
    }

    @Test fun interruptedConnectionCancelsSiblingAndNoMoreFilesBegin() = runTest {
        val start = mutableListOf<String>()
        val cancelled = AtomicBoolean()
        val cause = DeliveryInterrupted(ProvisionStatus.WIFI_REQUIRED)
        val result = runCatching {
            BundleTransfer.run(
                listOf(item("a", 10), item("b", 9), item("c", 8)),
                { _, _ -> throw cause },
                policy = DownloadTransferPolicy(maxConcurrentFiles = 2),
            ) { item, notify ->
                start += item.remotePath
                if (item.remotePath == "a") {
                    delay(1)
                    notify(3, 10)
                } else {
                    try { awaitCancellation() } finally { cancelled.set(true) }
                }
            }
        }
        assertSame(cause, result.exceptionOrNull())
        assertEquals(listOf("a", "b"), start)
        assertTrue(cancelled.get())
    }

    @Test fun duplicateAndPartialFileCollisionsFailBeforeOpeningAnything() = runTest {
        for (second in listOf("same", "same.part")) {
            var started = false
            val result = runCatching {
                BundleTransfer.run(listOf(item("same", 10), item(second, 10)), { _, _ -> }) { _, _ -> started = true }
            }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertFalse(started)
        }
    }

    @Test fun realThreadsNeverEnterTheProgressConsumerConcurrently() = runBlocking {
        val tasks = List(9) { item("model-$it", 100) }
        val active = AtomicBoolean()
        val samples = mutableListOf<Long>()
        withContext(Dispatchers.IO) {
            BundleTransfer.run(tasks, { done, _ ->
                check(active.compareAndSet(false, true))
                samples += done
                Thread.yield()
                active.set(false)
            }) { _, notify -> for (n in 1L..100L) notify(n, 100L) }
        }
        assertEquals(900L, samples.last())
        assertEquals(samples.sorted(), samples)
    }
}
