package com.visionassistant.infrastructure.android.inference

import android.content.Context
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.sign.SignOodPolicy
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.infrastructure.android.imaging.FramePixels
import com.visionassistant.infrastructure.nativeapi.NativePixels
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import com.visionassistant.infrastructure.nativeapi.NativeVision
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class NativeSpecialistEngine(
    private val context: Context,
    memoryMonitor: MemoryThermalGuard,
    private val events: StageLedger,
) : BaseVisionModel(memoryMonitor), SpecialistVisionEngine {
    internal data class ExecutionCandidate(
        val primaryFile: File,
        val secondaryFile: File?,
        val tier: PortabilityTier,
        val backendPath: String,
        val systemPath: String,
        val jniKey: String,
    )

    internal data class Plan(val revision: String, val candidates: List<ExecutionCandidate>)
    private val prepared = ConcurrentHashMap<ModelRole, Plan>()
    private val router = RouteSelector()
    private val nativeLibDir by lazy { File(context.applicationInfo.nativeLibraryDir) }

    override val isLoaded get() = prepared.isNotEmpty()

    override suspend fun load(descriptor: ModelDescriptor): Boolean = withContext(Dispatchers.IO) {
        val id = descriptor.modelId
        if (!NativeRuntime.isLoaded || descriptor.artifactRootPath.isBlank() || descriptor.bundleVersion.isBlank()) {
            return@withContext false
        }
        val old = prepared[id]
        if (old?.revision == descriptor.bundleVersion) return@withContext true
        if (old != null) unload(id)
        if (!ensureRamBudget(descriptor.peakRamBudgetMb)) throw InferenceFailure(TaskFailureReason.RESOURCE_LIMIT)
        val root = File(descriptor.artifactRootPath)
        val routes = if (id == ModelRole.BANKNOTE_FUSION) {
            id.allWireIds.asSequence()
                .map { subdir -> resolvePairArtifactCandidates(root, subdir, "detector", "classifier", nativeLibDir) }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        } else {
            id.allWireIds.asSequence()
                .map { subdir -> resolveSingleArtifactCandidates(root, subdir, "detector", nativeLibDir) }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        }
        if (routes.isEmpty()) return@withContext false
        RuntimeEnvironment.configure(context, descriptor.runtimeRootPath)
        prepared[id] = Plan(descriptor.bundleVersion, routes)
        true
    }

    private suspend fun <T : Any> run(
        frame: FrameBuffer,
        desc: ModelDescriptor,
        onCandidateFailed: (ExecutionCandidate) -> Unit,
        attempt: (ExecutionCandidate) -> T?,
    ): T {
        if (!frame.isUsable) throw InferenceFailure(TaskFailureReason.CAMERA_UNAVAILABLE)
        val plan = prepared[desc.modelId]?.takeIf { it.revision == desc.bundleVersion }
            ?: throw InferenceFailure(TaskFailureReason.ENGINE_UNAVAILABLE)
        syncThermalProfile()
        return router.execute(desc.modelId, plan.revision, plan.candidates, { it.jniKey }, onCandidateFailed, attempt)
    }

    override suspend fun detectSigns(frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>) =
        detectSignsWithGate(frame, descriptor, labels).boxes

    override suspend fun detectSignsWithGate(
        frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>,
    ) = detect(frame, descriptor, labels, signs = true)

    override suspend fun detectObjects(
        frame: FrameBuffer, descriptor: ModelDescriptor, labels: List<String>,
    ): List<DetectionBox> = detect(frame, descriptor, labels, signs = false).boxes

    private suspend fun detect(
        frame: FrameBuffer,
        desc: ModelDescriptor,
        labels: List<String>,
        signs: Boolean,
    ): SignDetectionResult = withContext(Dispatchers.Default) {
        val expected = expectedDetectorClasses(signs, labels)
        val hasPerClass = desc.perClassThresholds.isNotEmpty()
        if (labels.size != expected || (!signs && desc.perClassThresholds.size != expected) ||
            (signs && hasPerClass && desc.perClassThresholds.size != expected)
        ) {
            throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
        }
        val signPolicy = if (signs) SignOodPolicy.fromDescriptor(desc) else null
        val thresholds = if (hasPerClass) desc.perClassThresholds.toFloatArray() else null
        val call = events.begin(desc.modelId, desc.bundleVersion)
        return@withContext executeDetectorAttemptLoop(
            runRoute = { onFailed, block -> run(frame, desc, onFailed, block) },
            expectedClasses = expected,
            labels = labels,
            signs = signs,
            signPolicy = signPolicy,
            thresholds = thresholds,
            desc = desc,
            frame = frame,
            call = call,
            unloadPrefix = { if (NativeRuntime.isLoaded) NativeRuntime.unloadPrefix(it) },
            runSignsWithGate = NativeVision::detectSignsWithGate,
            runYoloDetector = NativeVision::runYoloDetector,
        )
    }

    override suspend fun detectAndClassifyNotes(
        frame: FrameBuffer, descriptor: ModelDescriptor,
    ): List<NoteCandidate> = withContext(Dispatchers.Default) {
        val head = descriptor.banknoteHead ?: throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
        val enhanced = if (descriptor.keepOriginalCurrencyRgb) null else FramePixels.enhanceRgbForTask(
            frame.rgbBytes, frame.widthPx, frame.heightPx, NativePixels.ENHANCE_CURRENCY_COLOR,
        )
        try {
            val call = events.begin(descriptor.modelId, descriptor.bundleVersion)
            executeFusionAttemptLoop(
                runRoute = { onFailed, block -> run(frame, descriptor, onFailed, block) },
                head = head,
                descriptor = descriptor,
                rgbBytes = enhanced ?: frame.rgbBytes,
                widthPx = frame.widthPx,
                heightPx = frame.heightPx,
                call = call,
                unloadPrefix = { if (NativeRuntime.isLoaded) NativeRuntime.unloadPrefix(it) },
                runVndFusion = NativeVision::runVndFusion,
            )
        } finally {
            enhanced?.fill(0)
        }
    }

    override fun unload(modelId: ModelRole) {
        unloadPrepared(prepared, router, modelId, NativeRuntime.isLoaded, NativeRuntime::unloadPrefix)
    }

    override fun unloadAll() { prepared.keys.toList().forEach { id -> unload(id) } }
    override suspend fun unload(): Unit = withContext(Dispatchers.IO) { unloadAll() }

    companion object {
        internal fun unloadPrefixesFor(modelId: ModelRole, candidateJniKeys: List<String> = emptyList()): List<String> =
            if (modelId == ModelRole.BANKNOTE_FUSION) {
                listOf("vnd_")
            } else {
                (modelId.allWireIds.map { "${it}_" } + candidateJniKeys).distinct()
            }

        internal fun unloadPrepared(
            prepared: ConcurrentHashMap<ModelRole, Plan>,
            router: RouteSelector,
            modelId: ModelRole,
            nativeLoaded: Boolean,
            unloadPrefix: (String) -> Unit,
        ) {
            val old = prepared.remove(modelId) ?: return
            router.forget(modelId)
            if (nativeLoaded) {
                unloadPrefixesFor(modelId, old.candidates.map { it.jniKey }).forEach(unloadPrefix)
            }
        }

        internal fun expectedDetectorClasses(signs: Boolean, labels: List<String>): Int =
            if (signs) 82 else if (labels.isNotEmpty()) labels.size else 80

        internal fun failedQnnPrefix(modelId: ModelRole, candidate: ExecutionCandidate): String? {
            if (candidate.tier == PortabilityTier.TIER_3_PORTABLE_ORT_LITERT) return null
            return if (modelId == ModelRole.BANKNOTE_FUSION) "vnd_" else candidate.jniKey
        }

        internal suspend fun executeDetectorAttemptLoop(
            runRoute: suspend ((ExecutionCandidate) -> Unit, (ExecutionCandidate) -> SignDetectionResult?) -> SignDetectionResult,
            expectedClasses: Int,
            labels: List<String>,
            signs: Boolean,
            signPolicy: SignOodPolicy?,
            thresholds: FloatArray?,
            desc: ModelDescriptor,
            frame: FrameBuffer,
            call: StageLedger.Call,
            unloadPrefix: (String) -> Unit,
            runSignsWithGate: (
                String, String, String, String, ByteArray, Int, Int, Int, Int,
                Float, Float, Int, Float, FloatArray?, Float, Float, Float, Float, Float, Float,
            ) -> FloatArray?,
            runYoloDetector: (
                String, String, String, String, ByteArray, Int, Int, Int, Int,
                Float, Float, Int, FloatArray?,
            ) -> FloatArray?,
        ): SignDetectionResult = runRoute(
            { candidate -> failedQnnPrefix(desc.modelId, candidate)?.let(unloadPrefix) },
        ) { candidate ->
            val attempt = call.nextAttempt()
            val start = System.nanoTime()
            var status = "failed"
            try {
                val data = if (signs) {
                    val policy = requireNotNull(signPolicy)
                    runSignsWithGate(
                        candidate.jniKey, candidate.primaryFile.absolutePath, candidate.backendPath, candidate.systemPath,
                        frame.rgbBytes, frame.widthPx, frame.heightPx, desc.inputWidthPx, expectedClasses,
                        desc.minConfidenceScore, policy.nmsIouThreshold, desc.maxDetections, policy.marginThreshold,
                        thresholds, policy.gateMinScore, policy.maxClassEntropy, policy.oodMaxLogitThreshold,
                        policy.candidateMinScore, policy.candidateMaxOverlapIou, policy.candidateMaxUnionArea,
                    )
                } else {
                    runYoloDetector(
                        candidate.jniKey, candidate.primaryFile.absolutePath, candidate.backendPath, candidate.systemPath,
                        frame.rgbBytes, frame.widthPx, frame.heightPx, desc.inputWidthPx, expectedClasses,
                        desc.minConfidenceScore, desc.classAwareNmsIou, desc.maxDetections, thresholds,
                    )
                } ?: return@runRoute null
                status = "ok"
                if (signs) {
                    VisionPackets.signGatePacket(data, labels)
                } else {
                    SignDetectionResult(VisionPackets.boxes(data, labels, flags = false))
                }
            } catch (e: InferenceFailure) {
                if (e.reason == TaskFailureReason.INCOMPATIBLE_OUTPUT) status = "invalid"
                throw e
            } finally {
                call.record(attempt, "detector", File(candidate.backendPath).name, status, (System.nanoTime() - start) / 1_000)
            }
        }

        internal suspend fun executeFusionAttemptLoop(
            runRoute: suspend ((ExecutionCandidate) -> Unit, (ExecutionCandidate) -> List<NoteCandidate>?) -> List<NoteCandidate>,
            head: com.visionassistant.domain.currency.labels.BanknoteHead,
            descriptor: ModelDescriptor,
            rgbBytes: ByteArray,
            widthPx: Int,
            heightPx: Int,
            call: StageLedger.Call,
            unloadPrefix: (String) -> Unit,
            runVndFusion: (
                String, String, String, String, ByteArray, Int, Int,
                Float, Float, Float, Int, Int, LongArray,
            ) -> FloatArray?,
        ): List<NoteCandidate> = runRoute(
            { candidate -> failedQnnPrefix(ModelRole.BANKNOTE_FUSION, candidate)?.let(unloadPrefix) },
        ) { candidate ->
            val attempt = call.nextAttempt()
            val route = File(candidate.backendPath).name
            val stats = LongArray(6)
            val result = runVndFusion(
                candidate.primaryFile.absolutePath, requireNotNull(candidate.secondaryFile).absolutePath,
                candidate.backendPath, candidate.systemPath, rgbBytes, widthPx, heightPx,
                descriptor.minConfidenceScore, descriptor.classAgnosticNmsIou, descriptor.containmentIouMax,
                descriptor.maxDetections, head.outputs, stats,
            )
            val classifier = stats[1] == 1L
            var invalid = stats[2] == 1L
            try {
                if (invalid) throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
                if (result == null) return@runRoute null
                VisionPackets.notes(head, result).also {
                    if (it.size.toLong() != stats[3]) throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
                }
            } catch (e: InferenceFailure) {
                invalid = e.reason == TaskFailureReason.INCOMPATIBLE_OUTPUT
                throw e
            } finally {
                val detectorStatus = when {
                    invalid && !classifier -> "invalid"
                    stats[0] == 1L -> "ok"
                    else -> "failed"
                }
                call.record(attempt, "detector", route, detectorStatus, stats[4])
                if (classifier) {
                    val status = when {
                        invalid -> "invalid"
                        result == null -> "failed"
                        else -> "ok"
                    }
                    call.record(attempt, "classifier", route, status, stats[5])
                }
            }
        }

        internal fun resolveSingleArtifactCandidates(
            bundleRoot: File, modelSubdir: String, role: String, libDir: File,
        ) = resolve(bundleRoot, modelSubdir, role, null, libDir)

        internal fun resolvePairArtifactCandidates(
            bundleRoot: File, modelSubdir: String, primaryRole: String, secondaryRole: String, libDir: File,
        ) = resolve(bundleRoot, modelSubdir, primaryRole, secondaryRole, libDir)

        private fun resolve(
            bundleRoot: File, modelSubdir: String, primary: String, secondary: String?, libDir: File,
        ): List<ExecutionCandidate> = buildList {
            val root = File(bundleRoot, modelSubdir)
            fun lib(name: String) = File(libDir, name).takeIf { it.isFile }?.absolutePath ?: name
            fun addRoute(tier: PortabilityTier, ext: String, alt: String, name: String, key: String) {
                fun artifact(role: String) = listOf(File(root, "$role.$ext"), File(root, "$alt/$role.$ext"))
                    .firstOrNull { it.isFile && it.length() > 0 }
                val first = artifact(primary) ?: return
                val second = if (secondary != null) artifact(secondary) ?: return else null
                add(ExecutionCandidate(first, second, tier, lib(name),
                    if (ext == "onnx") "" else lib(NativeLibraries.QNN_SYSTEM), "${modelSubdir}_$key"))
            }
            addRoute(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, "bin", "htp", NativeLibraries.QNN_HTP, "htp")
            addRoute(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, "dlc", "qnn-dlc", NativeLibraries.QNN_GPU, "dlc_gpu")
            addRoute(PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE, "dlc", "qnn-dlc", NativeLibraries.QNN_CPU, "dlc_cpu")
            addRoute(PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, "onnx", "ort-onnx", NativeLibraries.ONNX_RUNTIME, "onnx")
        }
    }
}
