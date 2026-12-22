package com.visionassistant.application.startup

import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupIssue
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.port.delivery.BatchModelSmoke
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.delivery.ModelSmoke
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.CatalogRevision
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** One writer. No usable screen until the installed release has six successful inferences. */
internal class Provisioning(
    private val scope: CoroutineScope,
    private val delivery: ModelProvisioner,
    private val smoke: ModelSmoke,
    private val current: () -> StartupState,
    private val releaseForHealth: suspend () -> Unit,
    private val timing: () -> SessionTimingPolicy = { SessionTimingPolicy() },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val report: (StartupState) -> Unit,
) {
    private var request: Job? = null
    var requestedUpdate: CatalogRevision? = null
        private set
    private var resumePending = false
    private var serial = 0L
    private var milestoneSerial = 0L

    private fun nextCue(snapshot: StartupState, cue: String): StartupState =
        snapshot.copy(milestoneCue = cue, milestoneSerial = ++milestoneSerial)

    fun resume(wifiOnly: Boolean) {
        if (resumePending) start(wifiOnly)
    }

    fun pause() {
        if (request?.isActive == true) {
            serial++
            resumePending = true
            request?.cancel()
            request = null
        }
    }

    fun networkPolicyChanged(wifiOnly: Boolean, foreground: Boolean) {
        if (current().smoke != null || current().ready) return
        val waiting = current().progress.status == ProvisionStatus.WIFI_REQUIRED
        pause()
        if (waiting && !wifiOnly) resumePending = true
        if (foreground) resume(wifiOnly)
    }

    fun portableOffer(): Long? = runCatching { delivery.portableAlternativeBytes() }.getOrNull()

    fun switch(wifiOnly: Boolean) {
        val prior = current()
        if (request?.isActive == true || !(prior.ready || prior.offerPortable) || portableOffer() == null) return
        report(StartupState(switching = true, canRestore = prior.ready))
        start(wifiOnly)
    }

    fun keepInstalled() {
        val state = current()
        if (!(state.switching || state.updating) || !state.failed || !state.canRestore || request?.isActive == true) return
        requestedUpdate = null
        // Only possible before switching/publishing the active receipt. Verify again including health.
        report(StartupState())
        start(wifiOnly = true)
    }

    fun start(wifiOnly: Boolean, retry: Boolean = false) {
        if (request?.isActive == true || current().ready) return
        resumePending = false
        launchProvision(id = ++serial, wifiOnly = wifiOnly, retry = retry, target = requestedUpdate)
    }

    fun applyPendingUpdate(target: CatalogRevision, wifiOnly: Boolean) {
        if (request?.isActive == true) return
        requestedUpdate = target
        resumePending = false
        val prior = current()
        report(StartupState(updating = true, canRestore = prior.ready))
        launchProvision(id = ++serial, wifiOnly = wifiOnly, retry = false, target = target)
    }

    private suspend fun transferSource(id: Long, wifiOnly: Boolean, target: CatalogRevision?): Flow<ProvisionProgress>? {
        if (current().switching) {
            releaseForHealth()
            return delivery.ensurePortableVlm(wifiOnly)
        }
        if (target != null) {
            releaseForHealth()
            return delivery.ensureUpdateReady(target, wifiOnly)
        }
        val prior = delivery.hasPriorInstall()
        if (id != serial) return null
        report(current().copy(updating = prior))
        return if (delivery.areAllRequiredBundlesVerified()) null else delivery.ensureAllBundlesReady(wifiOnly)
    }

    private fun launchProvision(id: Long, wifiOnly: Boolean, retry: Boolean, target: CatalogRevision?) {
        request = scope.launch {
            val checkingIntroJob = launch {
                delay(timing().downloadCheckingIntroDelayMs)
                val cur = current()
                if (id == serial && !cur.ready && !cur.failed &&
                    cur.progress.status == ProvisionStatus.CHECKING &&
                    cur.smoke == null && cur.progress.percent == 0
                ) {
                    report(nextCue(cur, "Đang kiểm tra kết nối và bộ nhớ, vui lòng chờ."))
                }
            }
            try {
                report(current().copy(progress = ProvisionProgress(ProvisionStatus.CHECKING),
                    smoke = null, offerPortable = false, milestoneCue = ""))
                var announcedVerifying = false
                val source = transferSource(id, wifiOnly, target)
                if (id != serial) return@launch
                if (source != null) {
                    val installed = install(source, id, onTransferStarted = { checkingIntroJob.cancel() }) {
                        announcedVerifying = true
                    }
                    if (!installed) return@launch
                }
                checkingIntroJob.cancel()
                // A transfer-complete message alone is never proof of activation or inference.
                check(delivery.areAllRequiredBundlesVerified())
                val announceChecking = retry || current().switching || current().updating
                if (id == serial) confirmHealth(id, retry, announceChecking = announceChecking, suppressFirstInstallCue = announcedVerifying)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (id == serial) {
                    val failed = current().copy(
                        progress = ProvisionProgress(ProvisionStatus.NETWORK_ERROR),
                        canRestore = current().canRestore && (current().updating || portableOffer() != null),
                    )
                    report(nextCue(failed, failureCue(failed)))
                }
            } catch (_: Exception) {
                if (id == serial) {
                    val failed = current().copy(
                        progress = ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR),
                        canRestore = current().canRestore && (current().updating || portableOffer() != null),
                    )
                    report(nextCue(failed, failureCue(failed)))
                }
            } finally {
                checkingIntroJob.cancel()
            }
        }
    }

    private suspend fun confirmHealth(
        id: Long,
        retry: Boolean,
        announceChecking: Boolean,
        suppressFirstInstallCue: Boolean = false,
    ) {
        val initial = current().copy(progress = ProvisionProgress(ProvisionStatus.CHECKING),
            switching = false, canRestore = false)
        var checks = SmokeProgress()
        val checkingSetup = when {
            announceChecking -> nextCue(initial.copy(smoke = checks), "Sắp xong rồi. Đang kiểm tra lần cuối.")
            !suppressFirstInstallCue -> nextCue(initial.copy(smoke = checks), "Đang chuẩn bị các chức năng. Vui lòng chờ một chút.")
            else -> initial.copy(smoke = checks)
        }
        report(checkingSetup)
        var vlmWaitJob: Job? = null
        fun scheduleVlmWaitCue() {
            if (vlmWaitJob != null) return
            val waitDelay = timing().vlmSmokeWaitCueDelayMs
            vlmWaitJob = scope.launch {
                delay(waitDelay)
                val cur = current()
                if (id == serial && !cur.ready && !cur.failed &&
                    cur.smoke != null && ModelRole.VISION_LANGUAGE !in cur.smoke.results
                ) {
                    report(nextCue(cur, "Đang kiểm tra phần mô tả hình ảnh, vui lòng đợi thêm một chút."))
                }
            }
        }
        val smokeLock = Any()
        try {
            if (smoke is BatchModelSmoke) {
                smoke.checkAll(retry) { model, result ->
                    val (snapshot, finished, shouldScheduleVlm) = synchronized(smokeLock) {
                        if (id != serial) return@checkAll
                        checks = SmokeProgress(checks.results + (model to result))
                        val schedule = checks.results.size == ModelRole.entries.size - 1 &&
                            ModelRole.VISION_LANGUAGE !in checks.results
                        Triple(checks, checks.finished, schedule)
                    }
                    if (shouldScheduleVlm) scheduleVlmWaitCue()
                    if (!finished) report(checkingSetup.copy(smoke = snapshot))
                }
            } else {
                // One model at a time when smoke is sequential.
                val order = ModelRole.entries.sortedBy { it == ModelRole.VISION_LANGUAGE }
                for (model in order) {
                    if (id != serial) return
                    if (model == ModelRole.VISION_LANGUAGE) scheduleVlmWaitCue()
                    val result = try {
                        smoke.check(model, retry)
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        SmokeResult.INTERRUPTED
                    } catch (_: Exception) {
                        SmokeResult.INVALID
                    }
                    if (id != serial) return
                    checks = SmokeProgress(checks.results + (model to result))
                    if (!checks.finished) report(checkingSetup.copy(smoke = checks))
                }
            }
        } finally {
            vlmWaitJob?.cancel()
        }
        if (id != serial) return
        val canSwitch = checks.results[ModelRole.VISION_LANGUAGE] in
            setOf(SmokeResult.INVALID, SmokeResult.INTERRUPTED) && portableOffer() != null
        if (checks.accepted) {
            report(StartupState(ProvisionProgress(ProvisionStatus.READY, 100), smoke = checks))
            if (id == serial) requestedUpdate = null
        } else {
            val failed = initial.copy(smoke = checks, offerPortable = canSwitch)
            report(nextCue(failed, failureCue(failed)))
        }
    }

    private suspend fun install(
        source: Flow<ProvisionProgress>,
        id: Long,
        onTransferStarted: () -> Unit,
        onVerifyingAnnounced: () -> Unit = {},
    ): Boolean {
        var last: ProvisionStatus? = null
        val announcements = TransferAnnouncements(timing, nowMs, onVerifyingAnnounced)
        source.collect { progress ->
            if (id == serial) {
                last = progress.status
                if (last != ProvisionStatus.CHECKING) onTransferStarted()
                if (last != ProvisionStatus.READY) {
                    val next = progress.copy(percent = maxOf(current().progress.percent, progress.percent))
                    val updated = current().copy(progress = next)
                    val cue = announcements.next(updated)
                    report(if (cue == null) updated else nextCue(updated, cue))
                }
            }
        }
        if (id != serial) return false
        val ready = last == ProvisionStatus.READY
        if (!ready && !current().failed) {
            val failed = current().copy(progress = ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR))
            report(nextCue(failed, failureCue(failed)))
        }
        return ready
    }

}

internal fun failureCue(setup: StartupState): String {
    val smoke = setup.smoke
    if (smoke?.failed == true) {
        return when (smoke.issue) {
            StartupIssue.RESOURCES ->
                "Máy đang thiếu bộ nhớ hoặc hơi nóng. Đóng ứng dụng khác rồi chọn Thử lại."
            StartupIssue.STORAGE ->
                "Không đủ dung lượng trống để chạy. Hãy giải phóng bộ nhớ rồi chọn Thử lại."
            StartupIssue.INTERRUPTED ->
                "Quá trình kiểm tra trước bị gián đoạn. Chọn Thử lại để tiếp tục."
            else -> "Chưa khởi động được ứng dụng. Chọn Thử lại."
        }
    }
    val p = setup.progress
    return when (p.status) {
        ProvisionStatus.WIFI_REQUIRED ->
            "Đang chờ Wi-Fi để tải về. Kết nối Wi-Fi hoặc chọn Dùng mạng di động."
        ProvisionStatus.NETWORK_ERROR ->
            "Mất kết nối mạng khi tải về. Kiểm tra mạng rồi chọn Tải lại."
        ProvisionStatus.INTEGRITY_ERROR ->
            "Phần tải về chưa khớp hoặc bị gián đoạn. Chọn Tải lại để tiếp tục."
        ProvisionStatus.INSUFFICIENT_STORAGE -> {
            val missing = (p.requiredMb - p.availableMb).coerceAtLeast(0)
            if (missing > 0) "Máy chưa đủ dung lượng, cần giải phóng thêm $missing mê ga bai rồi chọn Kiểm tra lại."
            else "Máy chưa đủ dung lượng. Hãy xóa bớt tệp rồi chọn Kiểm tra lại."
        }
        else -> "Chưa thể hoàn tất cài đặt. Chọn Thử lại."
    }
}
