package com.visionassistant.infrastructure.android.delivery.receipt

import com.visionassistant.domain.task.model.PortabilityTier
import kotlinx.serialization.Serializable

@Serializable
internal data class InstalledFile(val bytes: Long, val sha256: String)

@Serializable
internal data class InstalledBundleReceipt(
    val bundleId: String,
    val version: String,
    val installedAtEpochMs: Long,
    val installedTier: PortabilityTier = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT,
    val activeTier: PortabilityTier = installedTier,
    val artifactFormat: String = "",
    val backendLibrary: String = "",
    val runtimePlugin: String = "",
    val dspArch: String = "",
    val vlmModelId: String = "",
    val catalogSha256: String = "",
    val members: Map<String, InstalledFile> = emptyMap(),
)
