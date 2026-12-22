package com.visionassistant.infrastructure.android.delivery.ota

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class VerifiedOtaRelease(
    val manifest: SignedChannelManifestDto,
    val catalog: ReleaseCatalogDto,
    val catalogBytes: ByteArray,
    val releaseBaseUrl: String,
    val groupedStorage: Boolean = false,
)

/**
 * Atomic, tamper-verified store for accepted signed OTA catalogs and the monotonic anti-rollback floor.
 * Re-verifies Ed25519 signature, app version bounds, QNN ABI, and catalog SHA-256 on every read;
 * any mismatch falls back cleanly to APK-embedded [ReleasePin].
 */
internal class OtaReleaseStore(
    private val stateFile: File,
    private val baseConfig: OtaGateConfig,
    private val replaceState: (Path, Path) -> Unit = ::replaceAtomically,
) {
    constructor(
        context: Context,
        config: OtaGateConfig = OtaGateConfig(appVersionCode = readAppVersionCode(context)),
    ) : this(File(File(context.noBackupFilesDir, "ota"), "state.json"), config)

    @Serializable
    private data class PersistedState(
        val maxAcceptedCatalogSeq: Long = 0L,
        // Old installations used the flat "models" directory. This selector is local, never part of the wire format.
        val groupedStorage: Boolean = false,
        val releaseBaseUrl: String = "",
        val manifestJson: String? = null,
        val catalogJson: String? = null,
        val pendingReleaseBaseUrl: String = "",
        val pendingManifestJson: String? = null,
        val pendingCatalogJson: String? = null,
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    fun currentGateConfig(): OtaGateConfig = synchronized(lock) {
        val state = readPersistedStateLocked()
        gateConfigForAccepted(state)
    }

    fun activeOtaRelease(): VerifiedOtaRelease? = synchronized(lock) {
        val state = readPersistedStateLocked()
        val floorSeq = maxOf(baseConfig.minAcceptedCatalogSeq, state.maxAcceptedCatalogSeq)
        verifyActiveState(state, floorSeq)
    }

    fun pendingOtaRelease(): VerifiedOtaRelease? = synchronized(lock) {
        val state = readPersistedStateLocked()
        val cfg = gateConfigForAccepted(state)
        verifyPendingState(state, cfg)
    }

    fun stagePendingOta(
        manifestJson: String,
        manifest: SignedChannelManifestDto,
        catalogBytes: ByteArray,
        releaseBaseUrl: String,
    ): Boolean = synchronized(lock) {
        val state = readPersistedStateLocked()
        val cfg = gateConfigForAccepted(state)
        val manifestCheck = SignedOtaValidator.validateManifest(manifest, cfg)
        if (manifestCheck !is ManifestVerificationResult.UpdateReady) return false
        SignedOtaValidator.verifyCatalogDocument(catalogBytes, manifest, cfg, json) ?: return false

        val next = state.copy(
            pendingReleaseBaseUrl = releaseBaseUrl,
            pendingManifestJson = manifestJson,
            pendingCatalogJson = catalogBytes.toString(Charsets.UTF_8),
        )
        writeAtomicallyLocked(next)
    }

    fun acceptPendingOta(expected: OtaGeneration): Boolean = synchronized(lock) {
        val state = readPersistedStateLocked()
        if (state.pendingManifestJson == null || state.pendingCatalogJson == null) return false
        val cfg = gateConfigForAccepted(state)
        val pending = verifyPendingState(state, cfg)
        if (pending == null) {
            writeAtomicallyLocked(
                state.copy(pendingReleaseBaseUrl = "", pendingManifestJson = null, pendingCatalogJson = null),
            )
            return false
        }
        val floorSeq = maxOf(baseConfig.minAcceptedCatalogSeq, state.maxAcceptedCatalogSeq)
        if (expected != OtaGeneration(pending.manifest)) return false
        val next = PersistedState(
            maxAcceptedCatalogSeq = maxOf(floorSeq, pending.manifest.catalogSeq),
            groupedStorage = true,
            releaseBaseUrl = pending.releaseBaseUrl,
            manifestJson = state.pendingManifestJson,
            catalogJson = state.pendingCatalogJson,
        )
        writeAtomicallyLocked(next)
    }

    private fun gateConfigForAccepted(state: PersistedState): OtaGateConfig {
        val floorSeq = maxOf(baseConfig.minAcceptedCatalogSeq, state.maxAcceptedCatalogSeq)
        val active = verifyActiveState(state, floorSeq)
        val activeSha = active?.manifest?.catalogSha256 ?: ReleasePin.CATALOG_SHA
        return baseConfig.copy(
            minAcceptedCatalogSeq = floorSeq,
            activeCatalogSha = activeSha,
        )
    }

    private fun verifyActiveState(state: PersistedState, floorSeq: Long): VerifiedOtaRelease? {
        val manifestText = state.manifestJson ?: return null
        val catalogText = state.catalogJson ?: return null
        val cfgProvider = { manifest: SignedChannelManifestDto ->
            baseConfig.copy(minAcceptedCatalogSeq = floorSeq, activeCatalogSha = manifest.catalogSha256)
        }
        return verifyReleaseTexts(manifestText, catalogText, state.releaseBaseUrl, cfgProvider, expectUpdateReady = false)
            ?.copy(groupedStorage = state.groupedStorage)
    }

    private fun verifyPendingState(state: PersistedState, acceptedConfig: OtaGateConfig): VerifiedOtaRelease? {
        val manifestText = state.pendingManifestJson ?: return null
        val catalogText = state.pendingCatalogJson ?: return null
        return verifyReleaseTexts(
            manifestText,
            catalogText,
            state.pendingReleaseBaseUrl,
            { acceptedConfig },
            expectUpdateReady = true,
        )
    }

    private fun verifyReleaseTexts(
        manifestText: String,
        catalogText: String,
        releaseBaseUrl: String,
        configFor: (SignedChannelManifestDto) -> OtaGateConfig,
        expectUpdateReady: Boolean,
    ): VerifiedOtaRelease? {
        if (releaseBaseUrl.isBlank()) return null

        val manifest = runCatching {
            json.decodeFromString(SignedChannelManifestDto.serializer(), manifestText)
        }.getOrNull() ?: return null

        // If the APK itself was upgraded past the persisted OTA seq, APK ReleasePin takes precedence.
        if (manifest.catalogSeq < ReleasePin.CATALOG_SEQ) return null

        val cfg = configFor(manifest)
        val manifestResult = SignedOtaValidator.validateManifest(manifest, cfg)
        val validStatus = if (expectUpdateReady) {
            manifestResult is ManifestVerificationResult.UpdateReady
        } else {
            manifestResult is ManifestVerificationResult.UpToDate
        }
        if (!validStatus) return null

        val validUrl = runCatching {
            SignedOtaValidator.validateReleaseEndpoint(
                releaseBaseUrl,
                cfg.pinnedRepository,
                cfg.allowLoopbackForTests,
            )
            true
        }.getOrDefault(false)
        if (!validUrl) return null

        val catalogBytes = catalogText.toByteArray(Charsets.UTF_8)
        val catalog = SignedOtaValidator.verifyCatalogDocument(catalogBytes, manifest, cfg, json) ?: return null
        return VerifiedOtaRelease(manifest, catalog, catalogBytes, releaseBaseUrl)
    }

    private fun readPersistedStateLocked(): PersistedState {
        if (!stateFile.isFile || Files.isSymbolicLink(stateFile.toPath()) ||
            stateFile.length() !in 2L..MAX_STATE_BYTES
        ) {
            return PersistedState()
        }
        return runCatching {
            json.decodeFromString(PersistedState.serializer(), stateFile.readText(Charsets.UTF_8))
        }.getOrDefault(PersistedState())
    }

    private fun writeAtomicallyLocked(state: PersistedState): Boolean {
        val bytes = json.encodeToString(PersistedState.serializer(), state).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_STATE_BYTES) return false
        val dir = stateFile.parentFile ?: return false
        val tmp = File(dir, "state.tmp")
        return runCatching {
            dir.mkdirs()
            if (Files.isSymbolicLink(dir.toPath())) error("Symlink state directory")
            if (Files.isSymbolicLink(tmp.toPath())) error("Symlink tmp file")
            FileOutputStream(tmp).use {
                it.write(bytes)
                it.fd.sync()
            }
            // Fail closed if the filesystem cannot replace a sibling in a single operation.
            replaceState(tmp.toPath(), stateFile.toPath())
            true
        }.onFailure {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }.getOrDefault(false)
    }

    companion object {
        internal fun replaceAtomically(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        private const val MAX_STATE_BYTES = 2 * 1024 * 1024 + 64 * 1024

        fun readAppVersionCode(context: Context): Long {
            val info = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }.getOrNull() ?: return ReleasePin.MIN_APP_VERSION_CODE
            return info.longVersionCode
        }
    }
}
