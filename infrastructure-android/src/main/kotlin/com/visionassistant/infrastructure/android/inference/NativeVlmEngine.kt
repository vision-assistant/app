package com.visionassistant.infrastructure.android.inference

import android.content.Context
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.VlmEnhanceMode
import com.visionassistant.infrastructure.android.imaging.FramePixels
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import com.visionassistant.infrastructure.nativeapi.NativeVision
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class NativeVlmEngine(
    private val context: Context,
    memoryMonitor: MemoryThermalGuard,
    private val events: StageLedger,
) : BaseVisionModel(memoryMonitor), VlmEngine {
    private val engine = Mutex()
    private val generation = AtomicLong()
    @Volatile private var active: ModelDescriptor? = null
    @Volatile private var activeGenConfig: VlmGenerationConfig = VlmGenerationConfig()
    @Volatile private var validFor = NO_GENERATION
    @Volatile private var truncated = false

    override val isLoaded get() = active != null
    override val isKvCacheClean get() = active != null && validFor == generation.get()
    override val lastGenerationTruncated get() = truncated

    override suspend fun load(descriptor: ModelDescriptor): Boolean = load(
        descriptor = descriptor,
        generationConfig = VlmGenerationConfig.forDescriptor(descriptor),
    )

    override suspend fun load(
        descriptor: ModelDescriptor,
        generationConfig: VlmGenerationConfig,
    ): Boolean = withContext(Dispatchers.IO) {
        val effective = descriptor.copy(
            imageMaxTokens = generationConfig.imageMaxTokens,
            contextWindowTokens = generationConfig.contextWindowTokens,
        )
        engine.withLock {
            if (active == effective) {
                activeGenConfig = generationConfig
                return@withLock true
            }
            releaseLocked()
            if (!NativeRuntime.isLoaded || effective.modelId != ModelRole.VISION_LANGUAGE ||
                effective.bundleVersion.isBlank() || effective.artifactRootPath.isBlank() ||
                !File(effective.artifactRootPath).isDirectory
            ) return@withLock false
            val bundleDir = File(effective.artifactRootPath)
            val portable = resolvePortableBackend(effective.installedTier, bundleDir) ?: return@withLock false
            val requiredRamMb = if (portable) {
                minOf(effective.peakRamBudgetMb, memoryMonitor.policy.portableVlmPeakRamBudgetMb)
            } else {
                effective.peakRamBudgetMb
            }
            if (!ensureRamBudget(requiredRamMb)) throw InferenceFailure(TaskFailureReason.RESOURCE_LIMIT)
            RuntimeEnvironment.configure(context, effective.runtimeRootPath)
            syncThermalProfile()
            val temporary = File(context.cacheDir, AssetPaths.EPHEMERAL_DIR).apply { mkdirs() }
            val start = System.nanoTime()
            val call = events.begin(effective.modelId, effective.bundleVersion)
            val ok = NativeVision.vlmLoad(
                bundleDir = effective.artifactRootPath,
                pluginId = if (portable) PLUGIN_LLAMACPP_MTMD else PLUGIN_QAIRT,
                deviceId = if (portable) DEVICE_CPU else DEVICE_NPU,
                nCtx = effective.contextWindowTokens,
                imageMaxTokens = effective.imageMaxTokens,
                ephemeralDir = temporary.absolutePath,
            )
            call.record(call.nextAttempt(), "load", effective.runtimePlugin, if (ok) "ok" else "failed",
                (System.nanoTime() - start) / 1_000)
            if (ok) {
                active = effective
                activeGenConfig = generationConfig
            }
            ok
        }
    }

    private fun releaseLocked() {
        markKvCacheDirty()
        truncated = false
        if (active != null) {
            active = null
            NativeVision.vlmUnload()
        }
    }

    override suspend fun unload() = withContext(Dispatchers.IO) { engine.withLock { releaseLocked() } }

    override fun generateStream(
        frame: FrameBuffer,
        systemPromptVi: String,
        userPromptVi: String,
        resetKvCache: Boolean,
        maxTokensOverride: Int?,
        enhanceMode: Int,
    ): Flow<String> {
        require(enhanceMode == VlmEnhanceMode.ENHANCE_NONE) { "Qwen requires unenhanced RGB" }
        return generate(frame, systemPromptVi, userPromptVi, resetKvCache, maxTokensOverride)
    }

    override fun continueMultiTurn(followUpQuestionVi: String, maxTokensOverride: Int?): Flow<String> =
        generate(null, "", followUpQuestionVi.trim(), false, maxTokensOverride)

    private fun generate(
        frame: FrameBuffer?, system: String, user: String, reset: Boolean, maxTokens: Int?,
    ): Flow<String> = channelFlow {
        val ticket = generation.get()
        engine.withLock {
            val desc = active ?: throw InferenceFailure(TaskFailureReason.VLM_UNAVAILABLE)
            if (ticket != generation.get() || (!reset && !isKvCacheClean)) {
                throw InferenceFailure(TaskFailureReason.EXECUTION_CANCELLED)
            }
            if (frame != null && !frame.isUsable) throw InferenceFailure(TaskFailureReason.CAMERA_UNAVAILABLE)
            val call = events.begin(desc.modelId, desc.bundleVersion)
            val start = System.nanoTime()
            truncated = false
            validFor = NO_GENERATION
            val stage = if (frame == null) "continuation" else "image+decode"
            val pixels = frame?.let(FramePixels::prepareVlmRgb512)
            var status = "failed"
            val streamedRaw = StringBuilder()
            try {
                if (pixels != null && pixels.size != FRAME_BYTES) throw InferenceFailure(TaskFailureReason.CAMERA_UNAVAILABLE)
                NativeVision.clearVlmAbort()
                currentCoroutineContext().ensureActive()
                if (ticket != generation.get()) throw InferenceFailure(TaskFailureReason.EXECUTION_CANCELLED)
                val callback = NativeVision.TokenReceiver { chunkUtf8 ->
                    if (!isActive || ticket != generation.get()) return@TokenReceiver false
                    if (chunkUtf8.isNotEmpty()) {
                        streamedRaw.append(chunkUtf8)
                        trySend(chunkUtf8).isSuccess
                    } else {
                        true
                    }
                }
                val genCfg = activeGenConfig
                syncThermalProfile()
                val text = NativeVision.vlmGenerateWithConfig(
                    pixels,
                    pixels != null,
                    system,
                    user,
                    maxTokens ?: desc.maxNewTokens,
                    reset,
                    genCfg.temperature,
                    genCfg.topP,
                    genCfg.topK,
                    genCfg.repetitionPenalty,
                    genCfg.seed,
                    callback,
                )
                currentCoroutineContext().ensureActive()
                if (ticket != generation.get()) throw InferenceFailure(TaskFailureReason.EXECUTION_CANCELLED)
                if (text == null) {
                    releaseLocked()
                    throw InferenceFailure(TaskFailureReason.VLM_UNAVAILABLE)
                }
                truncated = NativeVision.vlmWasLastTruncated()
                status = when {
                    truncated -> "truncated"
                    text.isBlank() -> "empty"
                    else -> "ok"
                }
                if (status == "ok") validFor = ticket
                if (streamedRaw.isEmpty() && text.isNotEmpty() && isActive && ticket == generation.get()) {
                    trySend(text)
                }
            } finally {
                pixels?.fill(0)
                call.record(call.nextAttempt(), stage, desc.runtimePlugin, status, (System.nanoTime() - start) / 1_000)
            }
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    override fun abortGeneration() {
        markKvCacheDirty()
        if (NativeRuntime.isLoaded) NativeVision.requestVlmAbort()
    }

    override fun markKvCacheDirty() {
        generation.incrementAndGet()
        validFor = NO_GENERATION
    }

    private companion object {
        const val NO_GENERATION = -1L
        const val FRAME_BYTES = 512 * 512 * 3
        const val PLUGIN_LLAMACPP_MTMD = "llamacpp_mtmd"
        const val PLUGIN_QAIRT = "qairt"
        const val DEVICE_CPU = "CPU"
        const val DEVICE_NPU = "NPU"
        const val GENIE_CONFIG_FILE = "genie_config.json"
        const val GGUF_SUBDIR = "gguf-q4km"
        const val GGUF_EXTENSION = "gguf"
        const val MMPROJ_TOKEN = "mmproj"

        fun resolvePortableBackend(tier: PortabilityTier?, bundleDir: File): Boolean? = when (tier) {
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN -> false
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT -> true
            PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE -> {
                val hasGgufPair = listOf(bundleDir, File(bundleDir, GGUF_SUBDIR)).any { dir ->
                    val ggufFiles = dir.listFiles()
                        ?.filter { it.isFile && it.length() > 0L && it.extension.equals(GGUF_EXTENSION, ignoreCase = true) }
                        .orEmpty()
                    ggufFiles.any { it.name.contains(MMPROJ_TOKEN, ignoreCase = true) } &&
                        ggufFiles.any { !it.name.contains(MMPROJ_TOKEN, ignoreCase = true) }
                }
                when {
                    hasGgufPair -> true
                    File(bundleDir, GENIE_CONFIG_FILE).let { it.isFile && it.length() > 0L } -> false
                    else -> null
                }
            }
            null -> null
        }
    }
}
