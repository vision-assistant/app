package com.visionassistant.infrastructure.android.delivery.ota

import java.net.URI
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class SignedChannelManifestDto(
    val schemaVersion: Int = 1,
    val channel: String = "",
    val status: String = "",
    val repository: String = "",
    val catalogSeq: Long = 0L,
    val activeVersion: String = "",
    val revision: String = "",
    val activeCatalog: String = "",
    val catalogSha256: String = "",
    val minAppVersionCode: Long = 0L,
    val maxAppVersionCode: Long = 0L,
    val qnnSdkAbi: String = "",
    val signatureEd25519: String = "",
)

internal data class OtaGateConfig(
    val pinnedRepository: String = ReleasePin.REPOSITORY,
    val expectedChannel: String = "stable",
    val pinnedPublicKeyHex: String = ReleasePin.OTA_PUBLIC_KEY_ED25519,
    val appVersionCode: Long = ReleasePin.MIN_APP_VERSION_CODE,
    val supportedQnnSdkAbi: String = ReleasePin.QNN_SDK_ABI,
    val minAcceptedCatalogSeq: Long = ReleasePin.CATALOG_SEQ,
    val activeCatalogSha: String = ReleasePin.CATALOG_SHA,
    val channelUrl: String = ReleasePin.OTA_CHANNEL_URL,
    val allowLoopbackForTests: Boolean = false,
)

internal sealed interface ManifestVerificationResult {
    data class UpdateReady(val manifest: SignedChannelManifestDto) : ManifestVerificationResult
    data class UpToDate(val manifest: SignedChannelManifestDto) : ManifestVerificationResult
    data class Rejected(val reason: String) : ManifestVerificationResult
}

internal object SignedOtaValidator {
    private val TOKEN_RE = Regex("^[0-9A-Za-z_.-]+$")
    private val REPO_RE = Regex("^[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+$")
    private val HEX40_RE = Regex("^[0-9a-f]{40}$")
    private val HEX64_RE = Regex("^[0-9a-fA-F]{64}$")
    private val SAFE_PATH_RE = Regex("^[\\w.+/-]+$")

    fun canonicalPayload(manifest: SignedChannelManifestDto): ByteArray? {
        val revisionLower = manifest.revision.lowercase()
        val shaLower = manifest.catalogSha256.lowercase()
        if (!TOKEN_RE.matches(manifest.channel) ||
            !REPO_RE.matches(manifest.repository) ||
            !TOKEN_RE.matches(manifest.activeVersion) ||
            !HEX40_RE.matches(revisionLower) ||
            !isSafeCatalogPath(manifest.activeCatalog) ||
            !HEX64_RE.matches(shaLower) ||
            !TOKEN_RE.matches(manifest.qnnSdkAbi) ||
            manifest.catalogSeq < 1L ||
            manifest.minAppVersionCode < 1L ||
            (manifest.maxAppVersionCode != 0L && manifest.maxAppVersionCode < manifest.minAppVersionCode)
        ) {
            return null
        }

        val canonical = buildString {
            append("va-ota-manifest-v1\n")
            append("channel=").append(manifest.channel).append('\n')
            append("repository=").append(manifest.repository).append('\n')
            append("catalogSeq=").append(manifest.catalogSeq).append('\n')
            append("activeVersion=").append(manifest.activeVersion).append('\n')
            append("revision=").append(revisionLower).append('\n')
            append("activeCatalog=").append(manifest.activeCatalog).append('\n')
            append("catalogSha256=").append(shaLower).append('\n')
            append("minAppVersionCode=").append(manifest.minAppVersionCode).append('\n')
            append("maxAppVersionCode=").append(manifest.maxAppVersionCode).append('\n')
            append("qnnSdkAbi=").append(manifest.qnnSdkAbi)
        }
        return canonical.toByteArray(Charsets.UTF_8)
    }

    fun validateManifest(
        manifest: SignedChannelManifestDto,
        config: OtaGateConfig,
    ): ManifestVerificationResult {
        if (manifest.schemaVersion != 1 ||
            manifest.status != "active" ||
            manifest.channel != config.expectedChannel
        ) {
            return ManifestVerificationResult.Rejected("Inactive or mismatched release channel")
        }
        if (manifest.repository != config.pinnedRepository) {
            return ManifestVerificationResult.Rejected("Repository mismatch: ${manifest.repository}")
        }
        val payload = canonicalPayload(manifest)
            ?: return ManifestVerificationResult.Rejected("Malformed OTA manifest fields")

        if (!Ed25519Verifier.verifyHex(config.pinnedPublicKeyHex, payload, manifest.signatureEd25519)) {
            return ManifestVerificationResult.Rejected("Invalid Ed25519 signature")
        }

        if (config.appVersionCode < manifest.minAppVersionCode ||
            (manifest.maxAppVersionCode > 0L && config.appVersionCode > manifest.maxAppVersionCode)
        ) {
            return ManifestVerificationResult.Rejected(
                "App versionCode=${config.appVersionCode} outside [${manifest.minAppVersionCode}, ${manifest.maxAppVersionCode}]",
            )
        }
        if (manifest.qnnSdkAbi != config.supportedQnnSdkAbi) {
            return ManifestVerificationResult.Rejected(
                "Incompatible QNN SDK ABI=${manifest.qnnSdkAbi} (expected ${config.supportedQnnSdkAbi})",
            )
        }

        if (manifest.catalogSeq < config.minAcceptedCatalogSeq) {
            return ManifestVerificationResult.Rejected(
                "Anti-rollback rejected catalogSeq=${manifest.catalogSeq} < ${config.minAcceptedCatalogSeq}",
            )
        }
        if (manifest.catalogSeq == config.minAcceptedCatalogSeq) {
            return if (manifest.catalogSha256.equals(config.activeCatalogSha, ignoreCase = true)) {
                ManifestVerificationResult.UpToDate(manifest)
            } else {
                ManifestVerificationResult.Rejected("Conflicting catalogSha256 at existing seq=${manifest.catalogSeq}")
            }
        }
        return ManifestVerificationResult.UpdateReady(manifest)
    }

    fun verifyCatalogDocument(
        catalogBytes: ByteArray,
        manifest: SignedChannelManifestDto,
        config: OtaGateConfig,
        json: Json,
    ): ReleaseCatalogDto? {
        val actualSha = sha256Hex(catalogBytes)
        if (!actualSha.equals(manifest.catalogSha256, ignoreCase = true)) return null
        val dto = runCatching {
            json.decodeFromString(
                ReleaseCatalogDto.serializer(),
                catalogBytes.toString(Charsets.UTF_8),
            )
        }.getOrNull() ?: return null
        if (dto.schemaVersion != 1) return null
        if (dto.version != manifest.activeVersion) return null
        if (dto.repository != config.pinnedRepository) return null
        if (dto.toolchain["qairt"] != config.supportedQnnSdkAbi) return null
        return dto
    }

    fun validateReleaseEndpoint(
        urlStr: String,
        pinnedRepository: String,
        allowLoopbackForTests: Boolean,
    ): URI {
        val address = URI(urlStr)
        val host = address.host.orEmpty().lowercase()
        val isLoopback = allowLoopbackForTests && host in setOf("127.0.0.1", "localhost")
        if (isLoopback) {
            require(address.scheme == "http" || address.scheme == "https")
            return address
        }
        require(
            address.scheme == "https" &&
                address.userInfo == null &&
                (host == "huggingface.co" || host == "hf.co") &&
                address.path.orEmpty().startsWith("/$pinnedRepository/resolve/"),
        ) {
            "Rejected non-locked release URL: $urlStr"
        }
        return address
    }

    fun buildRevisionBaseUrl(channelUrl: String, manifest: SignedChannelManifestDto, allowLoopbackForTests: Boolean): String {
        val uri = validateReleaseEndpoint(channelUrl, manifest.repository, allowLoopbackForTests)
        val host = uri.host.orEmpty().lowercase()
        if (allowLoopbackForTests && host in setOf("127.0.0.1", "localhost")) {
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            return "${uri.scheme}://$host$portPart/resolve/${manifest.revision.lowercase()}"
        }
        return "https://huggingface.co/${manifest.repository}/resolve/${manifest.revision.lowercase()}"
    }

    private fun isSafeCatalogPath(path: String): Boolean =
        path.startsWith("manifests/") &&
            path.endsWith(".json") &&
            SAFE_PATH_RE.matches(path) &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
