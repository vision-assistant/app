package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

internal class HttpStatusException(val code: Int) : IOException("HTTP $code")
internal class DigestMismatchException(msg: String) : IOException(msg)

internal fun interface RangeConnector {
    fun open(urlStr: String, rangeStart: Long?, rangeEndInclusive: Long?): HttpURLConnection
}

/** Shared retry, atomic move, and cancellable blocking I/O utilities for release file transfers. */
internal object TransferRetryHelper {
    const val SHA256_HEX_LENGTH = 64
    const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private const val HTTP_REQUEST_TIMEOUT = 408
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private val HTTP_SERVER_ERROR_RANGE = 500..599
    val CONTENT_RANGE = Regex("""bytes\s+([0-9]+)-([0-9]+)/([0-9]+)""", RegexOption.IGNORE_CASE)

    private val threadIds = AtomicInteger(0)
    private val blockingIoExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "va-transfer-io-${threadIds.incrementAndGet()}").apply { isDaemon = true }
    }

    fun isTransientHttpError(code: Int): Boolean =
        code == HTTP_REQUEST_TIMEOUT || code == HTTP_TOO_MANY_REQUESTS || code in HTTP_SERVER_ERROR_RANGE

    suspend fun backoffBeforeRetry(policy: DownloadTransferPolicy, attempt: Int) {
        delay(policy.retryBackoffMs shl (attempt - 1).coerceAtMost(4))
    }

    suspend fun isCompleteFile(
        file: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        bufferBytes: Int,
    ): Boolean = file.isFile && file.length() == expectedSize &&
        Sha256StreamVerifier.verifyFileDigestConstantTime(file, expectedSha256Hex, bufferBytes)

    fun moveReplacingAtomically(source: File, dest: File) {
        try {
            Files.move(source.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    suspend fun <T> runCancellableBlocking(
        ioLock: Any,
        onAbort: () -> Unit,
        block: (isAborted: () -> Boolean) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val aborted = AtomicBoolean(false)
        val workerFuture = blockingIoExecutor.submit {
            try {
                val result = block { aborted.get() }
                if (!aborted.get() && cont.isActive) {
                    cont.resume(result)
                }
            } catch (t: Throwable) {
                if (!aborted.get() && cont.isActive) {
                    cont.resumeWithException(t)
                }
            }
        }
        cont.invokeOnCancellation {
            synchronized(ioLock) { aborted.set(true) }
            workerFuture.cancel(true)
            blockingIoExecutor.execute { runCatching { onAbort() } }
        }
    }
}
