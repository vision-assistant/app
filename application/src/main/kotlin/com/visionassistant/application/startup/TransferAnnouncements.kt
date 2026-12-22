package com.visionassistant.application.startup

import com.visionassistant.application.api.StartupState
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy

/** One transfer owns its own pacing. An update can reuse any subset of the installed files. */
internal class TransferAnnouncements(
    private val timing: () -> SessionTimingPolicy,
    private val nowMs: () -> Long,
    private val onVerification: () -> Unit,
) {
    private var started = false
    private var checking = false
    private var bundle: BundleId? = null
    private var bucket = 0
    private var lastPercent = -1
    private var lastTimeMs = 0L

    fun next(state: StartupState): String? = when (state.progress.status) {
        ProvisionStatus.DOWNLOADING -> download(state)
        ProvisionStatus.VERIFYING -> {
            val terminal = state.progress.activeBundle == null || state.progress.activeBundle == BundleId.VLM
            if (!terminal || checking) null else {
                checking = true
                onVerification()
                "Đã tải xong tất cả. Đang kiểm tra lần cuối trước khi mở."
            }
        }
        ProvisionStatus.WIFI_REQUIRED, ProvisionStatus.INSUFFICIENT_STORAGE,
        ProvisionStatus.NETWORK_ERROR, ProvisionStatus.INTEGRITY_ERROR -> failureCue(state)
        ProvisionStatus.CHECKING, ProvisionStatus.READY -> null
    }

    private fun download(state: StartupState): String? {
        val progress = state.progress
        val policy = timing()
        val now = nowMs()
        val step = policy.downloadProgressStepPercent.coerceIn(1, 50)
        val milestone = progress.percent / step * step
        val changed = bundle != null && progress.activeBundle != null && bundle != progress.activeBundle
        bundle = progress.activeBundle ?: bundle

        val line = when {
            !started -> {
                started = true
                if (state.switching || state.updating) "Đang bắt đầu tải bản cập nhật."
                else "Đang bắt đầu tải dữ liệu cần thiết. Vui lòng giữ kết nối."
            }
            changed && bundle == BundleId.SPECIALISTS -> "Đang tải dữ liệu nhận diện."
            changed && bundle == BundleId.VLM -> "Đang tải dữ liệu đọc và mô tả hình ảnh."
            milestone > bucket && milestone in step until 100 &&
                now - lastTimeMs >= policy.downloadProgressMinIntervalMs -> "Đã tải được $milestone phần trăm."
            progress.percent > lastPercent && now - lastTimeMs >= policy.downloadHeartbeatMs ->
                "Đang tải, đã được ${progress.percent} phần trăm."
            else -> return null
        }
        bucket = maxOf(bucket, milestone)
        lastPercent = progress.percent
        lastTimeMs = now
        return line
    }
}
