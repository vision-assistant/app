package com.visionassistant.presentation.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.permitsInput
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.DualTitle
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.WorkPulse
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.guidance.GuideBookmark
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun SettingsScreen(state: AssistantState, send: (Action) -> Unit) {
    val colors = palette
    val access = state.page == Page.PERMISSIONS
    val prefs = state.settings.preferences
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val narrow = maxWidth < 350.dp
        val tiny = maxWidth < 290.dp
        Column(Modifier.widthIn(max = 560.dp).fillMaxHeight().padding(horizontal = if (narrow) 12.dp else 18.dp)) {
            val bookmark = LocalCurrentTip.current?.tucked == true
            Box(Modifier.fillMaxWidth().heightIn(min = 76.dp).semantics { isTraversalGroup = true },
                contentAlignment = Alignment.Center) {
                // Center the heading on the viewport. Only long titles or a visible bookmark need a protected lane.
                val margin = if (access || bookmark || tiny && largeText) 50.dp else 0.dp
                DualTitle(if (access) "Quyền" else "Cài", if (access) "ứng dụng" else "đặt",
                    if (largeText) 17 else if (narrow) 20 else 22,
                    Modifier.fillMaxWidth().padding(horizontal = margin)
                        .readerPlayback(state.playback.readerCue?.takeIf { state.message.isBlank() })
                        .semantics { heading(); traversalIndex = -1f }, accent = colors.logo)
                Square("Quay lại", R.drawable.ic_back, { send(Action.Back) },
                    Modifier.align(Alignment.CenterStart).hintAnchor(Target.BACK), color = colors.logo, fill = colors.panel)
                if (bookmark) Box(Modifier.align(Alignment.CenterEnd)) { GuideBookmark() }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                if (state.message.isNotBlank()) StatusText(state.message, Tone.ERROR)
                if (access) {
                    Permissions(state.settings.access, send)
                    return@Column
                }
                SettingsHeading("Hướng dẫn")
                SettingsGroup {
                    SettingToggle("Hướng dẫn từng bước", R.drawable.ic_book, prefs.showGuides, Target.GUIDES,
                        line = state.setup.ready && state.session == null) { send(Action.ToggleGuides) }
                    if (state.setup.ready && state.session == null) SettingsLink("Xem lại hướng dẫn", R.drawable.ic_retry, Target.REPLAY) { send(Action.OpenIntro) }
                }
                SettingsHeading("Âm thanh và rung")
                SettingsGroup {
                    SettingToggle("Tự đọc kết quả", R.drawable.ic_audio, prefs.autoReadResult, Target.AUTOMATIC) { send(Action.ToggleAutomatic) }
                    VoiceSetting(state, send)
                    SettingsDivider()
                    SettingToggle("Rung và âm báo", R.drawable.ic_vibrate, prefs.hapticFeedback, Target.VIBRATE) { send(Action.ToggleHaptics) }
                    SettingToggle("Phím âm lượng", R.drawable.ic_keys, prefs.volumeShortcuts, Target.SHORTCUTS, false) {
                        send(Action.ToggleVolumeShortcuts)
                    }
                }
                SettingsHeading("Giao diện")
                SettingsGroup {
                    val count = AppPreferences.FONT_SCALE_STOPS.size
                    val step = AppPreferences.fontStep(prefs.fontScaleStep)
                    val percent = (AppPreferences.FONT_SCALE_STOPS[step] * 100).roundToInt()
                    SettingSteps("Cỡ chữ", R.drawable.ic_type, step, count, Target.SIZE,
                        label = { "Mức ${it + 1}/$count" },
                        spokenValue = "Mức ${step + 1} trên $count, $percent phần trăm.") {
                        send(Action.SetSize(it))
                    }
                    SettingsDivider()
                    SettingToggle("Tương phản cao", R.drawable.ic_contrast, prefs.highContrast, Target.CONTRAST) { send(Action.ToggleContrast) }
                    Row(Modifier.padding(horizontal = 14.dp).heightIn(min = 60.dp),
                        verticalAlignment = Alignment.CenterVertically) { SettingName("Chủ đề", R.drawable.ic_sun) }
                    ThemeChooser(prefs.themeMode, send, Modifier.hintAnchor(Target.THEME).padding(horizontal = 12.dp).fillMaxWidth())
                    Spacer(Modifier.height(13.dp))
                }
                SettingsHeading("Hệ thống")
                SettingsGroup {
                    SettingsLink("Quyền ứng dụng", R.drawable.ic_shield, Target.PERMISSIONS) { send(Action.Permissions) }
                    SettingsDivider()
                    SettingToggle("Chỉ tải qua Wi-Fi", R.drawable.ic_wifi, prefs.wifiOnlyModelDownload, Target.WIFIONLY, line = state.session == null) {
                        send(Action.ToggleWifiOnly)
                    }
                    if (state.session == null) {
                        OtaUpdateRow(
                            ota = state.settings.otaCheck,
                            wifiOnly = prefs.wifiOnlyModelDownload,
                            target = Target.MODELUPDATE,
                            onCheck = { send(Action.CheckModelUpdates) },
                            onApply = { send(Action.ApplyModelUpdates) },
                        )
                    }
                }
                Label("Ngôn ngữ · Tiếng Việt", Modifier.padding(8.dp, 16.dp).semantics {
                    contentDescription = "Ngôn ngữ: Tiếng Việt"
                }, 16, color = colors.secondary)
            }
        }
    }
}

@Composable
private fun VoiceSetting(state: AssistantState, send: (Action) -> Unit) {
    val colors = palette
    val speeds = AppPreferences.SPEECH_SPEED_STOPS
    val step = speeds.indexOf(AppPreferences.speechStop(state.settings.preferences.speechSpeedScale))
    fun rate(index: Int) = speeds[index].toString().removeSuffix(".0").replace('.', ',')
    val reader = state.settings.access.touchExploration
    val playing = state.samplingVoice
    val allowSample = state.permitsInput(Action.SampleVoice)
    Column(Modifier.fillMaxWidth().hintAnchor(Target.SPEED)) {
        SettingSteps("Tốc độ đọc", R.drawable.ic_speed, step, speeds.size, null,
            label = { "${rate(it)}×" },
            spokenValue = "${rate(step)} lần. Nấc ${step + 1} trên ${speeds.size}.") { send(Action.SetSpeed(speeds[it])) }
        if (reader) {
            Label("Trình đọc màn hình có tốc độ riêng.", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                16, color = colors.secondary)
        } else {
            val sampleShape = RoundedCornerShape(15.dp)
            val sampleFill = if (playing) colors.filled else colors.tint
            val sampleInk = if (playing) colors.onFilled else colors.logo
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                .heightIn(min = 48.dp).clip(sampleShape).background(sampleFill)
                .then(if (colors.strong) Modifier.border(colors.outline, colors.text, sampleShape) else Modifier)
                .clickable(enabled = allowSample, role = Role.Button) { send(Action.SampleVoice) }
                .padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                Glyph(if (playing) R.drawable.ic_stop else R.drawable.ic_audio, size = 22.dp, tint = sampleInk)
                Label(if (playing) "Dừng nghe" else "Nghe thử", size = 16, weight = FontWeight.Bold, color = sampleInk)
            }
        }
    }
}

@Composable
private fun OtaUpdateRow(
    ota: OtaCheckResult,
    wifiOnly: Boolean,
    target: Target? = null,
    onCheck: () -> Unit,
    onApply: () -> Unit,
) {
    val colors = palette
    val checking = ota.status == OtaCheckStatus.CHECKING
    val updateReady = ota.status == OtaCheckStatus.UPDATE_AVAILABLE
    val statusText = ota.messageVi.ifBlank {
        if (wifiOnly) "Chỉ kiểm tra qua Wi-Fi. Chạm để kiểm tra."
        else "Chạm để kiểm tra bản cập nhật mới."
    }
    val statusColor = when (ota.status) {
        OtaCheckStatus.UP_TO_DATE, OtaCheckStatus.UPDATE_AVAILABLE -> colors.success
        OtaCheckStatus.WIFI_REQUIRED, OtaCheckStatus.REJECTED_UNTRUSTED_OR_INCOMPATIBLE -> colors.warning
        OtaCheckStatus.IDLE, OtaCheckStatus.CHECKING, OtaCheckStatus.OFFLINE_FALLBACK -> colors.secondary
    }
    Row(
        Modifier.fillMaxWidth().hintAnchor(target).heightIn(min = 68.dp)
            .clickable(enabled = !checking, role = Role.Button) {
                if (updateReady) onApply() else onCheck()
            }
            .semantics(mergeDescendants = true) {
                if (checking) liveRegion = LiveRegionMode.Polite
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BadgeIcon(R.drawable.ic_download)
        Column(Modifier.weight(1f).padding(end = 6.dp)) {
            Label(
                when {
                    checking -> "Đang kiểm tra cập nhật…"
                    updateReady -> "Cập nhật ngay"
                    else -> "Kiểm tra cập nhật"
                },
                size = 17,
                weight = FontWeight.SemiBold,
            )
            Label(statusText, size = 14, color = statusColor)
        }
        if (checking) WorkPulse(ink = colors.logo)
        else Glyph(R.drawable.ic_next, tint = colors.text, size = 20.dp)
    }
}

@Composable
private fun Permissions(access: DeviceAccess, send: (Action) -> Unit) {
    SettingsGroup {
        for (sensor in Sensor.entries) {
            val camera = sensor == Sensor.CAMERA
            // Android owns the grant. A click requests access or opens system settings.
            // Render the updated permission only when the system confirms it.
            SettingToggle(
                title = if (camera) "Camera" else "Micrô",
                icon = if (camera) R.drawable.ic_cam else R.drawable.ic_mic,
                value = access[sensor] == Access.GRANTED,
                target = if (camera) Target.CAMERAACCESS else Target.MICACCESS,
                line = camera,
                enabled = access[sensor] != Access.UNAVAILABLE,
            ) { send(Action.Permission(sensor)) }
        }
    }
}
