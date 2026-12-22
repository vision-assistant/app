package com.visionassistant.application.api

import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus

enum class StartupIssue { RESOURCES, STORAGE, INTERRUPTED, INVALID }

data class SmokeProgress(internal val results: Map<ModelRole, SmokeResult> = emptyMap()) {
    val total get() = ModelRole.entries.size
    val finished get() = results.size == total
    val passed get() = results.count { it.value == SmokeResult.PASS }
    val accepted get() = finished && passed == total
    val failed get() = finished && !accepted
    val issue: StartupIssue? get() = when {
        !failed -> null
        SmokeResult.RESOURCES in results.values -> StartupIssue.RESOURCES
        SmokeResult.STORAGE in results.values -> StartupIssue.STORAGE
        SmokeResult.INTERRUPTED in results.values -> StartupIssue.INTERRUPTED
        else -> StartupIssue.INVALID
    }
}

data class StartupState(
    val progress: ProvisionProgress = ProvisionProgress(ProvisionStatus.CHECKING),
    val updating: Boolean = false,
    val switching: Boolean = false,
    val smoke: SmokeProgress? = null,
    val offerPortable: Boolean = false,
    val canRestore: Boolean = false,
    val milestoneCue: String = "",
    val milestoneSerial: Long = 0L,
) {
    val ready get() = !switching && progress.status == ProvisionStatus.READY &&
        smoke?.accepted == true
    val failed get() = smoke?.failed == true || progress.status in setOf(
        ProvisionStatus.WIFI_REQUIRED, ProvisionStatus.INSUFFICIENT_STORAGE,
        ProvisionStatus.NETWORK_ERROR, ProvisionStatus.INTEGRITY_ERROR,
    )
}
