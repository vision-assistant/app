package com.visionassistant.application.port.delivery

import com.visionassistant.domain.task.model.CatalogRevision
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

interface ModelProvisioner {
    suspend fun hasPriorInstall(): Boolean = false
    suspend fun areAllRequiredBundlesVerified(): Boolean
    fun probeDeviceProfile(): DeviceProfile
    fun ensureAllBundlesReady(wifiOnly: Boolean): Flow<ProvisionProgress>
    /** A non-null offer only exists after a verified accelerated release has been selected. */
    fun portableAlternativeBytes(): Long? = null
    fun ensurePortableVlm(wifiOnly: Boolean): Flow<ProvisionProgress>
    suspend fun checkModelUpdates(wifiOnly: Boolean = true): OtaCheckResult =
        OtaCheckResult(status = OtaCheckStatus.UP_TO_DATE)
    suspend fun isWifiConnected(): Boolean = false

    /** READY requires this exact revision. An adapter without OTA support must not accept a different set. */
    fun ensureUpdateReady(target: CatalogRevision, wifiOnly: Boolean): Flow<ProvisionProgress> =
        flowOf(ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR))
}
