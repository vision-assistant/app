package com.visionassistant.application.settings

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DailyText
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.bootstrap.Install
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.ThemeMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VoiceSettingTest {
    @Test fun automaticThemeReportsActualAppearanceOnceOnlyAfterSuccess() = runTest {
        with(Scenario(this)) {
            send(Action.Settings)
            voice.spoken.clear()
            prefs.themeWriteDelayMs = 50
            send(Action.SetTheme(ThemeMode.AUTO, systemDark = true))
            assertTrue(voice.spoken.isEmpty())
            pass(60)
            assertEquals(listOf("Theo điện thoại, hiện đang dùng giao diện tối."), voice.spoken)
            send(Action.SetTheme(ThemeMode.AUTO, systemDark = false))
            pass(60)
            assertEquals("Theo điện thoại, hiện đang dùng giao diện sáng.", voice.spoken.last())
            prefs.failThemeWrite = true
            send(Action.SetTheme(ThemeMode.DARK))
            pass(60)
            assertFalse("Chủ đề tối." in voice.spoken)
            assertTrue(state.message.contains("Không lưu được"))
            prefs.failThemeWrite = false
            send(Action.SetTheme(ThemeMode.LIGHT))
            send(Action.Back)
            pass(60)
            assertEquals(ThemeMode.LIGHT, state.settings.preferences.themeMode)
            assertEquals("Trang chủ.", voice.spoken.last())
        }
    }

    @Test fun theReaderOwnsChangesToAllThreeAdjustableSettings() = runTest {
        with(Scenario(this, initial = Scenario.access.copy(touchExploration = true))) {
            send(Action.Settings)
            send(Action.SetSize(5))
            assertEquals(2f, state.settings.preferences.fontScale, .001f)
            send(Action.SetSpeed(1.5f), Action.SetSize(3), Action.SetTheme(ThemeMode.AUTO, systemDark = true))
            assertEquals(1.5f, state.settings.preferences.speechSpeedScale)
            assertEquals(3, state.settings.preferences.fontScaleStep)
            assertTrue(voice.spoken.isEmpty())
        }
    }

    @Test fun trialIsManualAndOneMoreTapStopsIt() = runTest {
        with(Scenario(this, settings = AppPreferences(autoReadResult = false))) {
            voice.speakingMs = 2_000
            assertEquals(listOf("Ứng dụng đã sẵn sàng."), voice.spoken)
            send(Action.Settings)
            for (value in AppPreferences.SPEECH_SPEED_STOPS) {
                send(Action.SetSpeed(value))
                assertFalse(state.samplingVoice)
                send(Action.SampleVoice)
                assertTrue(state.samplingVoice)
                assertEquals(value, voice.rates.last())
                assertEquals("Đây là tốc độ đọc bạn đang chọn.", voice.spoken.last())
                send(Action.SampleVoice)
                assertFalse(state.samplingVoice)
            }
            assertEquals(5, voice.spoken.count { it == "Đây là tốc độ đọc bạn đang chọn." })
            assertFalse(state.settings.preferences.autoReadResult)
            send(Action.SampleVoice)
            send(Action.SetSpeed(.8f))
            assertFalse(state.samplingVoice)
            send(Action.SampleVoice)
            send(Action.Back)
            assertFalse(state.samplingVoice)
            assertEquals("Trang chủ.", voice.spoken.last())
        }
    }

    @Test fun readerAndBackgroundOwnTheOutput() = runTest {
        with(Scenario(this)) {
            voice.speakingMs = 2_000
            send(Action.Settings, Action.SampleVoice)
            assertTrue(state.samplingVoice)
            controller.foreground(Scenario.access.copy(touchExploration = true))
            send(Action.SampleVoice)
            assertFalse(state.playback.speaking)
            assertNull(state.playback.readerCue)
            assertEquals(1, voice.spoken.count { it == DailyText.sample })
            val spokenBeforeBackground = voice.spoken.size
            controller.background()
            send(Action.SampleVoice)
            assertEquals(spokenBeforeBackground, voice.spoken.size)
            controller.foreground(Scenario.access)
            send(Action.SampleVoice)
            assertTrue(state.samplingVoice)
            pass(2_010)
            assertFalse(state.samplingVoice)
            voice.isTtsReady = false
            send(Action.SampleVoice)
            assertTrue(state.message.contains("Chưa phát được"))
            assertFalse(state.samplingVoice)
            voice.isTtsReady = true
            send(Action.SampleVoice)
            assertTrue(state.message.isEmpty())
            send(Action.Permissions)
            assertFalse(state.samplingVoice)
            assertEquals("Quyền ứng dụng.", voice.spoken.last())
        }
    }

    @Test fun sliderRejectsNonFiniteAndUsesNearestStep() = runTest {
        with(Scenario(this)) {
            send(Action.Settings, Action.SetSpeed(Float.NaN))
            assertEquals(1f, state.settings.preferences.speechSpeedScale)
            val spokenBeforeInvalid = voice.spoken.size
            send(Action.SetSpeed(1.29f))
            assertEquals(1.2f, state.settings.preferences.speechSpeedScale)
            assertFalse(state.samplingVoice)
            assertEquals(spokenBeforeInvalid + 1, voice.spoken.size)
            assertEquals("Tốc độ một phẩy hai lần.", voice.spoken.last())
        }
    }

    @Test fun uxRace1AndUxTrace5_toggleAutoReadSurvivesPrefCollectAndChatAndOtaSpeakCleanly() = runTest {
        with(Scenario(this)) {
            // UX-RACE-1: Turning autoRead OFF stops prior playback once, emits confirmation, and pref echo does NOT stop confirmation
            voice.speakingMs = 50L
            val stopsBeforeToggle = voice.stopCount
            send(Action.ToggleAutomatic)
            assertFalse(state.settings.preferences.autoReadResult)
            assertTrue(state.playback.speaking)
            assertEquals(stopsBeforeToggle + 2, voice.stopCount)
            pass(60L)
            assertFalse(state.playback.speaking)
            assertEquals("Đã tắt tự đọc kết quả.", voice.spoken.last())
            voice.speakingMs = 0L

            // UX-TRACE-5: ToggleChat announces collapsed vs expanded state cleanly
            send(Action.Open(com.visionassistant.domain.task.FeatureMode.VQA))
            feed()
            send(Action.Capture)
            send(Action.ToggleChat)
            assertTrue(session.collapsed)
            assertEquals("Đã thu gọn hội thoại.", voice.spoken.last())
            send(Action.ToggleChat)
            assertFalse(session.collapsed)
            assertEquals("Đã mở hội thoại.", voice.spoken.last())
        }
    }

    @Test fun settingsOtaCheckRespectsWifiPreferenceAndPreventsDuplicateInFlightChecks() = runTest {
        with(Scenario(this)) {
            install.latency = 500
            send(Action.Settings)
            assertTrue(state.settings.preferences.wifiOnlyModelDownload)
            send(Action.CheckModelUpdates)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.CHECKING, state.settings.otaCheck.status)
            assertTrue(voice.spoken.contains("Đang kiểm tra bản cập nhật mới."))
            // Duplicate tap while checking must be ignored
            send(Action.CheckModelUpdates)
            pass(510)
            assertEquals(listOf(true), install.otaChecks)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.UP_TO_DATE, state.settings.otaCheck.status)

            send(Action.ToggleWifiOnly)
            assertFalse(state.settings.preferences.wifiOnlyModelDownload)
            install.latency = 0
            install.nextOtaResult = com.visionassistant.domain.task.model.OtaCheckResult(
                com.visionassistant.domain.task.model.OtaCheckStatus.OFFLINE_FALLBACK,
                activeVersion = "1.0.0",
                catalogSeq = 1L,
                messageVi = "Không có kết nối mạng. Hãy kiểm tra mạng rồi thử lại.",
            )
            send(Action.CheckModelUpdates)
            assertEquals(listOf(true, false), install.otaChecks)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.OFFLINE_FALLBACK, state.settings.otaCheck.status)
        }
    }

    @Test fun bugApp15_homeAutoCheckRunsOncePerSessionWhenWifiConnectedAndRespectsPreference() = runTest {
        val autoInstall = Install().apply {
            wifiConnected = true
            nextOtaResult = com.visionassistant.domain.task.model.OtaCheckResult(
                com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE,
                activeVersion = "1.0.1",
                catalogSeq = 2L,
                messageVi = "Đã có bản cập nhật mới. Chạm để cập nhật ngay.",
            )
        }
        with(Scenario(this, install = autoInstall)) {
            assertEquals(Page.HOME, state.page)
            assertEquals(listOf(true), install.otaChecks)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
            assertEquals("1.0.1", state.settings.otaCheck.activeVersion)
            assertNull(state.prompt)

            // Navigating to Settings, Feature, and back to Home must NOT spam repeat OTA checks in same session.
            send(Action.Settings, Action.Back)
            open(com.visionassistant.domain.task.FeatureMode.OCR)
            send(Action.Back)
            assertEquals(Page.HOME, state.page)
            assertEquals(listOf(true), install.otaChecks)
        }
    }

    @Test fun bugApp15_applyModelUpdatesTransitionsToSetupReloadsAndSwapsWithoutRestart() = runTest {
        with(Scenario(this)) {
            install.nextOtaResult = com.visionassistant.domain.task.model.OtaCheckResult(
                com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE,
                activeVersion = "1.0.1",
                catalogSeq = 2L,
                messageVi = "Đã có bản cập nhật mới. Chạm để cập nhật ngay.",
            )
            send(Action.Settings, Action.CheckModelUpdates)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)

            install.latency = 400
            send(Action.ApplyModelUpdates)
            assertEquals(Page.SETUP, state.page)
            assertFalse(state.setup.ready)
            assertTrue(state.setup.updating)

            pass(900)
            assertEquals(1, install.preparedForUpdateCalls)
            assertTrue(install.calls.contains("core" to true))
            assertTrue(install.calls.contains("vision" to true))
            assertEquals(Page.HOME, state.page)
            assertTrue(state.setup.ready)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.UP_TO_DATE, state.settings.otaCheck.status)
        }
    }

    @Test fun bugApp18_resultTextFormatsTruncatedPublicSignDescription() {
        val text = ResultText.final(
            com.visionassistant.domain.task.FeatureMode.TRAFFIC_SIGN,
            com.visionassistant.domain.task.result.TaskOutput(
                isFinal = true,
                isPartialTruncated = true,
                signResult = com.visionassistant.domain.task.result.SignResult.PublicSignDescription(
                    "Khu vực đang",
                    isPartialTruncated = true,
                ),
            ),
        )
        assertTrue(text.contains("Khu vực đang"))
        assertTrue(text.contains("chưa đầy đủ"))
    }

    @Test fun inTaskSettingsHidesAndBlocksOtaUpdatesWithoutWipingActiveVqa() = runTest {
        with(Scenario(this)) {
            install.nextOtaResult = com.visionassistant.domain.task.model.OtaCheckResult(
                com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE,
                activeVersion = "1.0.1",
                catalogSeq = 2L,
                messageVi = "Đã có bản cập nhật mới. Chạm để cập nhật ngay.",
            )
            send(Action.Settings, Action.CheckModelUpdates)
            assertEquals(com.visionassistant.domain.task.model.OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
            val checksBefore = install.otaChecks.size

            // Open VQA capture, then visit Settings in-task: OTA actions must not wipe active session
            send(Action.Back)
            open(com.visionassistant.domain.task.FeatureMode.VQA)
            feed()
            send(Action.Capture)
            assertTrue(session.frozen)
            send(Action.Settings)
            assertEquals(Page.SETTINGS, state.page)
            assertNull(state.currentGuide)

            send(Action.CheckModelUpdates, Action.ApplyModelUpdates)
            assertEquals(Page.SETTINGS, state.page)
            assertEquals(checksBefore, install.otaChecks.size)
            assertEquals(0, install.preparedForUpdateCalls)

            send(Action.Back)
            assertEquals(Page.FEATURE, state.page)
            assertTrue(session.frozen)
        }
    }
}
