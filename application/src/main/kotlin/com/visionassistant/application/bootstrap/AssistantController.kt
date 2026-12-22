package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.needsCameraRecovery
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.delivery.ModelSmoke
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.settings.PreferenceActions
import com.visionassistant.application.startup.OtaUpdateActions
import com.visionassistant.application.startup.Provisioning
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.session.transition.DialogTransitions
import com.visionassistant.application.workspace.session.transition.GuideTransitions
import com.visionassistant.application.workspace.session.transition.NavigationTransitions
import com.visionassistant.application.workspace.session.transition.PreferenceTransitions
import com.visionassistant.application.workspace.session.transition.ScreenStore
import com.visionassistant.application.workspace.session.transition.UpdateTransitions
import com.visionassistant.application.workspace.session.transition.WorkspaceTransitions
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** One controller per Android ViewModel. Only Android sends lifecycle, permission and preview events. */
class AssistantController(
    private val scope: CoroutineScope,
    private val preferences: PreferencesStore,
    private val provisioner: ModelProvisioner,
    smoke: ModelSmoke,
    private val loadServices: suspend () -> FeatureServices,
) {
    private val ui = ScreenStore { draft -> runtime?.targets?.request(draft) }
    private val vault = FrameBufferVault()
    val photos = vault.reader
    val state = ui.state
    private val view get() = state.value
    private val prefs get() = view.settings.preferences
    private val requests = Channel<SystemRequest>(Channel.BUFFERED)
    val systemRequests = requests.receiveAsFlow()
    private var starting = false
    private var bindings: WorkspaceBindings? = null
    private val services get() = bindings?.services
    private val runtime get() = bindings?.runtime
    private val sound get() = bindings?.audio
    private val capture get() = bindings?.capture
    private val light get() = bindings?.light
    private val ota: OtaUpdateActions
    private val setup = Provisioning(
        scope,
        provisioner,
        smoke,
        { view.setup },
        { runtime?.releaseForHealth() },
        { services?.timing ?: SessionTimingPolicy() },
        { services?.now?.invoke() ?: (System.nanoTime() / 1_000_000L) },
    ) { snapshot ->
        val previousSerial = view.setup.milestoneSerial
        if (view.waitingForVision && snapshot.ready) {
            ui.edit { copy(feed = Feed.OPENING, bindGeneration = ui.nextFeed(), notification = WorkspaceNotice.None) }
        }
        val fromSetupToHome = view.page == Page.SETUP && snapshot.ready
        val next = if (fromSetupToHome) Page.HOME else view.page
        val walk = if (fromSetupToHome) guideWalk.firstVisit() else view.walk
        val nextOta = ota.resolveOnSetupReady(snapshot.ready, view.settings.otaCheck)
        ui.set(view.copy(
            page = next,
            setup = snapshot,
            walk = walk,
            settings = view.settings.copy(otaCheck = nextOta),
            message = if (snapshot.ready) "" else view.message,
        ))
        if (snapshot.ready) {
            cancelSetupTips()
            sound?.shutdownSetupFallback()
            if (fromSetupToHome) {
                if (!walk.enabled && !view.settings.access.touchExploration) {
                    sound?.feedback("Ứng dụng đã sẵn sàng.")
                }
                ota.maybeAutoCheckOta()
            }
        } else if (snapshot.failed) {
            cancelSetupTips()
        }
        if (snapshot.milestoneSerial != previousSerial && snapshot.milestoneCue.isNotBlank()) {
            ui.reader(snapshot.milestoneCue)
            if (!snapshot.ready && !view.settings.access.touchExploration &&
                (view.page == Page.SETUP || (view.waitingForVision && services?.voice?.isTtsReady == true))
            ) {
                lastSetupMilestoneAtMs = nowMs()
                sound?.announceSetupCue(snapshot.milestoneCue)
            }
        }
        syncSetupTipLoop()
    }
    private var setupTipJob: kotlinx.coroutines.Job? = null
    private var setupTipIndex = 0
    private var lastSetupMilestoneAtMs = Long.MIN_VALUE

    private fun nowMs(): Long = services?.now?.invoke() ?: (System.nanoTime() / 1_000_000L)

    private fun shouldSpeakSetupTips(): Boolean =
        view.page == Page.SETUP && !view.setup.ready && !view.setup.failed &&
            view.foreground && view.prompt == null && !view.settings.access.touchExploration

    private fun cancelSetupTips() {
        setupTipJob?.cancel()
        setupTipJob = null
    }

    private fun syncSetupTipLoop() {
        if (!shouldSpeakSetupTips()) {
            cancelSetupTips()
            return
        }
        if (setupTipJob?.isActive == true) return
        val intervalMs = (services?.timing ?: SessionTimingPolicy()).bootTipRotationMs.coerceAtLeast(12_000L)
        setupTipJob = scope.launch {
            val tips = FirstUse.bootTips
            while (shouldSpeakSetupTips()) {
                val sinceMilestone = if (lastSetupMilestoneAtMs == Long.MIN_VALUE) intervalMs
                    else (nowMs() - lastSetupMilestoneAtMs).coerceAtLeast(0L)
                val waitMs = if (sinceMilestone < intervalMs) intervalMs - sinceMilestone else intervalMs
                kotlinx.coroutines.delay(waitMs)
                if (!shouldSpeakSetupTips()) break
                val quietGap = lastSetupMilestoneAtMs == Long.MIN_VALUE || nowMs() - lastSetupMilestoneAtMs >= intervalMs
                if (quietGap && sound?.isSpeakingNow != true) {
                    sound?.announceSetupCue(tips[setupTipIndex % tips.size])
                    setupTipIndex++
                    lastSetupMilestoneAtMs = nowMs()
                }
            }
        }
    }
    private val preferenceActions: PreferenceActions
    private val guideWalk: GuideWalkActions
    private val navigation: WorkspaceNavigator
    private val dialogs: DialogActions
    private val workspaceActions: WorkspaceActions

    init {
        ota = OtaUpdateActions(scope, UpdateTransitions(ui), provisioner, setup, { sound }) { returnToSetup() }
        preferenceActions = PreferenceActions(
            scope,
            PreferenceTransitions(ui),
            preferences,
            setup,
            { runtime?.speech?.stopPlayback() },
            { sound },
            ota,
        ) { confirmLeave(Prompt.DisableGuide) }
        guideWalk = GuideWalkActions(GuideTransitions(ui), preferenceActions, { sound }) { confirmLeave(Prompt.SkipGuide) }
        navigation = WorkspaceNavigator(NavigationTransitions(ui), guideWalk, { bindings }) { ota.maybeAutoCheckOta() }
        dialogs = DialogActions(
            DialogTransitions(ui),
            requests,
            setup,
            guideWalk,
            { sound },
            { capture },
            { navigation.navigate(Page.HOME) },
            { navigation.transferImage(previousApproved = true) },
        )
        workspaceActions = WorkspaceActions(
            WorkspaceTransitions(ui),
            { capture },
            { light },
            { sound },
            { services?.haptics },
            { navigation.transferImage() },
        )
        preferenceActions.observeChanges()
        bootstrap()
    }

    private fun returnToSetup() = navigation.navigate(Page.SETUP)

    private fun bootstrap() {
        if (starting) return
        starting = true
        scope.launch {
            try {
                val stored = preferences.preferencesFlow.catch { emit(AppPreferences()) }.first()
                ui.set(view.copy(settings = view.settings.copy(preferences = stored)))
                bindings = WorkspaceBindings(scope, ui, vault, loadServices()) {
                    setup.portableOffer()?.let {
                        cancelSetupTips()
                        ui.dialog(Prompt.PortableVision(it))
                    }
                }
                if (view.foreground) setup.start(stored.wifiOnlyModelDownload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui.set(view.copy(setup = StartupState(ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR))))
            } finally {
                starting = false
            }
        }
    }

    fun foreground(access: DeviceAccess) {
        val previousAccess = view.settings.access
        val changed = access.camera != previousAccess.camera
        val micGrantedChanged = (access.mic == Access.GRANTED) != (previousAccess.mic == Access.GRANTED)
        val cameraGrantedChanged = (access.camera == Access.GRANTED) != (previousAccess.camera == Access.GRANTED)
        val micBlockedNow = access.mic == Access.BLOCKED && previousAccess.mic != Access.BLOCKED
        if (access.touchExploration != previousAccess.touchExploration || changed && view.session?.requiresPreview == true)
            sound?.interrupt(resetVisit = true)
        if (access.touchExploration) {
            cancelSetupTips()
            sound?.stopSetupFallback()
        }
        ui.set(view.copy(settings = view.settings.copy(access = access), foreground = true))
        if (access.mic != Access.GRANTED && view.recording) sound?.cancel(notify = true)
        if (view.page == Page.PERMISSIONS && (cameraGrantedChanged || micGrantedChanged)) {
            val parts = buildList {
                if (cameraGrantedChanged) {
                    add(if (access.camera == Access.GRANTED) "Đã bật quyền dùng camera." else "Đã tắt quyền dùng camera.")
                }
                if (micGrantedChanged) {
                    add(if (access.mic == Access.GRANTED) "Đã bật quyền dùng micrô." else "Đã tắt quyền dùng micrô.")
                }
            }
            val cue = parts.joinToString(" ")
            ui.reader(cue)
            sound?.feedback(cue)
        }
        if (micBlockedNow && view.page == Page.FEATURE && view.session?.let { it.asking || it.finder } == true) {
            val msg = "Quyền micrô đang tắt. Bạn vẫn có thể gõ hoặc bật lại trong Cài đặt."
            ui.note(msg, Tone.WARNING)
            sound?.feedback(msg)
        }
        if (changed) {
            if (access.camera != Access.GRANTED) {
                light?.stop()
                capture?.lostPreview("Đã mất quyền camera.")
            }
            ui.edit { copy(feed = Feed.OPENING, bindGeneration = ui.nextFeed()) }
        }
        if (runtime != null) {
            if (view.page == Page.SETUP && !view.setup.failed) setup.start(prefs.wifiOnlyModelDownload)
            else setup.resume(prefs.wifiOnlyModelDownload)
        }
        syncSetupTipLoop()
        navigation.maybeAnnounceExpiredResult(micBlockedNow)
        if (view.page == Page.HOME && view.setup.ready) ota.maybeAutoCheckOta()
    }

    fun background(changingConfiguration: Boolean = false, documentPicker: Boolean = false) {
        if (!view.foreground) return
        cancelSetupTips()
        setup.pause()
        light?.stop()
        sound?.stopSetupFallback()
        if (ui.session == null) sound?.cancel()
        capture?.pause()
        val choosing = documentPicker && view.session?.saving == Saving.WRITING && view.session?.zoomed == true
        navigation.onBackground(changingConfiguration, choosing)
        ui.set(view.copy(foreground = false, prompt = null, playback = view.playback.copy(resultLive = false)))
    }

    fun settingsUnavailable() {
        val text = "Chưa mở được cài đặt máy. Hãy kiểm tra quyền của ứng dụng."
        if (view.session != null) ui.note(text, Tone.ERROR) else ui.message(text)
        sound?.feedback(text)
    }

    fun trimMemory() {
        if (!view.setup.ready) return
        val features = runtime ?: return
        light?.stop()
        val interrupted = view.session?.busy == true || view.recording
        if (view.foreground) {
            if (interrupted) {
                capture?.pause()
                val text = "Đã dừng xử lý để giải phóng bộ nhớ. Hãy thử lại."
                ui.note(text, Tone.WARNING)
                sound?.feedback(text)
            }
        }
        features.sessions.releaseIdleGraphs(scope)
    }

    fun dispose() {
        cancelSetupTips()
        light?.close()
        setup.pause()
        sound?.shutdownSetupFallback()
        sound?.cancel()
        runtime?.sessions?.cancelAndBumpEpoch()
        runtime?.conversation?.clearSession()
        ui.set(AssistantState(foreground = false))
        requests.close()
    }

    private fun confirmLeave(reason: Prompt) {
        cancelSetupTips()
        sound?.interrupt()
        ui.dialog(reason)
    }

    fun photoSaved(request: SystemRequest.SavePhoto, result: Saving) =
        dialogs.photoSaved(request, result)

    private fun back() {
        val session = view.session
        when {
            view.prompt != null -> dialogs.closeDialog()
            !view.setup.ready -> requests.trySend(SystemRequest.Exit)
            session != null && view.page == Page.PERMISSIONS -> navigation.workspacePage(Page.SETTINGS)
            session != null && view.page == Page.SETTINGS -> navigation.workspacePage(Page.FEATURE)
            view.recording -> sound?.cancel(notify = true)
            session?.zoomed == true -> workspaceActions.togglePhoto()
            // A pending Finder → VQA shutter must not replace a draft behind a leave dialog.
            session?.finder == true && session.operation == Operation.CAPTURING -> capture?.stopOperation(session.operationId)
            session?.replacement == true -> { light?.stop(); capture?.cancelReplacement() }
            session?.chatVisible == true -> confirmLeave(Prompt.LeaveConversation)
            session?.resultPhotoVisible == true && !session.busy -> confirmLeave(Prompt.LeaveResult)
            session?.finder == true && session.following -> { light?.stop(); capture?.endFinder(userStopped = true) }
            session?.finder == true && session.draft.isNotBlank() -> confirmLeave(Prompt.LeaveDraft)
            view.page == Page.PERMISSIONS -> navigation.navigate(Page.SETTINGS)
            view.page == Page.SETTINGS -> {
                val completedWalk = view.walk.featuresDone && view.currentGuide?.tip?.target == FirstUse.Target.BACK
                if (completedWalk) guideWalk.finishGuide()
                navigation.navigate(Page.HOME, announceHome = !completedWalk)
                if (completedWalk) {
                    sound?.feedback("Đã hoàn thành hướng dẫn. Bạn đang ở Trang chủ và sẵn sàng sử dụng.")
                }
            }
            view.page == Page.HOME || view.page == Page.SETUP -> requests.trySend(SystemRequest.Exit)
            else -> navigation.navigate(Page.HOME)
        }
    }

    fun send(action: Action) {
        if (!view.foreground) return
        when (action) {
            is Action.Dialog -> handleDialog(action)
            is Action.Command -> handleCommand(action)
        }
    }

    private fun handleCommand(action: Action.Command) {
        if (!view.acceptsCommand(action)) return
        if (action.requiresAvailableSession && runtime?.sessions?.recovering == true) {
            val message = Instructions.failure(TaskFailureReason.RECOVERING)
            ui.note(message, Tone.WARNING)
            sound?.feedback(message)
            return
        }
        if (view.shouldStopPlayback(action)) sound?.interrupt()
        when (action) {
            is Action.Guidance -> guideWalk.handle(action)
            is Action.Navigation -> handleNavigationAndSetup(action)
            is Action.WorkspaceCommand -> workspaceActions.handle(action)
            is Action.Playback -> handlePlayback(action)
            is Action.Preferences -> preferenceActions.handle(action)
        }
    }

    private fun handleDialog(action: Action.Dialog) {
        when (action) {
            is Action.PromptVisible -> {
                cancelSetupTips()
                sound?.prompt(action)
            }
            is Action.Confirm -> if (view.prompt != null && action.id == view.promptId) {
                dialogs.confirm()
                syncSetupTipLoop()
            }
            is Action.DismissPrompt -> if (view.prompt != null && action.id == view.promptId) {
                dialogs.closeDialog()
                syncSetupTipLoop()
            }
        }
    }

    private fun handleNavigationAndSetup(action: Action.Navigation) {
        when (action) {
            Action.Back -> back()
            Action.Dismiss -> {
                dialogs.closeDialog()
                syncSetupTipLoop()
            }
            Action.OpenIntro -> if (view.page == Page.SETTINGS && view.setup.ready) {
                if (view.walk.enabled) confirmLeave(Prompt.RestartGuide) else guideWalk.restartGuide()
            }
            Action.OfferPortable -> if (view.setup.offerPortable && view.setup.failed) {
                setup.portableOffer()?.let {
                    cancelSetupTips()
                    ui.dialog(Prompt.PortableVision(it))
                }
            }
            Action.Settings -> if (view.page == Page.HOME) navigation.navigate(Page.SETTINGS)
                else if (view.canOpenPreferences) navigation.workspacePage(Page.SETTINGS)
            Action.Permissions -> if (view.page == Page.SETTINGS) {
                if (view.session == null) navigation.navigate(Page.PERMISSIONS) else navigation.workspacePage(Page.PERMISSIONS)
            }
            is Action.Permission -> when {
                // Settings manages existing grants. Only Record -> Permission -> Confirm can ask for mic.
                view.page == Page.PERMISSIONS -> {
                    sound?.feedback("Đang mở cài đặt quyền của ứng dụng.")
                    requests.trySend(SystemRequest.AppSettings)
                }
                action.sensor == Sensor.CAMERA && view.needsCameraRecovery ->
                    dialogs.requestPermission(Sensor.CAMERA)
                else -> Unit
            }
            is Action.Open -> if (view.page == Page.HOME) navigation.open(action.mode)
            Action.UseMobile -> if (view.setup.progress.status == ProvisionStatus.WIFI_REQUIRED) {
                cancelSetupTips()
                ui.dialog(Prompt.MobileData)
            }
            Action.KeepInstalled -> setup.keepInstalled()
            Action.RetrySetup -> if (view.setup.failed) {
                if (runtime == null) bootstrap() else setup.start(prefs.wifiOnlyModelDownload, retry = true)
            }
        }
    }

    private fun handlePlayback(action: Action.Playback) {
        when (action) {
            is Action.ReadAnswer -> sound?.readAnswer(action.turn, action.includeQuestion)
            Action.Record -> sound?.record()
            Action.FinishVoice -> sound?.finish()
            Action.CancelVoice -> if (view.recording) sound?.cancel(notify = true)
            Action.ToggleSpeech -> sound?.manual()
            Action.HearInstructions -> sound?.playFeatureGuide()
            Action.SampleVoice -> sound?.sampleVoice()
        }
    }
}
