package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile

internal interface RemoteModelSource {
    /** Consume only the digests recorded by this staging operation. An archive must be hashed after extraction. */
    fun takeVerifiedFiles(stagingUnpackDirPath: String): Map<String, InstalledFile>

    suspend fun checkAvailability(bundleId: BundleId): RemoteDeliveryStatus
    suspend fun downloadAndStageBundle(
        bundleId: BundleId,
        profile: DeviceProfile,
        stagingUnpackDirPath: String,
        downloadPartDirPath: String,
        onBytesProgress: (Long, Long) -> Unit,
    ): RemoteDeliveryStatus
}
