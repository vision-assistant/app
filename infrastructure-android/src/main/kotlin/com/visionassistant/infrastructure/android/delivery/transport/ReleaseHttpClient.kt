package com.visionassistant.infrastructure.android.delivery.transport

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** HTTP policy is shared by signed documents and range downloads, never by activation. */
internal class ReleaseHttpClient(
    private val policy: DownloadTransferPolicy,
    private val allowLoopback: Boolean = false,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : RangeConnector {
    private data class CachedRedirect(
        val targetUrl: String,
        val expiresAtMs: Long,
    )

    private val redirectCache = ConcurrentHashMap<String, CachedRedirect>()

    private fun validateAllowedAddress(urlStr: String): URI {
        val address = URI(urlStr)
        val host = address.host.orEmpty().lowercase()
        val loopback = allowLoopback && host in setOf("127.0.0.1", "localhost")
        require(
            loopback || (
                address.scheme == "https" && address.userInfo == null &&
                    (host == "huggingface.co" || host.endsWith(".huggingface.co") || host == "hf.co" || host.endsWith(".hf.co"))
                ),
        )
        return address
    }

    private fun openSingleConnection(urlStr: String, rangeStart: Long?, rangeEndInclusive: Long?): HttpURLConnection {
        val address = validateAllowedAddress(urlStr)
        return (address.toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = policy.connectTimeoutMs
            readTimeout = policy.readTimeoutMs
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            when {
                rangeStart != null && rangeEndInclusive != null -> setRequestProperty("Range", "bytes=$rangeStart-$rangeEndInclusive")
                rangeStart != null && rangeStart > 0L -> setRequestProperty("Range", "bytes=$rangeStart-")
            }
        }
    }

    override fun open(
        urlStr: String,
        rangeStart: Long?,
        rangeEndInclusive: Long?,
    ): HttpURLConnection {
        tryCachedRedirectConnection(urlStr, rangeStart, rangeEndInclusive)?.let { return it }
        var currentUrl = urlStr
        var redirects = 0
        var sawCacheableRedirect = false
        while (redirects <= policy.maxRedirects) {
            val conn = openSingleConnection(currentUrl, rangeStart, rangeEndInclusive)
            val code = try {
                conn.responseCode
            } catch (error: IOException) {
                conn.disconnect()
                throw error
            }
            if (code in ALL_REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw HttpStatusException(code)
                if (code in CACHEABLE_REDIRECT_CODES) sawCacheableRedirect = true
                currentUrl = URI(currentUrl).resolve(loc).toString()
                redirects++
                continue
            }
            if (sawCacheableRedirect && policy.redirectCacheTtlMs > 0L && currentUrl != urlStr &&
                (code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_PARTIAL)
            ) {
                validateAllowedAddress(currentUrl)
                redirectCache[urlStr] = CachedRedirect(currentUrl, clockMs() + policy.redirectCacheTtlMs)
            }
            return conn
        }
        throw IOException("Exceeded max redirects (${policy.maxRedirects})")
    }

    private fun tryCachedRedirectConnection(urlStr: String, rangeStart: Long?, rangeEndInclusive: Long?): HttpURLConnection? {
        val cached = redirectCache[urlStr] ?: return null
        if (clockMs() >= cached.expiresAtMs) {
            redirectCache.remove(urlStr, cached)
            return null
        }
        val cachedConn = openSingleConnection(cached.targetUrl, rangeStart, rangeEndInclusive)
        val cachedCode = try {
            cachedConn.responseCode
        } catch (_: IOException) {
            cachedConn.disconnect()
            redirectCache.remove(urlStr, cached)
            return null
        }
        if (cachedCode in REFRESH_ON_CDN_STATUS || cachedCode in ALL_REDIRECT_CODES) {
            cachedConn.disconnect()
            redirectCache.remove(urlStr, cached)
            return null
        }
        return cachedConn
    }

    fun readDocument(urlStr: String, maxBytes: Int): ByteArray {
        val conn = open(urlStr, null, null)
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code)
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) throw IOException("Exceeded max OTA response size ($maxBytes)")
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        private const val HTTP_TEMPORARY_REDIRECT = 307
        private const val HTTP_PERMANENT_REDIRECT = 308
        private const val HTTP_SEE_OTHER = 303
        private const val HTTP_GONE = 410
        private val CACHEABLE_REDIRECT_CODES = setOf(HttpURLConnection.HTTP_MOVED_TEMP, HTTP_TEMPORARY_REDIRECT, HTTP_PERMANENT_REDIRECT)
        private val ALL_REDIRECT_CODES = CACHEABLE_REDIRECT_CODES + setOf(HttpURLConnection.HTTP_MOVED_PERM, HTTP_SEE_OTHER)
        private val REFRESH_ON_CDN_STATUS = setOf(HttpURLConnection.HTTP_BAD_REQUEST, HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN, HTTP_GONE)
    }
}
