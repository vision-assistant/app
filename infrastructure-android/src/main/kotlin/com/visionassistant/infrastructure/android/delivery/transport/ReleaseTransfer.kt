package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

/**
 * The caller chooses and validates the release URL. This class owns a single resumable file:
 * - Files >= [DownloadTransferPolicy.minParallelFileBytes] use [DownloadTransferPolicy.chunkCount]
 *   concurrent HTTP Range connections via [ChunkedRangeTransfer].
 * - Automatically falls back to single-stream download when the file is smaller than the threshold
 *   or when the server responds with `200 OK` instead of `206 Partial Content`.
 * - Verifies SHA-256 before atomic publication to [destFile].
 */
internal class ReleaseTransfer(
    private val policy: DownloadTransferPolicy = DownloadTransferPolicy(),
    private val connectRange: RangeConnector,
) {
    constructor(
        connect: (String, Long?) -> HttpURLConnection,
    ) : this(DownloadTransferPolicy(), RangeConnector { url, start, _ -> connect(url, start) })

    private val json = Json { ignoreUnknownKeys = true }
    private val parallel = ChunkedRangeTransfer(policy, connectRange, json)

    suspend fun download(
        urlStr: String,
        destFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        onChunk: (Long, Long) -> Unit,
    ) {
        require(expectedSize > 0 && expectedSha256Hex.length == TransferRetryHelper.SHA256_HEX_LENGTH)
        val part = File(destFile.parentFile, "${destFile.name}.part")
        val chunksFile = File(destFile.parentFile, "${destFile.name}.part.chunks")

        if (TransferRetryHelper.isCompleteFile(destFile, expectedSize, expectedSha256Hex, policy.bufferBytes)) {
            Files.deleteIfExists(part.toPath())
            Files.deleteIfExists(chunksFile.toPath())
            onChunk(expectedSize, expectedSize)
            return
        }
        // Unlink rather than truncate an existing destination, since it may be a hard link.
        if (destFile.exists()) Files.delete(destFile.toPath())
        part.parentFile?.mkdirs()

        val allowParallel = expectedSize >= policy.minParallelFileBytes && policy.chunkCount > 1
        val hasSingleStreamPrefix = part.exists() && !chunksFile.exists() && part.length() in 1L until expectedSize

        if (allowParallel && !hasSingleStreamPrefix) {
            try {
                parallel.downloadParallel(urlStr, destFile, part, chunksFile, expectedSize, expectedSha256Hex, onChunk)
                return
            } catch (_: RangeUnsupportedException) {
                Files.deleteIfExists(chunksFile.toPath())
                Files.deleteIfExists(part.toPath())
            }
        }

        downloadSingleStream(urlStr, destFile, part, chunksFile, expectedSize, expectedSha256Hex, onChunk)
    }

    private suspend fun downloadSingleStream(
        urlStr: String,
        destFile: File,
        part: File,
        chunksFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        onChunk: (Long, Long) -> Unit,
    ) {
        Files.deleteIfExists(chunksFile.toPath())
        for (attempt in 1..policy.maxAttempts) {
            currentCoroutineContext().ensureActive()
            if (TransferRetryHelper.isCompleteFile(part, expectedSize, expectedSha256Hex, policy.bufferBytes)) {
                TransferRetryHelper.moveReplacingAtomically(part, destFile)
                onChunk(expectedSize, expectedSize)
                return
            }
            if (part.length() >= expectedSize) Files.deleteIfExists(part.toPath())
            val start = part.length()
            val ioWriteLock = Any()
            val activeConn = AtomicReference<HttpURLConnection?>()
            val activeStream = AtomicReference<InputStream?>()
            try {
                val freshDigest = TransferRetryHelper.runCancellableBlocking(
                    ioLock = ioWriteLock,
                    onAbort = {
                        runCatching { activeStream.get()?.close() }
                        runCatching { activeConn.get()?.disconnect() }
                    },
                ) { isAborted ->
                    val conn = connectRange.open(urlStr, start.takeIf { it > 0L }, null)
                    activeConn.set(conn)
                    try {
                        if (isAborted()) throw CancellationException("Transfer aborted")
                        receiveSingleStreamBody(conn, start, part, expectedSize, onChunk, ioWriteLock, isAborted, activeStream)
                    } finally {
                        activeStream.set(null)
                        runCatching { activeConn.getAndSet(null)?.disconnect() }
                    }
                }
                currentCoroutineContext().ensureActive()
                val valid = if (freshDigest == null) {
                    Sha256StreamVerifier.verifyFileDigestConstantTime(part, expectedSha256Hex, policy.bufferBytes)
                } else {
                    Sha256StreamVerifier.matches(freshDigest, expectedSha256Hex)
                }
                if (!valid) throw DigestMismatchException("Release file checksum mismatch")
                currentCoroutineContext().ensureActive()
                TransferRetryHelper.moveReplacingAtomically(part, destFile)
                return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (bad: DigestMismatchException) {
                Files.deleteIfExists(part.toPath())
                throw bad
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt == policy.maxAttempts) throw e
                if (e is HttpStatusException) {
                    when {
                        e.code == TransferRetryHelper.HTTP_RANGE_NOT_SATISFIABLE && start > 0L -> Files.deleteIfExists(part.toPath())
                        TransferRetryHelper.isTransientHttpError(e.code) -> Unit
                        else -> throw e
                    }
                }
                TransferRetryHelper.backoffBeforeRetry(policy, attempt)
            }
        }
    }

    private fun receiveSingleStreamBody(
        conn: HttpURLConnection,
        start: Long,
        part: File,
        size: Long,
        onChunk: (Long, Long) -> Unit,
        ioWriteLock: Any,
        isAborted: () -> Boolean,
        activeStream: AtomicReference<InputStream?>,
    ): ByteArray? {
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            throw HttpStatusException(code)
        }
        val append = code == HttpURLConnection.HTTP_PARTIAL && start > 0L
        if (code == HttpURLConnection.HTTP_PARTIAL) {
            val info = TransferRetryHelper.CONTENT_RANGE.matchEntire(conn.getHeaderField("Content-Range").orEmpty().trim())?.groupValues
            if (info == null || info[1].toLongOrNull() != start ||
                info[2].toLongOrNull() != size - 1L || info[3].toLongOrNull() != size
            ) {
                throw DigestMismatchException("Invalid range response")
            }
        }
        var written = if (append) start else 0L
        val fresh = if (append) null else MessageDigest.getInstance("SHA-256")
        val bufSize = policy.bufferBytes
        conn.inputStream.use { input ->
            activeStream.set(input)
            FileOutputStream(part, append).buffered(bufSize).use { output ->
                val buffer = ByteArray(bufSize)
                while (true) {
                    if (isAborted() || Thread.currentThread().isInterrupted) throw CancellationException("Transfer aborted")
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    synchronized(ioWriteLock) {
                        if (isAborted()) throw CancellationException("Transfer aborted")
                        if (n > size - written) throw DigestMismatchException("Unexpected file size")
                        output.write(buffer, 0, n)
                        fresh?.update(buffer, 0, n)
                        written += n
                        onChunk(written, size)
                    }
                }
                output.flush()
            }
        }
        if (written != size || part.length() != size) throw IOException("Incomplete download")
        return fresh?.digest()
    }
}
