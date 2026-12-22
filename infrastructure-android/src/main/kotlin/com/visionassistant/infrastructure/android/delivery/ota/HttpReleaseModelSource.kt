package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.DigestMismatchException
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.HttpStatusException
import com.visionassistant.infrastructure.android.delivery.transport.ReleaseHttpClient
import com.visionassistant.infrastructure.android.delivery.transport.ReleaseTransfer
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal class HttpReleaseModelSource(
    private val releaseBaseUrl: String,
    private val initialCatalog: ReleaseCatalogSource,
    private val policy: DownloadTransferPolicy = DownloadTransferPolicy(),
    private val otaStore: OtaReleaseStore? = null,
    private val allowLoopbackForTests: Boolean = false,
) : RemoteModelSource {

    private val hasValidBaseUrl: Boolean =
        releaseBaseUrl.startsWith("http://") || releaseBaseUrl.startsWith("https://")

    private val http = ReleaseHttpClient(policy, allowLoopback = allowLoopbackForTests)
    private val transfer = ReleaseTransfer(policy, http)
    private val json = Json { ignoreUnknownKeys = true }
    private val verifiedFilesByStagingDir = ConcurrentHashMap<String, ConcurrentHashMap<String, InstalledFile>>()

    @Volatile
    private var cachedCatalog: ReleaseCatalogDto? = null

    @Volatile
    private var pendingTransferMode: Boolean = false

    internal fun setPendingTransferMode(enabled: Boolean) {
        pendingTransferMode = enabled
    }

    internal fun isPendingTransferMode(): Boolean = pendingTransferMode

    override suspend fun checkAvailability(bundleId: BundleId): RemoteDeliveryStatus =
        withContext(Dispatchers.IO) {
            if (!hasValidBaseUrl) return@withContext RemoteDeliveryStatus.Failed(DeliveryErrorCode.NETWORK_UNAVAILABLE)
            runCatching {
                val catalog = fetchActiveCatalog()
                if (ReleaseTierPlanner.hasBundleContent(catalog, bundleId)) {
                    RemoteDeliveryStatus.Success(0L)
                } else {
                    RemoteDeliveryStatus.Failed(DeliveryErrorCode.BUNDLE_NOT_FOUND)
                }
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                RemoteDeliveryStatus.Failed(classifyNetworkError(err))
            }
        }

    override suspend fun downloadAndStageBundle(
        bundleId: BundleId,
        profile: DeviceProfile,
        stagingUnpackDirPath: String,
        downloadPartDirPath: String,
        onBytesProgress: (Long, Long) -> Unit,
    ): RemoteDeliveryStatus = withContext(Dispatchers.IO) {
        if (!hasValidBaseUrl) return@withContext RemoteDeliveryStatus.Failed(DeliveryErrorCode.NETWORK_UNAVAILABLE)
        runCatching {
            val catalog = fetchTransferCatalog()
            val plan = resolveDeliveryPlan(catalog, bundleId, profile)
                ?: return@withContext RemoteDeliveryStatus.Failed(DeliveryErrorCode.BUNDLE_NOT_FOUND)

            val stageDir = File(stagingUnpackDirPath).apply { mkdirs() }
            val cacheDir = File(downloadPartDirPath, "${bundleId.wireId}_dl").apply { mkdirs() }
            val canonicalStage = stageDir.canonicalPath + File.separator
            val verifiedMap = ConcurrentHashMap<String, InstalledFile>()
            val transferred = BundleTransfer.run(plan.tasks, onBytesProgress, policy) { task, onChunk ->
                stageTransferTask(task, stageDir, cacheDir, canonicalStage, verifiedMap, onChunk)
            }
            verifiedFilesByStagingDir[stageDir.canonicalPath] = verifiedMap
        cacheDir.deleteRecursively()

            RemoteDeliveryStatus.Success(
                bytesWritten = transferred,
                installedTier = plan.installedTier,
                artifactFormat = plan.artifactFormat,
                backendLibrary = plan.backendLibrary,
                runtimePlugin = plan.runtimePlugin,
                dspArch = plan.dspArch,
                vlmModelId = plan.vlmModelId,
            )
        }.getOrElse { err ->
            if (err is CancellationException || err is DeliveryInterrupted) throw err
            RemoteDeliveryStatus.Failed(classifyError(err))
        }
    }

    private suspend fun stageTransferTask(
        task: StagedDownloadTask,
        stageDir: File,
        cacheDir: File,
        canonicalStage: String,
        verifiedMap: ConcurrentHashMap<String, InstalledFile>,
        onChunk: (Long, Long) -> Unit,
    ) {
        val dest = if (task.isTarGz) File(cacheDir, File(task.remotePath).name) else {
            File(stageDir, task.relativeDestPath).also {
                require(it.canonicalPath.startsWith(canonicalStage))
                it.parentFile?.mkdirs()
            }
        }
        transfer.download(
            urlStr = buildTransferUrl(task.remotePath),
            destFile = dest,
            expectedSize = task.expectedSizeBytes,
            expectedSha256Hex = task.expectedSha256Hex,
            onChunk = onChunk,
        )
        if (!task.isTarGz) {
            verifiedMap[task.relativeDestPath] = InstalledFile(task.expectedSizeBytes, task.expectedSha256Hex.lowercase())
        }
        if (task.isTarGz) {
            dest.inputStream().use { ins ->
                RuntimeArchive.extract(
                    rawInput = ins,
                    sourceName = dest.name,
                    destDir = stageDir,
                    entryFilter = task.entryFilter,
                )
            }
            dest.delete()
        }
    }

    internal fun activeReleaseVersion(): String =
        otaStore?.activeOtaRelease()?.manifest?.activeVersion ?: RELEASE_VERSION

    internal fun activeCatalogSha(): String =
        otaStore?.activeOtaRelease()?.manifest?.catalogSha256 ?: CATALOG_SHA

    internal fun currentCatalogSeq(): Long =
        otaStore?.currentGateConfig()?.minAcceptedCatalogSeq ?: ReleasePin.CATALOG_SEQ

    private fun effectiveBaseUrl(): String =
        otaStore?.activeOtaRelease()?.releaseBaseUrl ?: releaseBaseUrl

    private fun transferRelease() =
        if (pendingTransferMode) otaStore?.pendingOtaRelease() ?: otaStore?.activeOtaRelease()
        else otaStore?.activeOtaRelease()

    internal fun transferReleaseVersion(): String =
        transferRelease()?.manifest?.activeVersion ?: activeReleaseVersion()

    internal fun transferCatalogSha(): String =
        transferRelease()?.manifest?.catalogSha256 ?: activeCatalogSha()

    private fun transferBaseUrl(): String =
        transferRelease()?.releaseBaseUrl ?: effectiveBaseUrl()

    internal suspend fun checkSignedOtaUpdate(): OtaCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = activeReleaseVersion()
        val config = otaStore?.currentGateConfig()
            ?: OtaGateConfig(allowLoopbackForTests = allowLoopbackForTests)
        val allowLoopback = allowLoopbackForTests || config.allowLoopbackForTests
        try {
            SignedOtaValidator.validateReleaseEndpoint(config.channelUrl, config.pinnedRepository, allowLoopback)
            val manifestRaw = http.readDocument(config.channelUrl, MAX_OTA_MANIFEST_BYTES).toString(Charsets.UTF_8)
            val manifest = json.decodeFromString(SignedChannelManifestDto.serializer(), manifestRaw)
            when (SignedOtaValidator.validateManifest(manifest, config)) {
                is ManifestVerificationResult.UpToDate -> otaResult(
                    OtaCheckStatus.UP_TO_DATE, currentVersion, config.minAcceptedCatalogSeq,
                    "Ứng dụng đang ở phiên bản mới nhất.",
                )
                is ManifestVerificationResult.Rejected -> otaResult(
                    OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                    "Bản cập nhật chưa tương thích với máy này. Ứng dụng tiếp tục dùng phiên bản hiện tại.",
                )
                is ManifestVerificationResult.UpdateReady -> verifyAndStageOta(manifestRaw, manifest, config, allowLoopback, currentVersion)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: DigestMismatchException) {
            otaResult(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                "Bản cập nhật không hợp lệ. Ứng dụng tiếp tục dùng phiên bản hiện tại.")
        } catch (_: IOException) {
            otaResult(OtaCheckStatus.OFFLINE_FALLBACK, currentVersion, config.minAcceptedCatalogSeq,
                "Không thể kết nối mạng để kiểm tra cập nhật. Vui lòng thử lại sau.")
        } catch (_: SerializationException) {
            otaResult(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                "Chưa thể kiểm tra cập nhật lúc này. Vui lòng thử lại sau.")
        } catch (_: IllegalArgumentException) {
            otaResult(OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                "Chưa thể kiểm tra cập nhật lúc này. Vui lòng thử lại sau.")
        }
    }

    private fun verifyAndStageOta(
        manifestRaw: String,
        manifest: SignedChannelManifestDto,
        config: OtaGateConfig,
        allowLoopback: Boolean,
        currentVersion: String,
    ): OtaCheckResult {
        val revisionBase = SignedOtaValidator.buildRevisionBaseUrl(config.channelUrl, manifest, allowLoopback)
        val catalogUrl = "${revisionBase.trimEnd('/')}/${manifest.activeCatalog.trimStart('/')}"
        SignedOtaValidator.validateReleaseEndpoint(catalogUrl, config.pinnedRepository, allowLoopback)
        val catalogBytes = http.readDocument(catalogUrl, MAX_OTA_CATALOG_BYTES)
        SignedOtaValidator.verifyCatalogDocument(catalogBytes, manifest, config, json)
            ?: return otaResult(
                OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                "Bản cập nhật chưa tương thích với thiết bị này. Ứng dụng vẫn hoạt động bình thường.",
            )
        val staged = otaStore?.stagePendingOta(manifestRaw, manifest, catalogBytes, revisionBase) ?: true
        if (!staged) {
            return otaResult(
                OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE, currentVersion, config.minAcceptedCatalogSeq,
                "Chưa thể áp dụng bản cập nhật lúc này. Vui lòng thử lại sau.",
            )
        }
        return OtaCheckResult(
            OtaCheckStatus.UPDATE_AVAILABLE, manifest.activeVersion, manifest.catalogSeq,
            "Đã có bản cập nhật mới. Chạm để cập nhật ngay.",
            catalogSha256 = manifest.catalogSha256,
        )
    }

    internal fun activeGeneration(): OtaGeneration? =
        otaStore?.activeOtaRelease()?.takeIf { it.groupedStorage }?.let { OtaGeneration(it.manifest) }

    internal fun pendingGeneration(): OtaGeneration? =
        otaStore?.pendingOtaRelease()?.let { OtaGeneration(it.manifest) }

    @Synchronized
    internal fun activatePendingOta(expected: OtaGeneration): Boolean {
        val promoted = otaStore?.acceptPendingOta(expected) == true
        if (promoted) cachedCatalog = null
        return promoted
    }

    internal fun pendingReleaseVersion(): String? =
        otaStore?.pendingOtaRelease()?.manifest?.activeVersion

    private fun otaResult(status: OtaCheckStatus, version: String, seq: Long, msg: String) =
        OtaCheckResult(status = status, activeVersion = version, catalogSeq = seq, messageVi = msg)

    @Synchronized
    internal fun fetchActiveCatalog(): ReleaseCatalogDto {
        cachedCatalog?.let { return it }
        otaStore?.activeOtaRelease()?.let { verified ->
            cachedCatalog = verified.catalog
            return verified.catalog
        }
        val resolved = initialCatalog.load()
        cachedCatalog = resolved
        return resolved
    }

    internal fun fetchTransferCatalog(): ReleaseCatalogDto {
        if (pendingTransferMode) {
            otaStore?.pendingOtaRelease()?.let { return it.catalog }
        }
        return fetchActiveCatalog()
    }

    internal fun resolveDeliveryPlan(
        catalog: ReleaseCatalogDto,
        bundleId: BundleId,
        profile: DeviceProfile,
    ): ResolvedDeliveryPlan? = ReleaseTierPlanner.resolveDeliveryPlan(catalog, bundleId, profile)

    internal fun plan(bundleId: BundleId, profile: DeviceProfile, pending: Boolean = false): ResolvedDeliveryPlan {
        val cat = if (pending) otaStore?.pendingOtaRelease()?.catalog ?: fetchActiveCatalog() else fetchActiveCatalog()
        return requireNotNull(resolveDeliveryPlan(cat, bundleId, profile)) { "Bundle unavailable" }
    }

    private fun buildTransferUrl(relOrAbs: String): String {
        ReleaseTierPlanner.requireSafePath(relOrAbs)
        return "${transferBaseUrl().trimEnd('/')}/${relOrAbs.trimStart('/')}"
    }

    override fun takeVerifiedFiles(stagingUnpackDirPath: String): Map<String, InstalledFile> =
        verifiedFilesByStagingDir.remove(File(stagingUnpackDirPath).canonicalPath).orEmpty()

    private fun classifyNetworkError(t: Throwable): DeliveryErrorCode = when (t) {
        is HttpStatusException -> DeliveryErrorCode.HTTP_ERROR
        is DigestMismatchException -> DeliveryErrorCode.INTEGRITY_MISMATCH
        else -> DeliveryErrorCode.NETWORK_UNAVAILABLE
    }

    private fun classifyError(t: Throwable): DeliveryErrorCode = when (t) {
        is SecurityException, is java.util.zip.ZipException -> DeliveryErrorCode.ARCHIVE_EXTRACT_FAILED
        is IllegalArgumentException -> DeliveryErrorCode.INTEGRITY_MISMATCH
        is DigestMismatchException -> DeliveryErrorCode.INTEGRITY_MISMATCH
        is HttpStatusException -> DeliveryErrorCode.HTTP_ERROR
        is IOException -> DeliveryErrorCode.NETWORK_UNAVAILABLE
        else -> DeliveryErrorCode.IO_ERROR
    }

    companion object {
        private const val MAX_OTA_MANIFEST_BYTES = 64 * 1024
        private const val MAX_OTA_CATALOG_BYTES = 2 * 1024 * 1024
        const val RELEASE_VERSION = ReleasePin.VERSION
        const val CATALOG_SHA = ReleasePin.CATALOG_SHA
        const val DEFAULT_RELEASE_BASE_URL = ReleasePin.BASE_URL
    }
}
