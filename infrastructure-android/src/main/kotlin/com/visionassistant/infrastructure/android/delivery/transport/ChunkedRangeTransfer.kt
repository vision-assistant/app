package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json

internal class RangeUnsupportedException : RuntimeException()

/** Concurrent HTTP 206 Range downloader with `.part.chunks` checkpoint persistence. */
internal class ChunkedRangeTransfer(
    private val policy: DownloadTransferPolicy,
    private val connectRange: RangeConnector,
    private val json: Json,
) {
    suspend fun downloadParallel(
        urlStr: String,
        destFile: File,
        part: File,
        chunksFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        onChunk: (Long, Long) -> Unit,
    ) {
        val manifest = prepareParallelManifest(
            destFile, part, chunksFile, expectedSize, expectedSha256Hex, onChunk,
        ) ?: return

        val progress = ChunkProgress(manifest, { it.write(chunksFile, json) }, onChunk)
        progress.report()

        var keepCheckpoint = true
        try {
            RandomAccessFile(part, "rw").use { raf ->
                if (raf.length() != expectedSize) raf.setLength(expectedSize)
                // Keep valid older offsets even when the current device allows fewer parallel requests.
                val slots = Semaphore(policy.chunkCount)
                coroutineScope {
                    manifest.chunks.filter { it.completed < it.length }.map { chunk ->
                        async(Dispatchers.IO) {
                            slots.withPermit { downloadSingleChunk(urlStr, chunk, raf.channel, progress) }
                        }
                    }.awaitAll()
                }
            }

            currentCoroutineContext().ensureActive()
            if (part.length() != expectedSize ||
                !Sha256StreamVerifier.verifyFileDigestConstantTime(part, expectedSha256Hex, policy.bufferBytes)
            ) {
                keepCheckpoint = false
                Files.deleteIfExists(chunksFile.toPath())
                Files.deleteIfExists(part.toPath())
                throw DigestMismatchException("Release file checksum mismatch")
            }

            keepCheckpoint = false
            Files.deleteIfExists(chunksFile.toPath())
            TransferRetryHelper.moveReplacingAtomically(part, destFile)
            onChunk(expectedSize, expectedSize)
        } catch (unsupported: RangeUnsupportedException) {
            keepCheckpoint = false
            throw unsupported
        } catch (bad: DigestMismatchException) {
            keepCheckpoint = false
            Files.deleteIfExists(chunksFile.toPath())
            Files.deleteIfExists(part.toPath())
            throw bad
        } finally {
            if (keepCheckpoint) {
                runCatching { progress.checkpoint() }
            }
        }
    }

    private suspend fun prepareParallelManifest(
        destFile: File,
        part: File,
        chunksFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        onChunk: (Long, Long) -> Unit,
    ): ChunkManifest? {
        if (!chunksFile.exists() && part.isFile && part.length() == expectedSize &&
            TransferRetryHelper.isCompleteFile(part, expectedSize, expectedSha256Hex, policy.bufferBytes)
        ) {
            TransferRetryHelper.moveReplacingAtomically(part, destFile)
            onChunk(expectedSize, expectedSize)
            return null
        }
        var manifest = ChunkManifest.load(chunksFile, part, expectedSize, expectedSha256Hex, json)
        if (manifest == null) {
            val reusePreallocated = !chunksFile.exists() && part.isFile && part.length() == expectedSize
            Files.deleteIfExists(chunksFile.toPath())
            if (!reusePreallocated) Files.deleteIfExists(part.toPath())
            manifest = ChunkManifest.create(expectedSize, expectedSha256Hex, policy.chunkCount)
            manifest.write(chunksFile, json)
            if (!reusePreallocated) {
                RandomAccessFile(part, "rw").use { it.setLength(expectedSize) }
            }
        }
        if (manifest.chunks.all { it.completed == it.length }) {
            if (TransferRetryHelper.isCompleteFile(part, expectedSize, expectedSha256Hex, policy.bufferBytes)) {
                Files.deleteIfExists(chunksFile.toPath())
                TransferRetryHelper.moveReplacingAtomically(part, destFile)
                onChunk(expectedSize, expectedSize)
                return null
            }
            Files.deleteIfExists(chunksFile.toPath())
            Files.deleteIfExists(part.toPath())
            throw DigestMismatchException("Release file checksum mismatch")
        }
        return manifest
    }

    private suspend fun downloadSingleChunk(
        urlStr: String,
        chunk: ChunkRangeState,
        channel: FileChannel,
        progress: ChunkProgress,
    ) {
        val idx = chunk.index
        val checkpointThreshold = policy.bufferBytes.toLong() * CHUNK_CHECKPOINT_BUFFERS
        for (attempt in 1..policy.maxAttempts) {
            currentCoroutineContext().ensureActive()
            val already = progress.completed(idx)
            if (already >= chunk.length) return
            try {
                executeChunkRangeAttempt(urlStr, chunk, already, checkpointThreshold, channel, progress)
                return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (unsupported: RangeUnsupportedException) {
                throw unsupported
            } catch (bad: DigestMismatchException) {
                throw bad
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt == policy.maxAttempts) throw error
                if (error is HttpStatusException) {
                    when {
                        error.code == TransferRetryHelper.HTTP_RANGE_NOT_SATISFIABLE && already > 0L -> {
                            progress.record(idx, 0L)
                            progress.checkpoint()
                        }
                        TransferRetryHelper.isTransientHttpError(error.code) -> Unit
                        else -> throw error
                    }
                }
                TransferRetryHelper.backoffBeforeRetry(policy, attempt)
            }
        }
    }

    private suspend fun executeChunkRangeAttempt(
        urlStr: String,
        chunk: ChunkRangeState,
        already: Long,
        checkpointThreshold: Long,
        channel: FileChannel,
        progress: ChunkProgress,
    ) {
        val idx = chunk.index
        val chunkLength = chunk.length
        val reqStart = chunk.start + already
        val reqEnd = chunk.end
        val ioWriteLock = Any()
        val activeConn = AtomicReference<HttpURLConnection?>()
        val activeStream = AtomicReference<InputStream?>()
        TransferRetryHelper.runCancellableBlocking(
            ioLock = ioWriteLock,
            onAbort = {
                runCatching { activeStream.get()?.close() }
                runCatching { activeConn.get()?.disconnect() }
            },
        ) { isAborted ->
            val conn = connectRange.open(urlStr, reqStart, reqEnd)
            activeConn.set(conn)
            try {
                if (isAborted()) throw CancellationException("Transfer aborted")
                verifyChunkResponseHeaders(conn, reqStart, reqEnd, progress.size)

                val buffer = ByteArray(policy.bufferBytes)
                var localCompleted = already
                var unflushedBytes = 0L
                conn.inputStream.use { input ->
                    activeStream.set(input)
                    while (true) {
                        if (isAborted() || Thread.currentThread().isInterrupted) {
                            throw CancellationException("Transfer aborted")
                        }
                        val bytesRead = input.read(buffer)
                        if (bytesRead < 0) break
                        if (bytesRead == 0) continue
                        synchronized(ioWriteLock) {
                            if (isAborted()) throw CancellationException("Transfer aborted")
                            if (bytesRead > chunkLength - localCompleted) throw DigestMismatchException("Unexpected chunk size")
                            writeFully(channel, buffer, bytesRead, chunk.start + localCompleted)
                            localCompleted += bytesRead
                            unflushedBytes += bytesRead
                            progress.record(idx, localCompleted)
                        }
                        progress.report(isAborted)
                        if (unflushedBytes >= checkpointThreshold) {
                            unflushedBytes = 0L
                            synchronized(ioWriteLock) {
                                if (!isAborted()) progress.checkpoint()
                            }
                        }
                    }
                }
                if (localCompleted != chunkLength) {
                    throw IOException("Incomplete chunk $idx: $localCompleted/$chunkLength")
                }
                synchronized(ioWriteLock) {
                    if (!isAborted()) progress.checkpoint()
                }
            } finally {
                activeStream.set(null)
                runCatching { activeConn.getAndSet(null)?.disconnect() }
            }
        }
    }

    private fun verifyChunkResponseHeaders(
        conn: HttpURLConnection,
        reqStart: Long,
        reqEnd: Long,
        expectedSize: Long,
    ) {
        val code = conn.responseCode
        if (code == HttpURLConnection.HTTP_OK) throw RangeUnsupportedException()
        if (code != HttpURLConnection.HTTP_PARTIAL) throw HttpStatusException(code)
        val contentRange = conn.getHeaderField("Content-Range")
            ?.takeIf { it.isNotBlank() } ?: throw RangeUnsupportedException()
        val info = TransferRetryHelper.CONTENT_RANGE.matchEntire(contentRange.trim())?.groupValues
        if (info == null || info[1].toLongOrNull() != reqStart ||
            info[2].toLongOrNull() != reqEnd || info[3].toLongOrNull() != expectedSize
        ) {
            throw DigestMismatchException("Invalid range response")
        }
    }

    private fun writeFully(channel: FileChannel, buffer: ByteArray, length: Int, startPosition: Long) {
        val byteBuf = ByteBuffer.wrap(buffer, 0, length)
        var pos = startPosition
        while (byteBuf.hasRemaining()) {
            val written = channel.write(byteBuf, pos)
            if (written <= 0) throw IOException("Zero-byte channel write at offset $pos")
            pos += written
        }
    }

    private companion object {
        const val CHUNK_CHECKPOINT_BUFFERS = 4
    }
}
