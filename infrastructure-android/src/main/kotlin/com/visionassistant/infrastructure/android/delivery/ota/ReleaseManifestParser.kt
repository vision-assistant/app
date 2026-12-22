package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.transport.DigestMismatchException
import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class ReleaseFileDto(
    val path: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
)

@Serializable
internal data class ReleaseRuntimePackageDto(
    val path: String,
    val format: String = "tar.gz",
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
)

@Serializable
internal data class ReleaseVariantDto(
    val dspArch: String = "",
    val socModel: Int = 0,
    val runtimePackage: String = "",
    val files: List<ReleaseFileDto> = emptyList(),
)

@Serializable
internal data class ReleaseTierDto(
    val backend: String = "",
    val sharedFiles: List<ReleaseFileDto> = emptyList(),
    val files: List<ReleaseFileDto> = emptyList(),
    val variants: Map<String, ReleaseVariantDto> = emptyMap(),
)

@Serializable
internal data class ReleaseBundleDto(
    val id: String,
    val displayName: String = "",
    val task: String = "",
    val bundleVersion: String = "",
    val tiers: Map<String, ReleaseTierDto> = emptyMap(),
)

@Serializable
internal data class ReleaseCatalogDto(
    val schemaVersion: Int = 1,
    val version: String,
    val appVersion: String = "",
    val modelReleaseVersion: String = "",
    val minAppVersion: String = "",
    val repository: String = "",
    val toolchain: Map<String, String> = emptyMap(),
    val runtimePackages: Map<String, ReleaseRuntimePackageDto> = emptyMap(),
    val bundles: Map<String, ReleaseBundleDto> = emptyMap(),
)

internal data class StagedDownloadTask(
    val remotePath: String,
    val relativeDestPath: String,
    val expectedSizeBytes: Long,
    val expectedSha256Hex: String,
    val isTarGz: Boolean = false,
    val embedded: Boolean = false,
    val entryFilter: (String) -> Boolean = { true },
)

internal fun interface ReleaseCatalogSource {
    fun load(): ReleaseCatalogDto
}

/** The APK supplies a pinned baseline even when the signed update channel is unreachable. */
internal class BundledCatalog(private val bytes: () -> ByteArray) : ReleaseCatalogSource {
    override fun load() = ReleaseManifestParser.parseBundledCatalog(bytes(), Json { ignoreUnknownKeys = true })
}

internal object ReleaseManifestParser {
    val HEX_DIGEST = Regex("[a-fA-F0-9]{64}")

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun parseBundledCatalog(bytes: ByteArray, json: Json): ReleaseCatalogDto {
        if (sha256Hex(bytes) != ReleasePin.CATALOG_SHA) throw DigestMismatchException("Unrecognised APK catalog")
        return json.decodeFromString(ReleaseCatalogDto.serializer(), bytes.toString(Charsets.UTF_8)).also {
            require(it.schemaVersion == 1 && it.version == ReleasePin.VERSION)
        }
    }
}
