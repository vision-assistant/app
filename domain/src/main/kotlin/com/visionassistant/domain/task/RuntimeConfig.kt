package com.visionassistant.domain.task

enum class SessionState {
    IDLE_GUIDE,
    CAPTURING_AND_IQA,
    INFERRING_VLM,
    INFERRING_SPECIALIST,
    RESULT_READY,
    TRACKING_CONTINUOUS,
    CANCELLED_CLEANUP,
}

enum class ThemeMode {
    LIGHT,
    DARK,
    AUTO,
}

object PreferencesSchema {
    const val DATASTORE_NAME = "va_accessibility_prefs"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_FONT_SCALE_STEP = "font_scale_step"
    const val KEY_HIGH_CONTRAST = "high_contrast"
    const val KEY_SPEECH_SPEED_SCALE = "speech_speed_scale"
    const val KEY_AUTO_READ_RESULT = "auto_read_result"
    const val KEY_VOLUME_SHORTCUTS = "workspace_volume_shortcuts"
    const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
    const val KEY_HAS_SEEN_INTRO = "has_seen_intro"
    const val KEY_GUIDED_FEATURE_NAMES = "guided_feature_names"
    const val KEY_SHOW_GUIDES = "show_guides"
    const val KEY_WIFI_ONLY_DOWNLOAD = "wifi_only_download"
    const val LEGACY_THEME_SYSTEM = "SYSTEM"

    fun parseThemeMode(raw: String?): ThemeMode {
        val normalized = raw?.trim()?.uppercase() ?: return ThemeMode.AUTO
        if (normalized == LEGACY_THEME_SYSTEM) return ThemeMode.AUTO
        return ThemeMode.entries.firstOrNull { it.name == normalized } ?: ThemeMode.AUTO
    }
}

data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.AUTO,
    val fontScaleStep: Int = DEFAULT_FONT_SCALE_STEP,
    val highContrast: Boolean = false,
    val speechSpeedScale: Float = 1.0f,
    val autoReadResult: Boolean = true,
    val hapticFeedback: Boolean = true,
    val showGuides: Boolean = true,
    val hasSeenIntro: Boolean = false,
    val guidedModes: Set<String> = emptySet(),
    val wifiOnlyModelDownload: Boolean = true,
    val volumeShortcuts: Boolean = true,
) {
    val fontScale get() = FONT_SCALE_STOPS[fontStep(fontScaleStep)]

    companion object {
        fun speechStop(value: Float): Float = if (value.isFinite()) {
            SPEECH_SPEED_STOPS.minBy { kotlin.math.abs(it - value) }
        } else 1.0f

        val SPEECH_SPEED_STOPS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f)
        val MIN_SPEECH_SPEED get() = SPEECH_SPEED_STOPS.first()
        val MAX_SPEECH_SPEED get() = SPEECH_SPEED_STOPS.last()

        // Persist the index so an Android font scale never gets multiplied into the saved value.
        val FONT_SCALE_STOPS = listOf(.95f, 1f, 1.15f, 1.35f, 1.60f, 2f)
        const val DEFAULT_FONT_SCALE_STEP = 2
        val MIN_FONT_SCALE_STEP get() = FONT_SCALE_STOPS.indices.first
        val MAX_FONT_SCALE_STEP get() = FONT_SCALE_STOPS.indices.last
        fun fontStep(step: Int): Int = step.coerceIn(FONT_SCALE_STOPS.indices)
    }
}

data class MemoryPolicy(
    val safetyMarginMb: Int = 350,
    val lowRamAvailableMbThreshold: Int = 1_400,
    val portableVlmPeakRamBudgetMb: Int = 1_400,
    val vlmWarmSpecialistMinAvailableMb: Int = 1_536,
)
