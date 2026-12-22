package com.visionassistant.infrastructure.android.delivery.transport

/**
 * Typed configuration governing HTTP model bundle transfers, multi-connection Range
 * chunking, CDN redirect caching, retry/timeout budgets, and Android wake/Wi-Fi locks.
 */
data class DownloadTransferPolicy(
    val chunkCount: Int = DEFAULT_CHUNK_COUNT,
    val minParallelFileBytes: Long = DEFAULT_MIN_PARALLEL_FILE_BYTES,
    val bufferBytes: Int = DEFAULT_BUFFER_BYTES,
    val maxConcurrentFiles: Int = DEFAULT_MAX_CONCURRENT_FILES,
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    val redirectCacheTtlMs: Long = DEFAULT_REDIRECT_CACHE_TTL_MS,
    val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    val wakeLockTimeoutMs: Long = DEFAULT_WAKE_LOCK_TIMEOUT_MS,
    val networkRecheckMs: Long = DEFAULT_NETWORK_RECHECK_MS,
) {
    init {
        require(chunkCount in MIN_CHUNK_COUNT..MAX_CHUNK_COUNT) {
            "chunkCount must be in $MIN_CHUNK_COUNT..$MAX_CHUNK_COUNT, got $chunkCount"
        }
        require(minParallelFileBytes > 0L) {
            "minParallelFileBytes must be positive, got $minParallelFileBytes"
        }
        require(bufferBytes in MIN_BUFFER_BYTES..MAX_BUFFER_BYTES) {
            "bufferBytes must be in $MIN_BUFFER_BYTES..$MAX_BUFFER_BYTES, got $bufferBytes"
        }
        require(maxConcurrentFiles >= 1) {
            "maxConcurrentFiles must be >= 1, got $maxConcurrentFiles"
        }
        require(maxAttempts >= 1) {
            "maxAttempts must be >= 1, got $maxAttempts"
        }
        require(retryBackoffMs >= 0L) {
            "retryBackoffMs must be >= 0, got $retryBackoffMs"
        }
        require(connectTimeoutMs > 0) {
            "connectTimeoutMs must be > 0, got $connectTimeoutMs"
        }
        require(readTimeoutMs > 0) {
            "readTimeoutMs must be > 0, got $readTimeoutMs"
        }
        require(redirectCacheTtlMs >= 0L) {
            "redirectCacheTtlMs must be >= 0, got $redirectCacheTtlMs"
        }
        require(maxRedirects >= 0) {
            "maxRedirects must be >= 0, got $maxRedirects"
        }
        require(wakeLockTimeoutMs > 0L) {
            "wakeLockTimeoutMs must be > 0, got $wakeLockTimeoutMs"
        }
        require(networkRecheckMs > 0L) {
            "networkRecheckMs must be > 0, got $networkRecheckMs"
        }
    }

    companion object {
        const val MIN_CHUNK_COUNT = 1
        const val MAX_CHUNK_COUNT = 8
        const val DEFAULT_CHUNK_COUNT = 4

        const val MIB_BYTES = 1024L * 1024L
        const val DEFAULT_MIN_PARALLEL_FILE_BYTES = 16L * MIB_BYTES

        const val KIB_BYTES = 1024
        const val MIN_BUFFER_BYTES = 16 * KIB_BYTES
        const val MAX_BUFFER_BYTES = 1024 * KIB_BYTES
        const val DEFAULT_BUFFER_BYTES = 256 * KIB_BYTES

        const val DEFAULT_MAX_CONCURRENT_FILES = 3
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_RETRY_BACKOFF_MS = 500L

        const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        const val DEFAULT_READ_TIMEOUT_MS = 60_000
        const val DEFAULT_REDIRECT_CACHE_TTL_MS = 10L * 60_000L
        const val DEFAULT_MAX_REDIRECTS = 6
        const val DEFAULT_WAKE_LOCK_TIMEOUT_MS = 30L * 60_000L
        const val DEFAULT_NETWORK_RECHECK_MS = 1_000L
    }
}
