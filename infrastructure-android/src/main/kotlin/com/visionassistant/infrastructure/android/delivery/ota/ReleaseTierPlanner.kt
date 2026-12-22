package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.catalog.GenieCompatibility
import com.visionassistant.infrastructure.android.delivery.transport.DigestMismatchException
import com.visionassistant.infrastructure.android.inference.NativeLibraries
import java.io.File

internal data class ResolvedDeliveryPlan(
    val version: String,
    val installedTier: PortabilityTier,
    val artifactFormat: String,
    val backendLibrary: String,
    val runtimePlugin: String,
    val dspArch: String,
    val vlmModelId: String,
    val tasks: List<StagedDownloadTask>,
)

/** Selects per-SoC/tier release artifacts and normalizes staged destination paths. */
internal object ReleaseTierPlanner {
    private val SPECIALIST_MODELS = listOf(
        ModelRole.OBJECT_DETECTOR,
        ModelRole.TRAFFIC_SIGN,
        ModelRole.BANKNOTE_FUSION,
        ModelRole.SPEECH_TO_TEXT,
        ModelRole.TEXT_TO_SPEECH,
    )

    private val SHARED_AUX_FILES = setOf(
        "labels.json",
        "tokenizer.json",
        "voice_config.json",
    )

    fun hasBundleContent(catalog: ReleaseCatalogDto, bundleId: BundleId): Boolean = when (bundleId) {
        BundleId.RUNTIME -> catalog.runtimePackages.isNotEmpty()
        BundleId.SPECIALISTS -> SPECIALIST_MODELS.all { m -> m.allWireIds.any { it in catalog.bundles } }
        BundleId.VLM -> ModelRole.VISION_LANGUAGE.wireId in catalog.bundles
    }

    fun resolveDeliveryPlan(
        catalog: ReleaseCatalogDto,
        bundleId: BundleId,
        profile: DeviceProfile,
    ): ResolvedDeliveryPlan? {
        val htpVariantKey = DeviceCapabilityProber.variantKey(profile.socFamilyKey, profile.htpArch)
        val dspArch = resolveDspArchLower(profile.htpArch)
        val result = when (bundleId) {
            BundleId.RUNTIME -> resolveRuntimeDeliveryPlan(catalog, profile, htpVariantKey, dspArch)
            BundleId.VLM -> resolveVlmDeliveryPlan(catalog, profile, htpVariantKey, dspArch)
            BundleId.SPECIALISTS -> resolveSpecialistsDeliveryPlan(catalog, profile, htpVariantKey, dspArch)
        } ?: return null
        if (result.tasks.isEmpty()) return null
        val unique = result.tasks.groupBy { if (it.isTarGz) it.remotePath else it.relativeDestPath }.values.map { group ->
            val item = group.first()
            if (!item.expectedSha256Hex.matches(ReleaseManifestParser.HEX_DIGEST) || item.expectedSizeBytes <= 0 ||
                group.any { it.expectedSha256Hex != item.expectedSha256Hex || it.expectedSizeBytes != item.expectedSizeBytes }
            ) {
                throw DigestMismatchException("Invalid or ambiguous bundle entry")
            }
            requireSafePath(item.remotePath)
            if (!item.isTarGz) requireSafePath(item.relativeDestPath)
            item
        }
        return result.copy(tasks = unique)
    }

    fun requireSafePath(value: String) {
        require(value.isNotBlank() && value.split('/').all { it.isNotBlank() && it != "." && it != ".." })
        require(Regex("""[A-Za-z0-9_./+-]+""").matches(value))
    }

    private fun resolveRuntimeDeliveryPlan(
        catalog: ReleaseCatalogDto,
        profile: DeviceProfile,
        htpVariantKey: String?,
        dspArch: String,
    ): ResolvedDeliveryPlan? {
        val tier = profile.recommendedTier
        val tasks = mutableListOf<StagedDownloadTask>()
        catalog.runtimePackages["espeak-ng-data"]?.let { pkg ->
            tasks += StagedDownloadTask(
                remotePath = pkg.path,
                relativeDestPath = "",
                expectedSizeBytes = pkg.sizeBytes,
                expectedSha256Hex = pkg.sha256,
                isTarGz = true,
                entryFilter = { entry ->
                    val clean = entry.removePrefix("./")
                    clean.startsWith("espeak-ng-data/") && !clean.startsWith("lib/") && !clean.endsWith(".so")
                },
            )
        }
        if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN && dspArch.isNotBlank()) {
            resolveDspRuntimePackage(catalog, htpVariantKey, dspArch)?.let { pkg ->
                tasks += StagedDownloadTask(
                    remotePath = pkg.path,
                    relativeDestPath = "",
                    expectedSizeBytes = pkg.sizeBytes,
                    expectedSha256Hex = pkg.sha256,
                    isTarGz = true,
                    entryFilter = { entry ->
                        val clean = entry.removePrefix("./")
                        clean.startsWith("dsp/$dspArch/") && !clean.startsWith("lib/")
                    },
                )
            }
        }
        if (tasks.isEmpty()) return null
        return ResolvedDeliveryPlan(
            version = catalog.version,
            installedTier = tier,
            artifactFormat = if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) "dsp_skel_and_espeak" else "espeak_data",
            backendLibrary = if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) NativeLibraries.QNN_HTP else NativeLibraries.ONNX_RUNTIME,
            runtimePlugin = if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) "qairt_geniex" else "portable_ort_llamacpp",
            dspArch = if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) dspArch else "",
            vlmModelId = "",
            tasks = tasks,
        )
    }

    private fun resolveVlmDeliveryPlan(
        catalog: ReleaseCatalogDto,
        profile: DeviceProfile,
        htpVariantKey: String?,
        dspArch: String,
    ): ResolvedDeliveryPlan? {
        val vlmBundle = catalog.bundles[ModelRole.VISION_LANGUAGE.wireId] ?: return null
        val useHtpVlm = GenieCompatibility.eligible(profile) && htpVariantKey != null
        return if (useHtpVlm) {
            val tierObj = vlmBundle.tiers["tier1_htp"] ?: return null
            val variant = tierObj.variants[htpVariantKey] ?: return null
            val tasks = (tierObj.sharedFiles + variant.files).map { file ->
                val rel = stripPrefixAfterMarker(file.path, vlmBundle.bundleVersion)
                    .removePrefix("shared/")
                    .removePrefix("htp-$dspArch/")
                    .removePrefix("$htpVariantKey/")
                StagedDownloadTask(
                    remotePath = file.path,
                    relativeDestPath = rel,
                    expectedSizeBytes = file.sizeBytes,
                    expectedSha256Hex = file.sha256,
                )
            }
            ResolvedDeliveryPlan(
                version = catalog.version,
                installedTier = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN,
                artifactFormat = "bin",
                backendLibrary = GenieCompatibility.PLUGIN,
                runtimePlugin = "geniex_qairt",
                dspArch = dspArch,
                vlmModelId = ModelRole.VISION_LANGUAGE.wireId,
                tasks = tasks,
            )
        } else {
            val ggufTier = vlmBundle.tiers["tier3_gguf"] ?: return null
            val tasks = ggufTier.files.map { file ->
                StagedDownloadTask(
                    remotePath = file.path,
                    relativeDestPath = File(file.path).name,
                    expectedSizeBytes = file.sizeBytes,
                    expectedSha256Hex = file.sha256,
                )
            }
            ResolvedDeliveryPlan(
                version = catalog.version,
                installedTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
                artifactFormat = "gguf",
                backendLibrary = NativeLibraries.MTMD,
                runtimePlugin = "llamacpp_mtmd",
                dspArch = "",
                vlmModelId = ModelRole.VISION_LANGUAGE.wireId,
                tasks = tasks,
            )
        }
    }

    private fun resolveSpecialistsDeliveryPlan(
        catalog: ReleaseCatalogDto,
        profile: DeviceProfile,
        htpVariantKey: String?,
        dspArch: String,
    ): ResolvedDeliveryPlan? {
        val tier = profile.recommendedTier
        val tasks = mutableListOf<StagedDownloadTask>()
        for (specModel in SPECIALIST_MODELS) {
            val specId = specModel.allWireIds.firstOrNull { it in catalog.bundles } ?: return null
            val bundle = catalog.bundles.getValue(specId)
            val versionTag = bundle.bundleVersion.ifBlank { catalog.version }
            if (specModel == ModelRole.TEXT_TO_SPEECH) {
                // The published portable voice is one ORT graph. The selected speech engine never opens flow-only bins.
                addPortableOnnxFallbackTasks(
                    specId,
                    versionTag,
                    bundle,
                    tasks,
                    stageFlatForOrtOnly = (tier == PortabilityTier.TIER_3_PORTABLE_ORT_LITERT),
                )
                continue
            }
            if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN && htpVariantKey != null) {
                bundle.tiers["tier1_htp"]?.variants?.get(htpVariantKey)?.files?.forEach { file ->
                    val relName = stripFirstMatchingMarker(file.path, "$versionTag/htp-$dspArch", "$versionTag/$htpVariantKey")
                    tasks += StagedDownloadTask(file.path, "$specId/$relName", file.sizeBytes, file.sha256)
                }
                addPortableOnnxFallbackTasks(specId, versionTag, bundle, tasks)
            } else if (tier == PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE) {
                bundle.tiers["tier2_qnn_dlc"]?.files?.forEach { file ->
                    val relName = stripPrefixAfterMarker(file.path, "$versionTag/qnn-dlc")
                    tasks += StagedDownloadTask(file.path, "$specId/$relName", file.sizeBytes, file.sha256)
                }
                addPortableOnnxFallbackTasks(specId, versionTag, bundle, tasks)
            } else {
                addPortableOnnxFallbackTasks(specId, versionTag, bundle, tasks, stageFlatForOrtOnly = true)
            }
        }
        val (fmt, backend, plugin) = when (tier) {
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN -> Triple("bin", NativeLibraries.QNN_HTP, "qairt")
            PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE -> Triple("dlc", NativeLibraries.QNN_GPU, "qairt_dlc")
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT -> Triple("onnx", NativeLibraries.ONNX_RUNTIME, "portable_ort")
        }
        return ResolvedDeliveryPlan(
            version = catalog.version,
            installedTier = tier,
            artifactFormat = fmt,
            backendLibrary = backend,
            runtimePlugin = plugin,
            dspArch = if (tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN) dspArch else "",
            vlmModelId = "",
            tasks = tasks,
        )
    }

    private fun addPortableOnnxFallbackTasks(
        specId: String,
        versionTag: String,
        bundle: ReleaseBundleDto,
        out: MutableList<StagedDownloadTask>,
        stageFlatForOrtOnly: Boolean = false,
    ) {
        bundle.tiers["tier3_ort_onnx"]?.files?.forEach { f ->
            val relName = stripFirstMatchingMarker(f.path, "$versionTag/portable-ort", "$versionTag/ort-onnx")
            val destRel = if (stageFlatForOrtOnly || relName in SHARED_AUX_FILES) {
                "$specId/$relName"
            } else {
                "$specId/ort-onnx/$relName"
            }
            out += StagedDownloadTask(f.path, destRel, f.sizeBytes, f.sha256)
        }
    }

    private fun stripFirstMatchingMarker(path: String, vararg markers: String): String {
        for (marker in markers) {
            if (marker.isBlank()) continue
            val needle = "/$marker/"
            val idx = path.indexOf(needle)
            if (idx >= 0) return path.substring(idx + needle.length)
        }
        return File(path).name
    }

    private fun stripPrefixAfterMarker(path: String, marker: String): String {
        if (marker.isBlank()) return File(path).name
        val needle = "/$marker/"
        val idx = path.indexOf(needle)
        return if (idx >= 0) path.substring(idx + needle.length) else File(path).name
    }

    private fun resolveDspRuntimePackage(
        catalog: ReleaseCatalogDto,
        htpVariantKey: String?,
        dspArch: String,
    ): ReleaseRuntimePackageDto? {
        val variantPackageName = htpVariantKey?.let { key ->
            catalog.bundles.values.firstNotNullOfOrNull { bundle ->
                bundle.tiers["tier1_htp"]?.variants?.get(key)?.runtimePackage?.takeIf { it.isNotBlank() }
            }
        }
        if (variantPackageName != null) {
            catalog.runtimePackages[variantPackageName]?.let { return it }
        }
        val qairt = catalog.toolchain["qairt"]?.takeIf { it.isNotBlank() } ?: ReleasePin.QNN_SDK_ABI
        catalog.runtimePackages["qairt-$qairt-dsp-$dspArch"]?.let { return it }
        catalog.runtimePackages["qairt-${ReleasePin.QNN_SDK_ABI}-dsp-$dspArch"]?.let { return it }
        return catalog.runtimePackages.entries.firstOrNull { (k, _) ->
            k.startsWith("qairt-") && k.endsWith("-dsp-$dspArch")
        }?.value
    }

    private fun resolveDspArchLower(htpArch: String): String = when (htpArch.uppercase()) {
        "V81" -> "v81"
        "V79" -> "v79"
        "V75" -> "v75"
        "V73" -> "v73"
        else -> ""
    }
}
