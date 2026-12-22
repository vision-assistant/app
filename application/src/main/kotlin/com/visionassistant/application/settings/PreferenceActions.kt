package com.visionassistant.application.settings

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.guideKey
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.application.startup.OtaUpdateActions
import com.visionassistant.application.startup.Provisioning
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.PreferenceTransitions
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/** Persists and announces accessibility/display settings while coordinating active playback policy. */
internal class PreferenceActions(
    private val scope: CoroutineScope,
    private val ui: PreferenceTransitions,
    private val preferences: PreferencesStore,
    private val setup: Provisioning,
    private val stopPlayback: () -> Unit,
    private val sound: () -> AudioActions?,
    private val ota: OtaUpdateActions,
    private val confirmDisableGuide: () -> Unit,
) {
    private val view get() = ui.current
    private val prefs get() = view.settings.preferences
    private var suppressNextAutoReadStop = false

    private var feedbackRevision = 0L

    fun observeChanges() {
        scope.launch {
            preferences.preferencesFlow.catch { emit(AppPreferences()) }.collect { new ->
                if (!new.autoReadResult && prefs.autoReadResult) {
                    if (!suppressNextAutoReadStop && !view.readingGuide) stopPlayback()
                    suppressNextAutoReadStop = false
                }
                if (new.showGuides != prefs.showGuides && view.page == Page.FEATURE && view.guideKey != null) {
                    sound()?.interrupt(resetVisit = true)
                }
                val policyChanged = new.wifiOnlyModelDownload != prefs.wifiOnlyModelDownload
                ui.settings(new)
                if (policyChanged) setup.networkPolicyChanged(new.wifiOnlyModelDownload, view.foreground)
            }
        }
    }

    fun write(block: suspend PreferencesStore.() -> Unit) {
        scope.launch {
            try {
                preferences.block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val text = "Không lưu được cài đặt. Hãy thử lại."
                ui.message(text)
                sound()?.feedback(text)
            }
        }
    }

    /** Do not confirm a failed write, a superseded value or an action from a previous screen. */
    private fun change(words: String, persist: suspend PreferencesStore.() -> Unit) {
        val revision = ++feedbackRevision
        val page = view.page
        val session = view.session?.bindGeneration
        val pass = view.walk.pass
        if (view.readingHint || view.samplingVoice) sound()?.interrupt()
        write {
            persist()
            if (revision == feedbackRevision && page == view.page && session == view.session?.bindGeneration &&
                pass == view.walk.pass && view.foreground && !view.settings.access.touchExploration
            ) sound()?.feedback(words)
        }
    }

    private fun toggle(enabled: Boolean, label: String, persist: suspend PreferencesStore.(Boolean) -> Unit) {
        val message = if (enabled) "Đã bật $label." else "Đã tắt $label."
        change(message) { persist(enabled) }
    }

    private fun setSpeed(value: Float) {
        if (view.page != Page.SETTINGS || !value.isFinite()) return
        val snapped = AppPreferences.speechStop(value)
        val rate = snapped.toString().removeSuffix(".0").replace('.', ',')
        change("Tốc độ $rate lần.") { updateSpeechSpeed(snapped) }
    }

    private fun setTheme(action: Action.SetTheme) {
        val message = when (action.mode) {
            ThemeMode.LIGHT -> "Chủ đề sáng."
            ThemeMode.DARK -> "Chủ đề tối."
            ThemeMode.AUTO -> when (action.systemDark) {
                true -> "Theo điện thoại, hiện đang dùng giao diện tối."
                false -> "Theo điện thoại, hiện đang dùng giao diện sáng."
                null -> "Chủ đề tự động."
            }
        }
        change(message) { updateTheme(action.mode) }
    }

    fun handle(action: Action.Preferences) {
        when (action) {
            Action.ToggleAutomatic -> {
                val enabled = !prefs.autoReadResult
                if (!enabled) {
                    if (!view.readingGuide) stopPlayback()
                    suppressNextAutoReadStop = true
                }
                toggle(enabled, "tự đọc kết quả", PreferencesStore::updateAutoRead)
            }
            Action.ToggleGuides -> if (view.walk.enabled && prefs.showGuides) confirmDisableGuide()
            else {
                toggle(!prefs.showGuides, "hướng dẫn từng bước", PreferencesStore::updateGuides)
            }
            Action.ToggleContrast -> {
                toggle(!prefs.highContrast, "tương phản cao", PreferencesStore::updateHighContrast)
            }
            Action.ToggleHaptics -> {
                toggle(!prefs.hapticFeedback, "rung và âm báo", PreferencesStore::updateHaptics)
            }
            Action.ToggleVolumeShortcuts -> if (view.page == Page.SETTINGS) {
                toggle(!prefs.volumeShortcuts, "phím âm lượng", PreferencesStore::updateVolumeShortcuts)
            }
            Action.ToggleWifiOnly -> if (view.page == Page.SETTINGS) {
                val wifiOnly = !prefs.wifiOnlyModelDownload
                val message = if (wifiOnly) "Đã bật chỉ tải qua Wi-Fi." else "Đã cho phép tải bằng mạng di động."
                change(message) { updateWifiOnlyDownload(wifiOnly) }
            }
            Action.CheckModelUpdates -> if (view.page == Page.SETTINGS && view.session == null) ota.checkModelUpdates()
            Action.ApplyModelUpdates -> if (view.page == Page.SETTINGS && view.session == null) ota.applyModelUpdates()
            is Action.SetSpeed -> setSpeed(action.value)
            is Action.SetSize -> {
                val step = AppPreferences.fontStep(action.step)
                val level = VietnameseNormalizer.readNonNegativeLongVi(step + 1L)
                val total = VietnameseNormalizer.readNonNegativeLongVi(AppPreferences.FONT_SCALE_STOPS.size.toLong())
                change("Cỡ chữ mức $level trên $total.") { updateFontScaleStep(step) }
            }
            is Action.SetTheme -> setTheme(action)
        }
    }
}
