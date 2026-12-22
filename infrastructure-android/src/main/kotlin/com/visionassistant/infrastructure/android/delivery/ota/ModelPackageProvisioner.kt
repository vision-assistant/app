package com.visionassistant.infrastructure.android.delivery.ota

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.CatalogRevision
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.delivery.ota.InstallationSpace.MIB
import com.visionassistant.infrastructure.android.delivery.ota.InstallationSpace.RESERVE_BYTES
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.TransferWakeController
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class ModelPackageProvisioner(
    private val context: Context,
    private val prober: DeviceCapabilityProber,
    private val store: LocalModelStore,
    private val remoteSource: RemoteModelSource,
    private val releases: ReleaseIndex,
    private val transferPolicy: DownloadTransferPolicy = DownloadTransferPolicy(),
    private val networkGateOverride: ((Boolean) -> ProvisionStatus?)? = null,
    private val freeDiskBytesProvider: () -> Long = prober::freeDiskBytes,
) : ModelProvisioner {

    private val writer = Mutex()
    private val wakeController = TransferWakeController(context, transferPolicy)

    override suspend fun hasPriorInstall() = store.hasPriorInstall()

    override fun portableAlternativeBytes(): Long? {
        if (store.installedTier(BundleId.VLM) != PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) return null
        return releases.resolve(BundleId.VLM, releases.portable()).transferBytes.takeIf { it > 0L }
    }

    override fun ensurePortableVlm(wifiOnly: Boolean) =
        provisionBundles(listOf(BundleId.VLM), wifiOnly, usePortable = true)

    override suspend fun areAllRequiredBundlesVerified(): Boolean = withContext(Dispatchers.IO) {
        REQUIRED_BUNDLES.all { store.isBundleVerified(it) }
    }

    override suspend fun isWifiConnected(): Boolean = withContext(Dispatchers.IO) {
        val gate = if (networkGateOverride != null) networkGateOverride.invoke(true) else checkNetworkGate(true)
        gate == null
    }

    override fun ensureUpdateReady(target: CatalogRevision, wifiOnly: Boolean) =
        provisionBundles(REQUIRED_BUNDLES, wifiOnly, target = target)

    override fun probeDeviceProfile(): DeviceProfile = releases.profile

    override fun ensureAllBundlesReady(wifiOnly: Boolean): Flow<ProvisionProgress> =
        provisionBundles(REQUIRED_BUNDLES, wifiOnly)

    override suspend fun checkModelUpdates(wifiOnly: Boolean): OtaCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = releases.activeVersion()
        val currentSeq = releases.currentSequence()
        val networkFailure = if (networkGateOverride != null) {
            networkGateOverride.invoke(wifiOnly)
        } else {
            checkNetworkGate(wifiOnly)
        }
        when (networkFailure) {
            ProvisionStatus.WIFI_REQUIRED -> return@withContext OtaCheckResult(
                status = OtaCheckStatus.WIFI_REQUIRED,
                activeVersion = currentVersion,
                catalogSeq = currentSeq,
                messageVi = "Đang bật Chỉ tải qua Wi-Fi. Hãy kết nối Wi-Fi để kiểm tra cập nhật.",
            )
            null -> Unit
            else -> return@withContext OtaCheckResult(
                status = OtaCheckStatus.OFFLINE_FALLBACK,
                activeVersion = currentVersion,
                catalogSeq = currentSeq,
                messageVi = "Không có kết nối mạng. Hãy kiểm tra mạng rồi thử lại.",
            )
        }
        writer.withLock { releases.checkUpdate() }
    }

    private suspend fun <T> withTransferCatalog(target: CatalogRevision?, work: suspend (ModelSet?) -> T): T =
        writer.withLock {
            // Cancellation can race the atomic switch. A resumed request may already be active.
            val pending = target != null && releases.activeGeneration()?.revision != target
            if (pending) check(releases.pendingGeneration()?.revision == target)
            releases.selectTransferCatalog(pending)
            try {
                val candidate = if (pending) store.beginUpdate() else null
                if (candidate != null) check(candidate.generation?.revision == target)
                work(candidate)
            } finally {
                releases.selectTransferCatalog(false)
            }
        }

    private suspend fun completeInstall(targets: List<BundleId>, update: ModelSet?) {
        currentCoroutineContext().ensureActive()
        if (update != null && !store.commitUpdate(update)) {
            throw DeliveryInterrupted(ProvisionStatus.INTEGRITY_ERROR)
        }
        if (targets.any { !store.isBundleVerified(it) }) {
            throw DeliveryInterrupted(ProvisionStatus.INTEGRITY_ERROR)
        }
        if (REQUIRED_BUNDLES.all { store.isBundleVerified(it) }) pruneStagingVault()
    }

    private fun provisionBundles(
        targetBundles: List<BundleId>,
        wifiOnly: Boolean,
        usePortable: Boolean = false,
        target: CatalogRevision? = null,
    ): Flow<ProvisionProgress> = channelFlow {
        send(ProvisionProgress(ProvisionStatus.CHECKING))
        var percent = 0
        var active: BundleId? = null
        var scaleRef: InstallationProgress? = null
        fun currentNetworkFailure(): ProvisionStatus? =
            if (networkGateOverride != null) networkGateOverride.invoke(wifiOnly) else checkNetworkGate(wifiOnly)
        try {
            withTransferCatalog(target) { update ->
                val isPendingOta = update != null
                val missing = targetBundles.filter { id ->
                    !store.isReady(id, update) || usePortable && id == BundleId.VLM &&
                        store.installedTier(id) != PortabilityTier.TIER_3_PORTABLE_ORT_LITERT
                }
                if (missing.isEmpty()) {
                    completeInstall(targetBundles, update)
                    send(ProvisionProgress(ProvisionStatus.READY, 100))
                    return@withTransferCatalog
                }
                currentNetworkFailure()?.let { throw DeliveryInterrupted(it) }
                val device = if (usePortable) releases.portable() else releases.profile
                val plans = missing.associateWith { releases.resolve(it, device, pending = isPendingOta) }
                val staged = plans.mapValues { (id, plan) ->
                    if (update != null) return@mapValues update.directory(id)
                    val suffix = releases.activeCatalogSha().take(16)
                    File(store.stagingVaultRoot, "${id.wireId}-${plan.recipe.installedTier.name}-$suffix")
                }
                val keepNames = buildSet {
                    staged.values.forEach { add(it.name) }
                    missing.forEach { add("${it.wireId}_dl") }
                }
                try {
                    pruneStagingVault(keepNames)
                    for ((id, plan) in plans) store.reuse(id, staged.getValue(id), plan, update)
                    val required = plans.entries.sumOf { (id, plan) -> plan.additionalBytes(staged.getValue(id)) } +
                        RESERVE_BYTES
                    val free = freeDiskBytesProvider()
                    if (free < required) {
                        send(ProvisionProgress(ProvisionStatus.INSUFFICIENT_STORAGE,
                            requiredMb = (required + MIB - 1) / MIB, availableMb = free / MIB))
                        return@withTransferCatalog
                    }
                    val scale = releases.progressFor(device, plans, switching = usePortable, pending = isPendingOta)
                    scaleRef = scale
                    percent = scale.percent
                    wakeController.acquire().use {
                        for ((id, plan) in plans) {
                            currentNetworkFailure()?.let { throw DeliveryInterrupted(it) }
                            active = id
                            val dir = staged.getValue(id)
                            percent = transferAndVerifySingleBundle(
                                id = id,
                                device = device,
                                plan = plan,
                                dir = dir,
                                scale = scale,
                                initialPercent = percent,
                                update = update,
                                currentNetworkFailure = ::currentNetworkFailure,
                                emitProgress = { pct, progress ->
                                    percent = pct
                                    trySend(progress)
                                },
                                sendBlocking = { progress -> send(progress) },
                            )
                        }
                    }
                    completeInstall(targetBundles, update)
                    send(ProvisionProgress(ProvisionStatus.READY, 100, downloadedMb = scale.totalMb, totalMb = scale.totalMb))
                } finally {
                    for (dir in staged.values) {
                        store.clearPreVerified(dir)
                        runCatching { remoteSource.takeVerifiedFiles(dir.absolutePath) }
                    }
                }
            }
        } catch (halt: DeliveryInterrupted) {
            send(ProvisionProgress(halt.status, percent, activeBundle = active,
                downloadedMb = scaleRef?.downloadedMb ?: 0L, totalMb = scaleRef?.totalMb ?: 0L))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            val status = if (freeDiskBytesProvider() < RESERVE_BYTES) ProvisionStatus.INSUFFICIENT_STORAGE
                else ProvisionStatus.INTEGRITY_ERROR
            send(ProvisionProgress(status, percent, activeBundle = active,
                downloadedMb = scaleRef?.downloadedMb ?: 0L, totalMb = scaleRef?.totalMb ?: 0L))
        } catch (_: IllegalArgumentException) {
            send(ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR, percent, activeBundle = active,
                downloadedMb = scaleRef?.downloadedMb ?: 0L, totalMb = scaleRef?.totalMb ?: 0L))
        } catch (_: IllegalStateException) {
            send(ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR, percent, activeBundle = active,
                downloadedMb = scaleRef?.downloadedMb ?: 0L, totalMb = scaleRef?.totalMb ?: 0L))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun transferAndVerifySingleBundle(
        id: BundleId,
        device: DeviceProfile,
        plan: ReleaseIndex.Plan,
        dir: File,
        scale: InstallationProgress,
        initialPercent: Int,
        update: ModelSet?,
        currentNetworkFailure: () -> ProvisionStatus?,
        emitProgress: (Int, ProvisionProgress) -> Unit,
        sendBlocking: suspend (ProvisionProgress) -> Unit,
    ): Int {
        var percent = initialPercent
        sendBlocking(ProvisionProgress(ProvisionStatus.DOWNLOADING, percent, activeBundle = id,
            downloadedMb = scale.downloadedMb, totalMb = scale.totalMb))
        val recheckNs = transferPolicy.networkRecheckMs * NANOS_PER_MILLISECOND
        var nextCheckNs = System.nanoTime()
        var result: RemoteDeliveryStatus? = null
        var watchdogFailure: ProvisionStatus? = null
        coroutineScope {
            val transferJob = launch {
                result = remoteSource.downloadAndStageBundle(
                    id, device, dir.absolutePath, store.stagingVaultRoot.absolutePath,
                ) { done, _ ->
                    val now = System.nanoTime()
                    if (now - nextCheckNs >= 0L) {
                        currentNetworkFailure()?.let { throw DeliveryInterrupted(it) }
                        nextCheckNs = now + recheckNs
                    }
                    val pct = scale.record(id, done)
                    if (pct > percent) {
                        percent = pct
                        emitProgress(pct, ProvisionProgress(ProvisionStatus.DOWNLOADING, pct, activeBundle = id,
                            downloadedMb = scale.downloadedMb, totalMb = scale.totalMb))
                    }
                }
            }
            val watchdogJob = launch {
                while (transferJob.isActive) {
                    delay(transferPolicy.networkRecheckMs)
                    val gateFailure = currentNetworkFailure()
                    if (gateFailure != null) {
                        watchdogFailure = gateFailure
                        transferJob.cancel(CancellationException("Network gate lost: $gateFailure"))
                        break
                    }
                }
            }
            transferJob.join()
            watchdogJob.cancel()
        }
        if (result !is RemoteDeliveryStatus.Success) watchdogFailure?.let {
            throw DeliveryInterrupted(it)
        }
        val deliveryResult = result ?: throw DeliveryInterrupted(ProvisionStatus.NETWORK_ERROR)
        if (deliveryResult is RemoteDeliveryStatus.Failed) {
            val failure = mapDeliveryError(deliveryResult.errorCode)
            // ReleaseTransfer discards only the failed file. Other shards remain resumable.
            // An interrupted extraction can leave extra members, so restart that archive.
            if (deliveryResult.errorCode == DeliveryErrorCode.ARCHIVE_EXTRACT_FAILED) {
                dir.deleteRecursively()
                File(store.stagingVaultRoot, "${id.wireId}_dl").deleteRecursively()
            }
            throw DeliveryInterrupted(failure)
        }
        sendBlocking(ProvisionProgress(ProvisionStatus.VERIFYING, percent, activeBundle = id,
            downloadedMb = scale.downloadedMb, totalMb = scale.totalMb))
        val preVerified = remoteSource.takeVerifiedFiles(dir.absolutePath)
        val ok = if (update != null) {
            store.sealStagedBundle(dir, id, plan.recipe, preVerified, update)
        } else {
            store.activate(dir, id, plan.recipe, preVerified)
        }
        if (!ok) {
            // A corrupt or unexpected file would otherwise poison every subsequent retry.
            dir.deleteRecursively()
            throw DeliveryInterrupted(ProvisionStatus.INTEGRITY_ERROR)
        }
        return scale.record(id, plan.transferBytes)
    }

    private fun pruneStagingVault(keepNames: Set<String> = emptySet()) {
        val children = store.stagingVaultRoot.listFiles() ?: return
        for (child in children) {
            if (child.name !in keepNames) {
                child.deleteRecursively()
            }
        }
    }

    private fun checkNetworkGate(wifiOnly: Boolean): ProvisionStatus? {
        val cm = runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return ProvisionStatus.NETWORK_ERROR
        val network = runCatching { cm.activeNetwork }.getOrNull() ?: return ProvisionStatus.NETWORK_ERROR
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return ProvisionStatus.NETWORK_ERROR
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return ProvisionStatus.NETWORK_ERROR
        }
        if (wifiOnly) {
            val allowedTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!allowedTransport) {
                return ProvisionStatus.WIFI_REQUIRED
            }
        }
        return null
    }

    private fun mapDeliveryError(code: DeliveryErrorCode): ProvisionStatus = when (code) {
        DeliveryErrorCode.WIFI_REQUIRED -> ProvisionStatus.WIFI_REQUIRED
        DeliveryErrorCode.INSUFFICIENT_STORAGE -> ProvisionStatus.INSUFFICIENT_STORAGE
        DeliveryErrorCode.INTEGRITY_MISMATCH,
        DeliveryErrorCode.ARCHIVE_EXTRACT_FAILED,
        -> ProvisionStatus.INTEGRITY_ERROR
        DeliveryErrorCode.NETWORK_UNAVAILABLE,
        DeliveryErrorCode.HTTP_ERROR,
        DeliveryErrorCode.BUNDLE_NOT_FOUND,
        DeliveryErrorCode.IO_ERROR,
        -> ProvisionStatus.NETWORK_ERROR
    }

    companion object {
        private val REQUIRED_BUNDLES = listOf(BundleId.RUNTIME, BundleId.SPECIALISTS, BundleId.VLM)
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
