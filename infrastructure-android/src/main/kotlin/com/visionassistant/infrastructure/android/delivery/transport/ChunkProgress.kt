package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class ChunkRangeState(
    val index: Int,
    val start: Long,
    val end: Long,
    val completed: Long = 0L,
) {
    val length: Long get() = end - start + 1L
}

@Serializable
internal data class ChunkManifest(
    val version: Int = FORMAT,
    val expectedSize: Long,
    val expectedSha256Hex: String,
    val chunkCount: Int,
    val chunks: List<ChunkRangeState>,
) {
    private fun validFor(fileBytes: Long, size: Long, digest: String): Boolean {
        if (version != FORMAT || expectedSize != size || !expectedSha256Hex.equals(digest, ignoreCase = true)) return false
        if (chunkCount !in DownloadTransferPolicy.MIN_CHUNK_COUNT..DownloadTransferPolicy.MAX_CHUNK_COUNT ||
            chunks.size != chunkCount) return false
        var cursor = 0L
        for ((index, chunk) in chunks.withIndex()) {
            if (chunk.index != index || chunk.start != cursor || chunk.end !in chunk.start until size) return false
            if (chunk.completed !in 0L..chunk.length) return false
            if (chunk.completed > 0L && chunk.start + chunk.completed > fileBytes) return false
            cursor = chunk.end + 1L
        }
        return cursor == size
    }

    fun write(file: File, json: Json) {
        val temp = File(file.parentFile, file.name + ".tmp")
        val bytes = json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)
        FileOutputStream(temp).use { it.write(bytes) }
        TransferRetryHelper.moveReplacingAtomically(temp, file)
    }

    companion object {
        private const val FORMAT = 1

        fun create(size: Long, digest: String, requested: Int): ChunkManifest {
            require(size > 0 && requested in DownloadTransferPolicy.MIN_CHUNK_COUNT..DownloadTransferPolicy.MAX_CHUNK_COUNT)
            val count = minOf(requested.toLong(), size).toInt()
            val base = size / count
            val remainder = size % count
            var cursor = 0L
            val chunks = List(count) { index ->
                val start = cursor
                cursor += base + if (index < remainder) 1L else 0L
                ChunkRangeState(index, start, cursor - 1L)
            }
            return ChunkManifest(expectedSize = size, expectedSha256Hex = digest.lowercase(), chunkCount = count, chunks = chunks)
        }

        fun load(file: File, part: File, size: Long, digest: String, json: Json): ChunkManifest? {
            if (!file.isFile || !part.isFile || part.length() > size) return null
            val manifest = runCatching {
                json.decodeFromString(serializer(), file.readText(Charsets.UTF_8))
            }.getOrNull()
            return manifest?.takeIf { it.validFor(part.length(), size, digest) }
        }
    }
}

/**
 * One transfer owns the counters. Snapshot under the same lock as writes, then release it
 * before disk I/O. The publisher serializes snapshots so an older one cannot overwrite a retry.
 */
internal class ChunkProgress(
    private val manifest: ChunkManifest,
    private val publish: (ChunkManifest) -> Unit,
    private val onChunk: (Long, Long) -> Unit,
) {
    val size = manifest.expectedSize
    private val counters = LongArray(manifest.chunks.size) { manifest.chunks[it].completed }
    private val publisher = Any()
    private val notifications = Any()
    private var reported = 0L

    fun completed(index: Int): Long = synchronized(counters) { counters[index] }

    fun record(index: Int, bytes: Long) {
        require(bytes in 0L..manifest.chunks[index].length)
        synchronized(counters) { counters[index] = bytes }
    }

    /** Callbacks can cancel sibling requests. Never invoke them inside a channel write lock. */
    fun report(aborted: () -> Boolean = { false }) {
        synchronized(notifications) {
            val total = synchronized(counters) { counters.sum() }
            if (total > reported && !aborted()) {
                reported = total
                onChunk(total, size)
            }
        }
    }

    fun checkpoint() {
        synchronized(publisher) {
            val bytes = synchronized(counters) { counters.copyOf() }
            publish(manifest.copy(chunks = manifest.chunks.map { it.copy(completed = bytes[it.index]) }))
        }
    }
}
