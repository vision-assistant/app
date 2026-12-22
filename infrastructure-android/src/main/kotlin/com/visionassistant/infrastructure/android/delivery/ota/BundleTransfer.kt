package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Bounded per bundle by [DownloadTransferPolicy.maxConcurrentFiles]. Regular assets (including
 * embedded copies) have disjoint destinations and transfer concurrently largest-first, while
 * tarballs can unpack into the same staging tree and execute sequentially in their original order
 * without throttling independent files down to a single stream.
 */
internal object BundleTransfer {
    suspend fun run(
        tasks: List<StagedDownloadTask>,
        progress: (Long, Long) -> Unit,
        policy: DownloadTransferPolicy = DownloadTransferPolicy(),
        transfer: suspend (StagedDownloadTask, (Long, Long) -> Unit) -> Unit,
    ): Long = coroutineScope {
        val separate = tasks.filterNot { it.isTarGz }
        val names = separate.map { it.relativeDestPath }.toSet()
        require(names.size == separate.size && names.none { "$it.part" in names })
        require(tasks.all { it.expectedSizeBytes > 0L })

        val monitor = Progress(tasks, progress)
        if (tasks.isEmpty()) return@coroutineScope monitor.total

        val tarIndices = tasks.indices.filter { tasks[it].isTarGz }
        val independentIndices = tasks.indices
            .filterNot { tasks[it].isTarGz }
            .sortedByDescending { tasks[it].expectedSizeBytes }

        val streamPermits = Semaphore(policy.maxConcurrentFiles)

        suspend fun executeTask(index: Int) {
            val task = tasks[index]
            val owner = currentCoroutineContext()
            streamPermits.withPermit {
                owner.ensureActive()
                transfer(task) { prepared, expected ->
                    owner.ensureActive()
                    require(expected == task.expectedSizeBytes)
                    monitor.accept(index, prepared)
                }
                owner.ensureActive()
                monitor.accept(index, task.expectedSizeBytes)
            }
        }

        if (tarIndices.isNotEmpty()) {
            launch {
                for (index in tarIndices) {
                    currentCoroutineContext().ensureActive()
                    executeTask(index)
                }
            }
        }

        if (independentIndices.isNotEmpty()) {
            val next = AtomicInteger()
            val workerCount = minOf(independentIndices.size, policy.maxConcurrentFiles)
            repeat(workerCount) {
                launch {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val slot = next.getAndIncrement()
                        val index = independentIndices.getOrNull(slot) ?: break
                        executeTask(index)
                    }
                }
            }
        }

        monitor.total
    }

    /** Serialize the owner's network check and percentage callback even on different I/O threads. */
    private class Progress(
        private val tasks: List<StagedDownloadTask>,
        private val notify: (Long, Long) -> Unit,
    ) {
        val total = tasks.filterNot { it.embedded }.sumOf { it.expectedSizeBytes }
        private val prepared = LongArray(tasks.size)
        private var sum = 0L

        @Synchronized fun accept(index: Int, bytes: Long) {
            val task = tasks[index]
            require(bytes in 0..task.expectedSizeBytes)
            if (task.embedded) return
            // A server may answer a resume request with 200. Count the retained prefix only once.
            val delta = (bytes - prepared[index]).coerceAtLeast(0L)
            prepared[index] += delta
            sum += delta
            notify(sum, total)
        }
    }
}
