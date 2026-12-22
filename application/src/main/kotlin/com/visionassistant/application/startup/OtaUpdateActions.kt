package com.visionassistant.application.startup

import com.visionassistant.application.api.Page
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.workspace.feedback.AudioActions
import com.visionassistant.application.workspace.session.transition.UpdateTransitions
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Handles silent home OTA checks, manual checks in Settings, and applying verified updates. */
internal class OtaUpdateActions(
    private val scope: CoroutineScope,
    private val ui: UpdateTransitions,
    private val provisioner: ModelProvisioner,
    private val setup: Provisioning,
    private val sound: () -> AudioActions?,
    private val navigateToSetup: () -> Unit,
) {
    private val view get() = ui.current
    private val prefs get() = view.settings.preferences
    private var autoOtaCheckedThisSession = false
    private var otaCheckJob: Job? = null

    fun resolveOnSetupReady(ready: Boolean, offered: OtaCheckResult): OtaCheckResult {
        if (!ready || offered.status != OtaCheckStatus.UPDATE_AVAILABLE ||
            setup.requestedUpdate != offered.revision
        ) return offered
        autoOtaCheckedThisSession = true
        return offered.copy(status = OtaCheckStatus.UP_TO_DATE, messageVi = "Đã cập nhật lên phiên bản mới nhất.")
    }

    fun maybeAutoCheckOta() {
        if (autoOtaCheckedThisSession || otaCheckJob?.isActive == true) return
        if (!view.foreground || !view.setup.ready || view.page != Page.HOME) return
        otaCheckJob = scope.launch {
            val onWifi = runCatching { provisioner.isWifiConnected() }.getOrDefault(false)
            if (!onWifi || autoOtaCheckedThisSession) return@launch
            autoOtaCheckedThisSession = true
            val outcome = try {
                provisioner.checkModelUpdates(prefs.wifiOnlyModelDownload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            if (outcome.status == OtaCheckStatus.UPDATE_AVAILABLE || outcome.status == OtaCheckStatus.UP_TO_DATE) {
                ui.result(outcome)
            }
        }
    }

    fun applyModelUpdates() {
        if (view.session != null) return
        val currentOta = view.settings.otaCheck
        if (currentOta.status != OtaCheckStatus.UPDATE_AVAILABLE || otaCheckJob?.isActive == true) return
        autoOtaCheckedThisSession = true
        navigateToSetup()
        setup.applyPendingUpdate(currentOta.revision, prefs.wifiOnlyModelDownload)
    }

    fun checkModelUpdates() {
        if (view.session != null || otaCheckJob?.isActive == true) return
        autoOtaCheckedThisSession = true
        val prior = view.settings.otaCheck
        ui.checking(prior)
        if (view.page == Page.SETTINGS) sound()?.feedback("Đang kiểm tra bản cập nhật mới.")
        otaCheckJob = scope.launch {
            val outcome = try {
                provisioner.checkModelUpdates(prefs.wifiOnlyModelDownload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                OtaCheckResult(
                    status = OtaCheckStatus.OFFLINE_FALLBACK,
                    activeVersion = prior.activeVersion,
                    catalogSeq = prior.catalogSeq,
                    messageVi = "Chưa thể kiểm tra cập nhật lúc này. Vui lòng thử lại sau.",
                )
            }
            ui.result(outcome)
            if (view.page == Page.SETTINGS && outcome.messageVi.isNotBlank()) {
                ui.reader(outcome.messageVi)
                sound()?.feedback(outcome.messageVi)
            }
        }
    }
}
