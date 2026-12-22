package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.transport.DigestMismatchException
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.ReleaseHttpClient
import java.io.IOException
import java.net.URI
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class ReleaseChannelDto(
    val schemaVersion: Int = 1,
    val channel: String = "stable",
    val status: String = "",
    val activeVersion: String? = null,
    val activeCatalog: String? = null,
    val catalogSha256: String? = null,
)

/** Loopback is restricted to test sources. The same HTTP and transfer code serves both paths. */
internal fun localModelSource(
    releaseBaseUrl: String,
    channelPath: String = ReleasePin.CHANNEL_PATH,
    policy: DownloadTransferPolicy = DownloadTransferPolicy(),
): HttpReleaseModelSource {
    require(URI(releaseBaseUrl).host in setOf("127.0.0.1", "localhost"))
    val http = ReleaseHttpClient(policy, allowLoopback = true)
    val json = Json { ignoreUnknownKeys = true }
    fun fetch(path: String): String {
        ReleaseTierPlanner.requireSafePath(path)
        val url = releaseBaseUrl.trimEnd('/') + "/" + path
        return http.readDocument(url, 2 * 1024 * 1024).toString(Charsets.UTF_8)
    }
    return HttpReleaseModelSource(
        releaseBaseUrl,
        initialCatalog = ReleaseCatalogSource { loadLoopbackChannel(channelPath, json, ::fetch) },
        policy = policy,
        allowLoopbackForTests = true,
    )
}

private fun loadLoopbackChannel(
    channelPath: String,
    json: Json,
    fetch: (String) -> String,
): ReleaseCatalogDto {
    val channel = json.decodeFromString(ReleaseChannelDto.serializer(), fetch(channelPath))
    if (channel.schemaVersion != 1 || channel.status != "active") throw DigestMismatchException("Inactive channel")
    val catalogPath = channel.activeCatalog?.takeIf { it.isNotBlank() }
        ?: throw IOException("Active catalog pointer is null for channel ${channel.channel}")
    val raw = fetch(catalogPath)
    val expected = channel.catalogSha256.orEmpty().trim()
    if (!expected.matches(ReleaseManifestParser.HEX_DIGEST)) throw DigestMismatchException("Missing catalog digest")
    val actual = ReleaseManifestParser.sha256Hex(raw.toByteArray(Charsets.UTF_8))
    if (!actual.equals(expected, ignoreCase = true)) throw DigestMismatchException("Catalog digest mismatch")
    return json.decodeFromString(ReleaseCatalogDto.serializer(), raw)
}
