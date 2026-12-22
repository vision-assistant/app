package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.ProvisionStatus

internal class DeliveryInterrupted(val status: ProvisionStatus) : RuntimeException()

internal enum class DeliveryErrorCode {
    NETWORK_UNAVAILABLE,
    WIFI_REQUIRED,
    HTTP_ERROR,
    INSUFFICIENT_STORAGE,
    INTEGRITY_MISMATCH,
    ARCHIVE_EXTRACT_FAILED,
    BUNDLE_NOT_FOUND,
    IO_ERROR,
}

internal sealed interface RemoteDeliveryStatus {
    data class Success(
        val bytesWritten: Long,
        val installedTier: PortabilityTier? = null,
        val artifactFormat: String = "",
        val backendLibrary: String = "",
        val runtimePlugin: String = "",
        val dspArch: String = "",
        val vlmModelId: String = "",
    ) : RemoteDeliveryStatus
    data class Failed(val errorCode: DeliveryErrorCode) : RemoteDeliveryStatus
}
