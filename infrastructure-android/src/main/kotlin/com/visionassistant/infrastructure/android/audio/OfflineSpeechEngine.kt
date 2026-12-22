package com.visionassistant.infrastructure.android.audio

import android.content.Context
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityManager
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.domain.speech.SpeechAudioAlert
import com.visionassistant.domain.speech.SpeechAudioPolicy
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.delivery.ota.LocalModelStore
import com.visionassistant.infrastructure.android.inference.NativeLibraries
import com.visionassistant.infrastructure.android.inference.RouteSelector
import com.visionassistant.infrastructure.android.inference.RuntimeEnvironment
import com.visionassistant.infrastructure.android.inference.StageLedger
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import com.visionassistant.infrastructure.nativeapi.NativeSpeech
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class OfflineSpeechEngine(
    private val context: Context,
    private val store: LocalModelStore,
    private val haptics: AndroidHapticFeedback,
    private val events: StageLedger,
    private val audioPolicy: SpeechAudioPolicy = SpeechAudioPolicy(),
) : SpeechEngine {
    @Volatile private var speechRevision: String? = null
    @Volatile private var hapticsEnabled = true
    private val _audioAlerts = MutableSharedFlow<SpeechAudioAlert>(extraBufferCapacity = 8)
    override val audioAlerts: Flow<SpeechAudioAlert> = _audioAlerts.asSharedFlow()
    private val output by lazy {
        SpeechOutput(context, haptics, hapticEnabled = { hapticsEnabled }) { alert -> _audioAlerts.tryEmit(alert) }
    }
    private val mic by lazy {
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        Microphone(haptics, audioPolicy, context = context, isTouchExploration = {
            accessibility?.isTouchExplorationEnabled == true
        })
    }
    private val selector = RouteSelector()
    private val recognition = Mutex()
    private val libraries: File? = context.applicationInfo.nativeLibraryDir?.let(::File)
    private fun lib(name: String) = libraries?.let { File(it, name) }?.takeIf { it.isFile }?.absolutePath ?: name

    override val supportsPreparedSpeech = true
    override val hasMicrophone get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
    override val isTtsReady get() = store.coreReady && NativeRuntime.isLoaded
    override val isSttReady get() = store.coreReady && NativeRuntime.isLoaded

    override suspend fun synthesizeClausePcm(
        clauseVi: String,
        shouldContinue: () -> Boolean,
    ): ShortArray? = synthesizeClausePcm(clauseVi, 1f, shouldContinue)

    override suspend fun synthesizeClausePcm(
        clauseVi: String,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): ShortArray? = withContext(Dispatchers.IO) {
        if (clauseVi.isBlank() || !shouldContinue() || !isTtsReady) return@withContext null
        val desc = store.getDescriptor(ModelRole.TEXT_TO_SPEECH)
        // Synthesize at native Piper prosody rate; AudioTrack plays prepared PCM at native 1.0f rate.
        val espeak = File(desc.runtimeRootPath, "espeak-ng-data")
        if (!espeak.isDirectory || !shouldContinue()) return@withContext null
        RuntimeEnvironment.configure(context, desc.runtimeRootPath)
        val ort = lib(NativeLibraries.ONNX_RUNTIME)
        val call = events.begin(desc.modelId, desc.bundleVersion)
        val start = System.nanoTime()
        if (events.enabled) speechRevision = desc.bundleVersion
        val safeSpeed = if (speedScale.isFinite()) {
            speedScale.coerceIn(AppPreferences.MIN_SPEECH_SPEED, AppPreferences.MAX_SPEECH_SPEED)
        } else 1f
        val lengthScale = 1f / safeSpeed
        val samples = NativeSpeech.synthesizePiperClause(
            desc.artifactRootPath, lib(NativeLibraries.ESPEAK_NG), espeak.absolutePath, ort, ort, "",
            clauseVi, lengthScale,
        )
        call.record(call.nextAttempt(), "espeak+piper_mono", File(ort).name,
            if (samples == null || samples.isEmpty()) "failed" else "ok", (System.nanoTime() - start) / 1000)
        // The caller becomes the sole owner of PCM and clears the buffer on playback or cancellation.
        if (!shouldContinue()) {
            samples?.fill(0)
            return@withContext null
        }
        samples
    }

    override suspend fun playPreparedPcm(pcmSamples: ShortArray, speedScale: Float, shouldContinue: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val revision = speechRevision
            if (!events.enabled || revision == null) return@withContext output.play(pcmSamples, speedScale, shouldContinue)
            val start = System.nanoTime()
            // The play head is observable. The first audible sound at the ear is not.
            output.play(pcmSamples, speedScale, shouldContinue) {
                val call = events.begin(ModelRole.TEXT_TO_SPEECH, revision)
                call.record(call.nextAttempt(), "playback_head", "AudioTrack", "ok", (System.nanoTime() - start) / 1_000)
            }
        }

    override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
        val pcm = synthesizeClausePcm(clauseVi, speedScale, shouldContinue) ?: return false
        return try { playPreparedPcm(pcm, 1f, shouldContinue) } finally { pcm.fill(0) }
    }

    override suspend fun releaseCaches() = withContext(Dispatchers.IO) {
        if (NativeRuntime.isLoaded) {
            NativeRuntime.unloadPrefix("stt_")
            NativeRuntime.unloadPrefix("piper_")
        }
    }

    override fun stopAudio() {
        if (NativeRuntime.isLoaded) NativeSpeech.requestSpeechAbort()
        mic.finish()
        output.stop()
    }

    override fun armVoiceInput(hapticEnabled: Boolean) {
        hapticsEnabled = hapticEnabled
        mic.arm(hapticEnabled)
        if (isSttReady) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    val desc = store.getDescriptor(ModelRole.SPEECH_TO_TEXT)
                    if (desc.runtimeRootPath.isNotBlank()) {
                        RuntimeEnvironment.configure(context, desc.runtimeRootPath)
                    }
                }
            }
        }
    }
    override fun finishInput() = mic.finish()

    override suspend fun transcribeUtterance(
        maxDurationMs: Long, shouldContinue: () -> Boolean,
    ): SttResult = transcribeUtterance(maxDurationMs, shouldContinue, audioPolicy.hangoverMs) {}

    override suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
        hangoverMs: Int,
        onSpeechCaptured: () -> Unit,
    ): SttResult = withContext(Dispatchers.IO) {
        when {
            !hasMicrophone -> SttResult(SttStatus.MIC_HARDWARE_UNAVAILABLE)
            !isSttReady -> SttResult(SttStatus.OFFLINE_MODEL_MISSING)
            else -> mic.capture(maxDurationMs, shouldContinue, hangoverMs, onSpeechCaptured) { samples ->
                recognize(samples, shouldContinue)
            }
        }
    }

    override suspend fun transcribePcm16k(pcm16k: FloatArray) =
        withContext(Dispatchers.IO) { recognize(pcm16k) { true } }

    private suspend fun recognize(samples: FloatArray, current: () -> Boolean): SttResult = recognition.withLock {
        if (!isSttReady) return@withLock SttResult(SttStatus.OFFLINE_MODEL_MISSING)
        val minSttSamples = audioPolicy.sampleRateHz * audioPolicy.minVoiceSamplesMs / 1000
        if (samples.size < minSttSamples) return@withLock SttResult(SttStatus.EMPTY_SPEECH)
        val desc = store.getDescriptor(ModelRole.SPEECH_TO_TEXT)
        if (!current()) return@withLock SttResult(SttStatus.CANCELLED)
        RuntimeEnvironment.configure(context, desc.runtimeRootPath)
        NativeSpeech.clearSpeechAbort()
        currentCoroutineContext().ensureActive()
        if (!current()) return@withLock SttResult(SttStatus.CANCELLED)
        val call = events.begin(desc.modelId, desc.bundleVersion)
        val text = try {
            executeRecognitionRoutes(
                selector = selector,
                modelId = desc.modelId,
                revision = desc.bundleVersion,
                tier = desc.installedTier,
                artifactRootPath = desc.artifactRootPath,
                samples = samples,
                lib = ::lib,
                unloadPrefix = { if (NativeRuntime.isLoaded) NativeRuntime.unloadPrefix(it) },
                transcribe = NativeSpeech::transcribeMoonshine,
                onTrace = { attempt, route, metrics -> trace(call, attempt, route, metrics) },
                nextAttempt = call::nextAttempt,
            )
        } catch (_: InferenceFailure) {
            return@withLock SttResult(if (current()) SttStatus.ENGINE_UNAVAILABLE else SttStatus.CANCELLED)
        }
        when {
            !current() -> SttResult(SttStatus.CANCELLED)
            text.isBlank() -> SttResult(SttStatus.EMPTY_SPEECH)
            else -> SttResult(SttStatus.SUCCESS, text)
        }
    }

    internal companion object {
        fun failedQnnPrefix(route: SpeechRoute): String? =
            if (route == SpeechRoute.ORT) null else "stt_"

        suspend fun executeRecognitionRoutes(
            selector: RouteSelector,
            modelId: ModelRole,
            revision: String,
            tier: PortabilityTier?,
            artifactRootPath: String,
            samples: FloatArray,
            lib: (String) -> String,
            unloadPrefix: (String) -> Unit,
            transcribe: (String, String, String, String, FloatArray, LongArray) -> String?,
            onTrace: (Int, SpeechRoute, LongArray) -> Unit,
            nextAttempt: () -> Int,
        ): String = selector.execute(
            model = modelId,
            revision = revision,
            candidates = SpeechRoute.resolve(tier),
            key = { it.name },
            onCandidateFailed = { route -> failedQnnPrefix(route)?.let(unloadPrefix) },
        ) { route ->
            val attempt = nextAttempt()
            val metrics = LongArray(7)
            val raw = transcribe(
                artifactRootPath, lib(route.main), lib(route.frontend),
                if (route == SpeechRoute.ORT) "" else lib(NativeLibraries.QNN_SYSTEM), samples, metrics,
            )
            onTrace(attempt, route, metrics)
            raw?.trim()
        }

        private fun trace(call: StageLedger.Call, attempt: Int, route: SpeechRoute, metrics: LongArray) {
        if (metrics[0] == 0L && metrics[1] == 0L && metrics[2] == 0L) {
            call.record(attempt, "initialization", route.main, "unconfirmed", 0L)
            return
        }
        val stages = listOf("frontend", "encoder", if (metrics[6] == 1L) "decoder_kv" else "decoder")
        for ((i, stage) in stages.withIndex()) {
            val status = when (metrics[i]) {
                3L -> "ok"
                2L -> "loaded"
                1L -> "failed_or_cancelled"
                else -> continue
            }
            call.record(attempt, stage, if (i == 0) route.frontend else route.main, status, metrics[3 + i])
        }
        }
    }
}

/** A DLC attempt uses QNN CPU for the frontend. A context binary requires HTP, including its frontend. */
internal enum class SpeechRoute(val main: String, val frontend: String = main) {
    HTP(NativeLibraries.QNN_HTP),
    MIXED_DLC(NativeLibraries.QNN_GPU, NativeLibraries.QNN_CPU),
    CPU_DLC(NativeLibraries.QNN_CPU),
    ORT(NativeLibraries.ONNX_RUNTIME);

    companion object {
        fun resolve(tier: PortabilityTier?) = when (tier) {
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN -> listOf(HTP, ORT)
            PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE -> listOf(MIXED_DLC, CPU_DLC, ORT)
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT -> listOf(ORT)
            null -> emptyList()
        }
    }
}
