package com.visionassistant.infrastructure.android.delivery.ota

import android.content.Context
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.infrastructure.android.catalog.ModelCatalogDto
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.inference.NativeLibraries
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Only this process publishes bundles. Each operation takes a single snapshot of the current model set. */
internal class LocalModelStore(
    private val home: File,
    private val releases: ReleaseIndex,
    private val policyText: () -> String,
) : ModelStore {
    constructor(context: Context, releases: ReleaseIndex) : this(context.noBackupFilesDir, releases, {
        context.assets.open(AssetPaths.MODEL_CATALOG).bufferedReader().use { it.readText() }
    })

    private val sets = ModelSets(home, releases)
    private val locks = BundleId.entries.associateWith { Mutex() }
    private val preVerifiedByStaging = ConcurrentHashMap<String, ConcurrentHashMap<String, InstalledFile>>()
    val stagingVaultRoot by lazy { File(home, "staging").apply { mkdirs() } }
    private val parser = Json { ignoreUnknownKeys = true }
    private val catalog by lazy {
        val text = policyText()
        parser.decodeFromString(ModelCatalogDto.serializer(), text).toDomain().also {
            require(it.descriptors.keys == ModelRole.entries.toSet())
            val yoloThresholds = it.descriptors.getValue(ModelRole.OBJECT_DETECTOR).perClassThresholds.size
            require(yoloThresholds == 0 || yoloThresholds == 80 || yoloThresholds == 365)
            val money = it.descriptors.getValue(ModelRole.BANKNOTE_FUSION)
            require(money.banknoteHead != null && money.classifierInputPx == 224)
            require(money.inputWidthPx == 640 && money.inputHeightPx == 640)
            require(it.lockedVlmModelId == ModelRole.VISION_LANGUAGE.wireId)
        }
    }

    override suspend fun loadCatalog(): ModelCatalog = withContext(Dispatchers.IO) { catalog }

    override suspend fun isBundleVerified(bundleId: BundleId): Boolean = withContext(Dispatchers.IO) {
        locks.getValue(bundleId).withLock {
            val active = sets.active()
            val receipt = active.verified[bundleId]
            if (receipt != null && receipt.catalogSha256 == releases.activeCatalogSha() &&
                receipt.version == releases.activeVersion()) return@withLock active === sets.active()
            active.verified.remove(bundleId)
            val checked = active.files.recover(bundleId) ?: return@withLock false
            if (active !== sets.active()) return@withLock false
            active.verified[bundleId] = checked
            true
        }
    }

    fun beginUpdate() = sets.candidate()

    suspend fun isReady(id: BundleId, update: ModelSet?): Boolean =
        if (update == null) isBundleVerified(id) else sets.resume(update, id)

    fun commitUpdate(update: ModelSet): Boolean = sets.commit(update)

    fun retireAfterSmoke(revision: String) {
        val active = sets.active()
        if (active.generation == null || revision != healthRevision(active)) return
        try {
            sets.retireOlderSets(active)
        } catch (_: java.io.IOException) {
            // An open file must not reject six valid smoke results. Cleanup retries on next startup.
        } catch (_: SecurityException) {
            // Keep the verified set and retry cleanup later.
        }
    }

    suspend fun hasPriorInstall(): Boolean = withContext(Dispatchers.IO) {
        val active = sets.active()
        val expectedSha = releases.activeCatalogSha()
        val expectedVersion = releases.activeVersion()
        BundleId.entries.any { id ->
            active.files.receipt(active.directory(id))?.let {
                it.catalogSha256 != expectedSha ||
                    it.version != expectedVersion
            } == true
        }
    }

    private fun stagingAllowed(id: BundleId, staging: File, update: ModelSet?): Boolean =
        if (update == null) staging.canonicalFile.parentFile == stagingVaultRoot.canonicalFile
        else update !== sets.active() && staging == update.directory(id)

    suspend fun reuse(
        id: BundleId,
        staging: File,
        plan: ReleaseIndex.Plan,
        update: ModelSet? = null,
    ): Long = withContext(Dispatchers.IO) {
        locks.getValue(id).withLock {
            require(stagingAllowed(id, staging, update))
            if (plan.reusableMembers.isEmpty()) return@withLock 0L
            val stagedMap = preVerifiedByStaging.computeIfAbsent(staging.canonicalPath) { ConcurrentHashMap() }
            sets.active().files.reuse(id, staging, plan.reusableMembers, stagedMap)
        }
    }

    fun clearPreVerified(staging: File) {
        runCatching { preVerifiedByStaging.remove(staging.canonicalPath) }
    }

    val coreReady: Boolean get() {
        val receipts = sets.loaded()?.verified ?: return false
        return receipts.containsKey(BundleId.RUNTIME) && receipts.containsKey(BundleId.SPECIALISTS)
    }

    fun installedTier(id: BundleId) = sets.loaded()?.verified?.get(id)?.installedTier

    fun healthRevision(): String = healthRevision(sets.active())

    private fun healthRevision(active: ModelSet) = BundleId.entries.joinToString(
        separator = "|",
        prefix = active.generation?.let { "seq=${it.sequence}|" }.orEmpty(),
    ) { id ->
        val receipt = checkNotNull(active.verified[id])
        listOf(id.wireId, receipt.catalogSha256, receipt.version, receipt.installedAtEpochMs,
            receipt.installedTier, receipt.runtimePlugin, receipt.backendLibrary, receipt.dspArch).joinToString(":")
    }

    override suspend fun getDescriptor(modelId: ModelRole): ModelDescriptor = withContext(Dispatchers.IO) {
        val base = catalog.descriptors.getValue(modelId)
        val bundle = if (modelId == ModelRole.VISION_LANGUAGE) BundleId.VLM else BundleId.SPECIALISTS
        val active = sets.active()
        val runtime = active.verified[BundleId.RUNTIME] ?: return@withContext base
        val model = active.verified[bundle] ?: return@withContext base
        val ort = modelId == ModelRole.TEXT_TO_SPEECH
        val revision = listOf(model.catalogSha256, model.version, modelId.wireId, model.installedTier.name,
            model.dspArch, runtime.installedTier.name, runtime.dspArch).joinToString(":")
        return@withContext base.copy(
            runtimePlugin = if (ort) base.runtimePlugin else model.runtimePlugin.ifBlank { base.runtimePlugin },
            artifactRootPath = active.directory(bundle).absolutePath,
            runtimeRootPath = active.directory(BundleId.RUNTIME).absolutePath,
            installedTier = model.installedTier,
            artifactFormat = if (ort) "onnx" else model.artifactFormat,
            backendLibrary = if (ort) NativeLibraries.ONNX_RUNTIME else model.backendLibrary,
            dspArch = model.dspArch.ifBlank { runtime.dspArch },
            bundleVersion = revision,
        )
    }

    /** Staging for a signed update is in its private generation and never aliases the active set. */
    suspend fun sealStagedBundle(
        staging: File,
        id: BundleId,
        recipe: ResolvedDeliveryPlan,
        preVerified: Map<String, InstalledFile> = emptyMap(),
        update: ModelSet? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        locks.getValue(id).withLock {
            if (!staging.isDirectory || !stagingAllowed(id, staging, update)) {
                preVerifiedByStaging.remove(staging.canonicalPath)
                return@withLock false
            }
            val reused = preVerifiedByStaging.remove(staging.canonicalPath).orEmpty()
            val combinedPreVerified = if (reused.isEmpty()) preVerified else reused + preVerified
            val meta = InstalledBundleReceipt(
                bundleId = id.wireId,
                version = recipe.version,
                installedAtEpochMs = System.currentTimeMillis(),
                installedTier = recipe.installedTier,
                artifactFormat = recipe.artifactFormat,
                backendLibrary = recipe.backendLibrary,
                runtimePlugin = recipe.runtimePlugin,
                dspArch = recipe.dspArch,
                vlmModelId = recipe.vlmModelId,
            )
            val files = (update ?: sets.active()).files
            if (!files.seal(staging, id, meta, combinedPreVerified)) return@withLock false
            if (update != null) update.verified[id] = files.receipt(staging) ?: return@withLock false
            true
        }
    }

    /** Only initial installation and an explicit portable switch replace an individual directory. */
    private suspend fun publishSealedBundle(staging: File, id: BundleId): Boolean = withContext(Dispatchers.IO) {
        val active = sets.active()
        val files = active.files
        locks.getValue(id).withLock {
            if (!staging.isDirectory || staging.canonicalFile.parentFile != stagingVaultRoot.canonicalFile) {
                return@withLock false
            }
            val sealed = files.receipt(staging) ?: return@withLock false
            if (!files.publish(id, staging)) return@withLock false
            active.verified[id] = sealed
            files.finish(id)
            true
        }
    }

    /** The public inference port cannot write releases or back-propagate runtime fallbacks to disk. */
    suspend fun activate(
        staging: File,
        id: BundleId,
        recipe: ResolvedDeliveryPlan,
        preVerified: Map<String, InstalledFile> = emptyMap(),
    ): Boolean = sealStagedBundle(staging, id, recipe, preVerified) &&
        publishSealedBundle(staging, id)
}
