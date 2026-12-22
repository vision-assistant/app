package com.visionassistant.infrastructure.android.health

import android.content.Context
import android.os.Build
import com.visionassistant.application.port.delivery.BatchModelSmoke
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.infrastructure.android.audio.AndroidHapticFeedback
import com.visionassistant.infrastructure.android.audio.OfflineSpeechEngine
import com.visionassistant.infrastructure.android.catalog.AssetCatalogLoader
import com.visionassistant.infrastructure.android.delivery.ota.LocalModelStore
import com.visionassistant.infrastructure.android.inference.MemoryThermalGuard
import com.visionassistant.infrastructure.android.inference.NativeSpecialistEngine
import com.visionassistant.infrastructure.android.inference.NativeVlmEngine
import com.visionassistant.infrastructure.android.inference.StageLedger
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs only behind the startup gate. Its stage history is private and never feeds device measurements. */
internal class SilentSmoke(
    private val app: Context,
    private val store: LocalModelStore,
    private val catalog: AssetCatalogLoader,
    private val guard: MemoryThermalGuard,
) : BatchModelSmoke {
    override suspend fun checkAll(retryInterrupted: Boolean, onModelResult: (ModelRole, SmokeResult) -> Unit) = coroutineScope {
        val revision = store.healthRevision()
        val resultMutex = Mutex()
        val accepted = mutableSetOf<ModelRole>()
        suspend fun reportResult(model: ModelRole, outcome: SmokeResult) {
            resultMutex.withLock {
                if (outcome == SmokeResult.PASS) accepted.add(model)
                onModelResult(model, outcome)
            }
        }
        val speechBranch = async(Dispatchers.IO) {
            for (model in listOf(ModelRole.TEXT_TO_SPEECH, ModelRole.SPEECH_TO_TEXT)) {
                val outcome = try {
                    check(model, retryInterrupted)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    SmokeResult.INVALID
                }
                reportResult(model, outcome)
            }
        }
        val specialistBranch = async(Dispatchers.IO) {
            for (model in listOf(ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN, ModelRole.BANKNOTE_FUSION)) {
                val outcome = try {
                    check(model, retryInterrupted)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    SmokeResult.INVALID
                }
                reportResult(model, outcome)
            }
        }
        awaitAll(speechBranch, specialistBranch)
        val vlmOutcome = try {
            check(ModelRole.VISION_LANGUAGE, retryInterrupted)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SmokeResult.INVALID
        }
        reportResult(ModelRole.VISION_LANGUAGE, vlmOutcome)
        if (accepted == ModelRole.entries.toSet()) withContext(Dispatchers.IO) {
            store.retireAfterSmoke(revision)
        }
    }
    private val inputs by lazy { HealthInputs(app.assets) }
    private val journal by lazy { SmokeJournal(File(app.noBackupFilesDir, "startup-health")) }
    @Suppress("DEPRECATION")
    private val host by lazy {
        val installed = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        listOf("health-1", installed, Build.FINGERPRINT, inputs.revision).joinToString("|")
    }

    override suspend fun check(id: ModelRole, retryInterrupted: Boolean): SmokeResult = withContext(Dispatchers.IO) {
        val descriptor = store.getDescriptor(id)
        if (descriptor.installedTier == null || descriptor.bundleVersion.isBlank()) return@withContext SmokeResult.INVALID
        val install = listOf(host, store.healthRevision(), descriptor.bundleVersion).joinToString("|")
        journal.verify(id, install, retryInterrupted) {
            if (guard.isThermalSevere) return@verify SmokeResult.RESOURCES
            try {
                val events = StageLedger()
                val valid = when (id) {
                    ModelRole.VISION_LANGUAGE -> vision(descriptor, events)
                    ModelRole.SPEECH_TO_TEXT, ModelRole.TEXT_TO_SPEECH -> speech(id, events)
                    ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN, ModelRole.BANKNOTE_FUSION -> detect(descriptor, events)
                }
                if (valid && SmokeChecks.stages(id, descriptor.bundleVersion, events.snapshot())) SmokeResult.PASS
                else SmokeResult.INVALID
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: InferenceFailure) {
                if (e.reason == TaskFailureReason.RESOURCE_LIMIT) SmokeResult.RESOURCES else SmokeResult.INVALID
            } catch (_: LinkageError) {
                SmokeResult.INVALID
            } catch (_: Exception) {
                SmokeResult.INVALID
            }
        }
    }

    private suspend fun speech(id: ModelRole, events: StageLedger): Boolean {
        return AndroidHapticFeedback().use { haptics ->
            val engine = OfflineSpeechEngine(app, store, haptics, events)
            try {
                if (id == ModelRole.SPEECH_TO_TEXT) {
                    val samples = inputs.audio()
                    try { SmokeChecks.recognition(engine.transcribePcm16k(samples)) } finally { samples.fill(0f) }
                } else {
                    val context = currentCoroutineContext()
                    val samples = engine.synthesizeClausePcm("Xin chào bạn.") { context.isActive } ?: return@use false
                    try { SmokeChecks.speech(samples) } finally { samples.fill(0) }
                }
            } finally {
                withContext(NonCancellable) { engine.releaseCaches() }
            }
        }
    }

    private suspend fun detect(desc: ModelDescriptor, events: StageLedger): Boolean {
        val engine = NativeSpecialistEngine(app, guard, events)
        val model = desc.modelId
        val frame = inputs.photo(notes = model == ModelRole.BANKNOTE_FUSION)
        return try {
            if (!engine.load(desc)) return false
            when (model) {
                ModelRole.BANKNOTE_FUSION -> SmokeChecks.banknotes(
                    checkNotNull(desc.banknoteHead), engine.detectAndClassifyNotes(frame, desc),
                )
                ModelRole.TRAFFIC_SIGN -> {
                    val labels = catalog.loadTrafficSigns().sortedBy { it.classId }.map { it.enKey }
                    val value = engine.detectSignsWithGate(frame, desc, labels)
                    // The desk is a negative for traffic signs. A failed native run cannot return this packet.
                    value.placardEdgePassed && value.boxes.all { it.boxNorm.area > 0f }
                }
                ModelRole.OBJECT_DETECTOR -> {
                    val labels = catalog.loadObjectLexicon(desc.perClassThresholds.size).sortedBy { it.classId }.map { it.enLabel }
                    val boxes = engine.detectObjects(frame, desc, labels)
                    boxes.isNotEmpty() && boxes.all { it.boxNorm.area > 0f }
                }
                else -> false
            }
        } finally {
            frame.closeZeroFill()
            engine.unload(model)
        }
    }

    private suspend fun vision(desc: ModelDescriptor, events: StageLedger): Boolean {
        val engine = NativeVlmEngine(app, guard, events)
        val frame = inputs.photo()
        return try {
            if (!engine.load(desc)) return false
            val answer = buildString {
                engine.generateStream(
                    frame,
                    "Trả lời đúng một từ: Có hoặc Không.",
                    "Trên bàn có máy tính không?",
                    resetKvCache = true,
                    maxTokensOverride = 32,
                ).collect(::append)
            }
            !engine.lastGenerationTruncated && SmokeChecks.text(answer)
        } finally {
            frame.closeZeroFill()
            withContext(NonCancellable) { engine.unload() }
        }
    }
}
