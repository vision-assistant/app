package com.visionassistant.application.api

import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus

data class SettingsState(
    val preferences: AppPreferences = AppPreferences(),
    val access: DeviceAccess = DeviceAccess(),
    val otaCheck: OtaCheckResult = OtaCheckResult(OtaCheckStatus.IDLE),
)
