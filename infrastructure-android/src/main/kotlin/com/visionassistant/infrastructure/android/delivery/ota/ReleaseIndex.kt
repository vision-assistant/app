package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import java.io.File
import kotlinx.serialization.json.Json

/** Resolves exact filenames and digests from two APK assets, independent of mutable installation receipts. */
internal class ReleaseIndex(
    private val remote: HttpReleaseModelSource,
    private val profileProvider: () -> DeviceProfile,
    members: () -> ByteArray,
) {
    val profile by lazy(profileProvider)
    private val inventory by lazy {
        Json.decodeFromString<Map<String, Map<String, InstalledFile>>>(members().toString(Charsets.UTF_8))
    }

    data class Plan(
        val recipe: ResolvedDeliveryPlan,
        val members: Map<String, InstalledFile>,
    ) {
        val transferBytes = recipe.tasks.filterNot { it.embedded }.sumOf { it.expectedSizeBytes }
        val installedBytes = members.values.sumOf { it.bytes }
        val archiveScratch = recipe.tasks.filter { it.isTarGz }.maxOfOrNull { it.expectedSizeBytes } ?: 0L

        // Archive entries are extracted again, never resumed via HTTP or pre-verified as links.
        val reusableMembers = recipe.tasks.asSequence()
            .filterNot { it.isTarGz || it.embedded }
            .associate { it.relativeDestPath to members.getValue(it.relativeDestPath) }

        /** Reserve extraction space even when old staging paths happen to have the expected sizes. */
        fun additionalBytes(staging: File): Long = members.entries.sumOf { (path, meta) ->
            if (path !in reusableMembers) return@sumOf meta.bytes
            val complete = File(staging, path)
            val partial = File(staging, "$path.part")
            val retained = when {
                complete.isFile && complete.length() == meta.bytes -> meta.bytes
                partial.isFile -> partial.length().takeIf { it in 1L..meta.bytes } ?: 0L
                else -> 0L
            }
            meta.bytes - retained
        } + archiveScratch
    }

    fun selectTransferCatalog(pending: Boolean) = remote.setPendingTransferMode(pending)
    fun activeGeneration() = remote.activeGeneration()
    fun pendingGeneration() = remote.pendingGeneration()
    fun commitGeneration(expected: OtaGeneration) = remote.activatePendingOta(expected)

    fun currentSequence(): Long = remote.currentCatalogSeq()
    suspend fun checkUpdate() = remote.checkSignedOtaUpdate()
    fun activeVersion(): String = remote.activeReleaseVersion()
    fun activeCatalogSha(): String = remote.activeCatalogSha()
    fun targetVersion(pending: Boolean = false): String = if (pending) remote.transferReleaseVersion() else activeVersion()
    fun targetCatalogSha(pending: Boolean = false): String = if (pending) remote.transferCatalogSha() else activeCatalogSha()

    fun resolve(id: BundleId, device: DeviceProfile = profile, pending: Boolean = false): Plan {
        val recipe = remote.plan(id, device, pending = pending)
        require(recipe.version == targetVersion(pending))
        val expected = linkedMapOf<String, InstalledFile>()
        for (task in recipe.tasks) {
            if (task.isTarGz) {
                val table = checkNotNull(inventory[task.expectedSha256Hex]) {
                    "Unsupported runtime archive sha=${task.expectedSha256Hex}"
                }
                for ((path, entry) in table) {
                    if (task.entryFilter(path)) require(expected.put(path, entry) == null)
                }
            } else {
                val file = InstalledFile(task.expectedSizeBytes, task.expectedSha256Hex)
                require(expected.put(task.relativeDestPath, file) == null)
            }
        }
        require(expected.isNotEmpty())
        return Plan(recipe, expected)
    }

    /** A manual portable switch is a separate download, not a second first launch. */
    fun progressFor(
        device: DeviceProfile,
        plans: Map<BundleId, Plan>,
        switching: Boolean,
        pending: Boolean = false,
    ): InstallationProgress {
        val all = if (switching) setOf(BundleId.VLM) else BundleId.entries.toSet()
        val weights = all.associateWith { id -> (plans[id] ?: resolve(id, device, pending = pending)).transferBytes }
        return InstallationProgress(weights, plans.keys)
    }

    fun matches(id: BundleId, receipt: InstalledBundleReceipt, pending: Boolean = false): Boolean {
        val device = if (id == BundleId.VLM && receipt.installedTier == PortabilityTier.TIER_3_PORTABLE_ORT_LITERT)
            portable() else profile
        val plan = resolve(id, device, pending = pending)
        return receipt.version == plan.recipe.version && receipt.installedTier == plan.recipe.installedTier &&
            receipt.artifactFormat == plan.recipe.artifactFormat && receipt.members == plan.members &&
            receipt.runtimePlugin == plan.recipe.runtimePlugin && receipt.vlmModelId == plan.recipe.vlmModelId &&
            receipt.dspArch == plan.recipe.dspArch && receipt.backendLibrary == plan.recipe.backendLibrary
    }

    fun portable() = profile.copy(
        recommendedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
        htpSmokeProbePassed = false,
        genieRuntimeReady = false,
    )
}
