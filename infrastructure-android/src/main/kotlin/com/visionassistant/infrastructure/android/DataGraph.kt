package com.visionassistant.infrastructure.android

import android.content.Context
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.delivery.ModelSmoke
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.infrastructure.android.audio.AndroidHapticFeedback
import com.visionassistant.infrastructure.android.audio.OfflineSpeechEngine
import com.visionassistant.infrastructure.android.audio.SystemTtsFallback
import com.visionassistant.infrastructure.android.camera.CameraController
import com.visionassistant.infrastructure.android.camera.CameraPreviewBinder
import com.visionassistant.infrastructure.android.camera.PostureMonitor
import com.visionassistant.infrastructure.android.catalog.AssetCatalogLoader
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.delivery.ota.BundledCatalog
import com.visionassistant.infrastructure.android.delivery.ota.HttpReleaseModelSource
import com.visionassistant.infrastructure.android.delivery.ota.LocalModelStore
import com.visionassistant.infrastructure.android.delivery.ota.ModelPackageProvisioner
import com.visionassistant.infrastructure.android.delivery.ota.OtaReleaseStore
import com.visionassistant.infrastructure.android.delivery.ota.ReleaseIndex
import com.visionassistant.infrastructure.android.health.SilentSmoke
import com.visionassistant.infrastructure.android.inference.MemoryThermalGuard
import com.visionassistant.infrastructure.android.inference.NativeSpecialistEngine
import com.visionassistant.infrastructure.android.inference.NativeVlmEngine
import com.visionassistant.infrastructure.android.inference.StageLedger
import com.visionassistant.infrastructure.android.inference.StageRecord
import com.visionassistant.infrastructure.android.preferences.DataStorePreferences
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths

/**
 * Creates Android implementations of the application ports
 * and the narrow preview binder ([CameraPreviewBinder]).
 */
class DataGraph(context: Context) {
    private val appContext = context.applicationContext

    private val dataStorePreferences by lazy { DataStorePreferences(appContext) }
    private val androidHapticsLazy = lazy { AndroidHapticFeedback(appContext) }
    private val androidHaptics by androidHapticsLazy
    private val memoryThermalGuardLazy = lazy { MemoryThermalGuard(appContext) }
    private val memoryThermalGuard by memoryThermalGuardLazy

    private val capabilityProber by lazy { DeviceCapabilityProber(appContext) }
    private val releaseIndex by lazy {
        ReleaseIndex(remoteModelSource, capabilityProber::probeProfile) {
            appContext.assets.open(AssetPaths.RELEASES_RUNTIME_MEMBERS).use { it.readBytes() }
        }
    }
    private val localModelStore by lazy { LocalModelStore(appContext, releaseIndex) }
    private val otaReleaseStore by lazy { OtaReleaseStore(appContext) }
    private val remoteModelSource by lazy {
        HttpReleaseModelSource(HttpReleaseModelSource.DEFAULT_RELEASE_BASE_URL,
            initialCatalog = BundledCatalog { appContext.assets.open(AssetPaths.RELEASES_CATALOG).use { it.readBytes() } },
            otaStore = otaReleaseStore,
        )
    }
    private val provisionerImpl by lazy {
        ModelPackageProvisioner(
            context = appContext,
            prober = capabilityProber,
            store = localModelStore,
            remoteSource = remoteModelSource,
            releases = releaseIndex,
        )
    }

    private val postureMonitor by lazy { PostureMonitor(appContext) }
    private val cameraControllerLazy = lazy { CameraController(appContext, postureMonitor) }
    private val cameraController by cameraControllerLazy

    val modelSmoke: ModelSmoke by lazy { SilentSmoke(appContext, localModelStore, assetCatalogLoader, memoryThermalGuard) }
    private val events = StageLedger(enabled = appContext.applicationInfo.flags and
        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
    fun recentStages(): List<StageRecord> = events.snapshot()

    private val nativeVlmEngine by lazy { NativeVlmEngine(appContext, memoryThermalGuard, events) }
    private val nativeSpecialistEngine by lazy { NativeSpecialistEngine(appContext, memoryThermalGuard, events) }
    private val offlineSpeechEngineLazy = lazy { OfflineSpeechEngine(appContext, localModelStore, androidHaptics, events) }
    private val offlineSpeechEngine by offlineSpeechEngineLazy
    private val systemTtsFallbackLazy = lazy { SystemTtsFallback(appContext) }
    private val systemTtsFallback by systemTtsFallbackLazy
    private val assetCatalogLoader by lazy { AssetCatalogLoader(appContext) }

    val preferencesStore: PreferencesStore get() = dataStorePreferences
    val haptics: HapticFeedback get() = androidHaptics
    val modelStore: ModelStore get() = localModelStore
    val modelProvisioner: ModelProvisioner get() = provisionerImpl
    val frameSource: FrameSource get() = cameraController
    val previewBinder: CameraPreviewBinder get() = cameraController
    val vlmEngine: VlmEngine get() = nativeVlmEngine
    val specialistEngine: SpecialistVisionEngine get() = nativeSpecialistEngine
    val speechEngine: SpeechEngine get() = offlineSpeechEngine
    val setupCueSpeaker: SetupCueSpeaker get() = systemTtsFallback

    val isThermalThrottling: Boolean
        get() = memoryThermalGuard.isThermalThrottling

    val isThermalSevere: Boolean
        get() = memoryThermalGuard.isThermalSevere

    val isLowMemory: Boolean
        get() = memoryThermalGuard.isLowAvailableRam()

    val shouldEvictVlmForSpecialist: Boolean
        get() = memoryThermalGuard.shouldEvictVlmForSpecialist()

    val memoryPressure get() = memoryThermalGuard.evictions

    fun close() {
        if (cameraControllerLazy.isInitialized()) cameraController.shutdown()
        if (systemTtsFallbackLazy.isInitialized()) systemTtsFallback.shutdown()
        if (offlineSpeechEngineLazy.isInitialized()) offlineSpeechEngine.stopAudio()
        if (androidHapticsLazy.isInitialized()) androidHaptics.close()
        if (memoryThermalGuardLazy.isInitialized()) memoryThermalGuard.close()
    }

    fun loadPromptCatalog(): PromptCatalog = assetCatalogLoader.loadPromptCatalog()

    fun loadCocoLexicon(): List<CocoEntry> = assetCatalogLoader.loadCocoLexicon()

    fun loadObjects365Lexicon(): List<CocoEntry> = assetCatalogLoader.loadObjects365Lexicon()

    fun loadObjectLexicon(expectedClasses: Int): List<CocoEntry> = assetCatalogLoader.loadObjectLexicon(expectedClasses)

    fun loadTrafficSigns(): List<SignEntry> = assetCatalogLoader.loadTrafficSigns()
}
