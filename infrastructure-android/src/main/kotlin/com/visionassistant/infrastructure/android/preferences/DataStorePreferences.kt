package com.visionassistant.infrastructure.android.preferences

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.PreferencesSchema
import com.visionassistant.domain.task.ThemeMode
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.vaDataStore by preferencesDataStore(name = PreferencesSchema.DATASTORE_NAME)

internal class DataStorePreferences(private val context: Context) : PreferencesStore {
    private object Keys {
        val THEME = stringPreferencesKey(PreferencesSchema.KEY_THEME_MODE)
        val FONT_SCALE_STEP = intPreferencesKey(PreferencesSchema.KEY_FONT_SCALE_STEP)
        val HIGH_CONTRAST = booleanPreferencesKey(PreferencesSchema.KEY_HIGH_CONTRAST)
        val SPEED = floatPreferencesKey(PreferencesSchema.KEY_SPEECH_SPEED_SCALE)
        val AUTO_READ = booleanPreferencesKey(PreferencesSchema.KEY_AUTO_READ_RESULT)
        val VOLUME_SHORTCUTS = booleanPreferencesKey(PreferencesSchema.KEY_VOLUME_SHORTCUTS)
        val HAPTICS = booleanPreferencesKey(PreferencesSchema.KEY_HAPTIC_FEEDBACK)
        val INTRO = booleanPreferencesKey(PreferencesSchema.KEY_HAS_SEEN_INTRO)
        val MODE_HINTS = stringSetPreferencesKey(PreferencesSchema.KEY_GUIDED_FEATURE_NAMES)
        val GUIDES = booleanPreferencesKey(PreferencesSchema.KEY_SHOW_GUIDES)
        val WIFI_ONLY_DL = booleanPreferencesKey(PreferencesSchema.KEY_WIFI_ONLY_DOWNLOAD)
    }

    private val defaults = AppPreferences()

    override val preferencesFlow: Flow<AppPreferences> = context.vaDataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            AppPreferences(
                themeMode = PreferencesSchema.parseThemeMode(prefs[Keys.THEME]),
                fontScaleStep = AppPreferences.fontStep(prefs[Keys.FONT_SCALE_STEP] ?: defaults.fontScaleStep),
                highContrast = prefs[Keys.HIGH_CONTRAST] ?: defaults.highContrast,
                speechSpeedScale = AppPreferences.speechStop(prefs[Keys.SPEED] ?: defaults.speechSpeedScale),
                autoReadResult = prefs[Keys.AUTO_READ] ?: defaults.autoReadResult,
                volumeShortcuts = prefs[Keys.VOLUME_SHORTCUTS] ?: defaults.volumeShortcuts,
                hapticFeedback = prefs[Keys.HAPTICS] ?: defaults.hapticFeedback,
                hasSeenIntro = prefs[Keys.INTRO] ?: defaults.hasSeenIntro,
                guidedModes = prefs[Keys.MODE_HINTS].orEmpty(),
                showGuides = prefs[Keys.GUIDES] ?: defaults.showGuides,
                wifiOnlyModelDownload = prefs[Keys.WIFI_ONLY_DL] ?: defaults.wifiOnlyModelDownload,
            )
        }

    override suspend fun updateTheme(mode: ThemeMode) {
        context.vaDataStore.edit { it[Keys.THEME] = mode.name }
    }

    override suspend fun updateFontScaleStep(step: Int) {
        context.vaDataStore.edit {
            it[Keys.FONT_SCALE_STEP] = AppPreferences.fontStep(step)
        }
    }

    override suspend fun updateHighContrast(enabled: Boolean) {
        context.vaDataStore.edit { it[Keys.HIGH_CONTRAST] = enabled }
    }

    override suspend fun updateSpeechSpeed(scale: Float) {
        context.vaDataStore.edit {
            it[Keys.SPEED] = AppPreferences.speechStop(scale)
        }
    }

    override suspend fun updateAutoRead(enabled: Boolean) {
        context.vaDataStore.edit { it[Keys.AUTO_READ] = enabled }
    }

    override suspend fun updateVolumeShortcuts(enabled: Boolean) {
        context.vaDataStore.edit { it[Keys.VOLUME_SHORTCUTS] = enabled }
    }

    override suspend fun updateHaptics(enabled: Boolean) {
        context.vaDataStore.edit { it[Keys.HAPTICS] = enabled }
    }

    override suspend fun rememberGuidedMode(name: String) {
        context.vaDataStore.edit { it[Keys.MODE_HINTS] = it[Keys.MODE_HINTS].orEmpty() + name }
    }

    override suspend fun completeIntro() {
        context.vaDataStore.edit { it[Keys.INTRO] = true }
    }

    override suspend fun updateGuides(enabled: Boolean) {
        context.vaDataStore.edit { it[Keys.GUIDES] = enabled }
    }

    override suspend fun updateWifiOnlyDownload(wifiOnly: Boolean) {
        context.vaDataStore.edit { it[Keys.WIFI_ONLY_DL] = wifiOnly }
    }
}
