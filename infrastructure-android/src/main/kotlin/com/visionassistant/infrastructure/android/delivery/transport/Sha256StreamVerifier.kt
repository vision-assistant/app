package com.visionassistant.infrastructure.android.delivery.transport

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Bound I/O and check cancellation while a multi-gigabyte model is being read. Call on the I/O dispatcher. */
internal object Sha256StreamVerifier {
    private const val HEX = "0123456789abcdef"
    private const val SHA256_HEX_LENGTH = 64
    private const val SHA256_BYTES = 32
    private const val HEX_RADIX = 16
    private const val HEX_NIBBLE_BITS = 4
    private const val LOW_NIBBLE_MASK = 15

    suspend fun computeHex(
        file: File,
        bufferBytes: Int = DownloadTransferPolicy.DEFAULT_BUFFER_BYTES,
    ): String {
        val digest = compute(file, bufferBytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(HEX[b.toInt() ushr HEX_NIBBLE_BITS and LOW_NIBBLE_MASK])
                append(HEX[b.toInt() and LOW_NIBBLE_MASK])
            }
        }
    }

    suspend fun verifyFileDigestConstantTime(
        file: File,
        expectedSha256Hex: String,
        bufferBytes: Int = DownloadTransferPolicy.DEFAULT_BUFFER_BYTES,
    ): Boolean {
        if (expectedSha256Hex.length != SHA256_HEX_LENGTH || !file.isFile) return false
        return matches(compute(file, bufferBytes), expectedSha256Hex)
    }

    fun matches(digest: ByteArray, expectedSha256Hex: String): Boolean {
        if (expectedSha256Hex.length != SHA256_HEX_LENGTH || digest.size != SHA256_BYTES) return false
        val expected = ByteArray(SHA256_BYTES)
        for (i in expected.indices) {
            val hi = expectedSha256Hex[i * 2].digitToIntOrNull(HEX_RADIX) ?: return false
            val lo = expectedSha256Hex[i * 2 + 1].digitToIntOrNull(HEX_RADIX) ?: return false
            expected[i] = (hi * HEX_RADIX + lo).toByte()
        }
        return MessageDigest.isEqual(digest, expected)
    }

    private suspend fun compute(file: File, bufferBytes: Int): ByteArray {
        val owner = currentCoroutineContext()
        owner.ensureActive()
        val digest = MessageDigest.getInstance("SHA-256")
        val effectiveBuffer = bufferBytes.coerceAtLeast(1)
        val buffer = ByteArray(file.length().coerceIn(1L, effectiveBuffer.toLong()).toInt())
        file.inputStream().use { input ->
            while (true) {
                owner.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest()
    }
}
