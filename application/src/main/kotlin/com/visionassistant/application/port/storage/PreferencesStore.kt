package com.visionassistant.application.port.storage

import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.ThemeMode
import kotlinx.coroutines.flow.Flow

interface PreferencesStore {
    val preferencesFlow: Flow<AppPreferences>
    suspend fun updateTheme(mode: ThemeMode)
    suspend fun updateFontScaleStep(step: Int)
    suspend fun updateHighContrast(enabled: Boolean)
    suspend fun updateSpeechSpeed(scale: Float)
    suspend fun updateAutoRead(enabled: Boolean)
    suspend fun updateGuides(enabled: Boolean)
    suspend fun completeIntro()
    suspend fun rememberGuidedMode(name: String)
    suspend fun updateHaptics(enabled: Boolean)
    suspend fun updateVolumeShortcuts(enabled: Boolean)
    suspend fun updateWifiOnlyDownload(wifiOnly: Boolean)
}
