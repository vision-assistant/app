package com.visionassistant.data.nativebridge

import android.os.Build
import java.nio.ByteBuffer

internal object NativeJniBridge {
    fun interface TokenStreamCallback {
        fun onTokenChunk(chunkUtf8: String): Boolean
    }

    private fun supportsNativeRuntime(): Boolean =
        runCatching { Build.SUPPORTED_ABIS?.any { it == "arm64-v8a" } == true }.getOrDefault(false)

    val isNativeLoaded: Boolean = if (!supportsNativeRuntime()) {
        false
    } else {
        try {
            System.loadLibrary("va_native")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun nativeConfigureEnvironment(skelDir: String, nativeLibDir: String): Boolean
    external fun nativeSetThermalLevel(level: Int)
    external fun nativeUnloadPrefix(prefix: String)
    external fun nativeProbeGraphBridge(nativeLibDir: String): Boolean
    external fun nativeProbeLibrary(soName: String): Boolean
    external fun nativeProbeQnnHtpReady(htpBackendPath: String, cdsprpcPath: String): Boolean
    external fun nativeReadMemoryStatsMb(): IntArray?

    external fun nativeConvertYuv420AndEvaluateIqaWithPolicy(
        yBuf: ByteBuffer,
        yRowStride: Int,
        uBuf: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        vBuf: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int,
        darkLumaThreshold: Float,
        glareLumaThreshold: Int,
        sharpnessPercentile: Float,
        tileGlareFractionThreshold: Float,
        flatDarkOcclusionSharpMax: Float,
        flatDarkOcclusionLumaMax: Float,
        fingerOcclusionSharpMax: Float,
        fingerOcclusionLumaMax: Float,
        fingerOcclusionRedOverGreenMin: Float,
        fingerOcclusionRedOverBlueMin: Float,
        lapStepDivisor: Int,
        outIqa6: FloatArray,
    ): ByteArray?

    external fun nativePrepareVlmRgb512(
        rgbBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        mode: Int,
    ): ByteArray?

    external fun nativeResizeRgbBilinear(
        rgbBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): ByteArray?

    const val ENHANCE_NONE = 0
    const val ENHANCE_CURRENCY_COLOR = 1
    const val ENHANCE_OCR_CONTRAST = 2
    const val ENHANCE_LOW_LIGHT_MILD = 3

    external fun nativeEvaluateIqaWithPolicy(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        darkLumaThreshold: Float,
        glareLumaThreshold: Int,
        sharpnessPercentile: Float,
        tileGlareFractionThreshold: Float,
        flatDarkOcclusionSharpMax: Float,
        flatDarkOcclusionLumaMax: Float,
        fingerOcclusionSharpMax: Float,
        fingerOcclusionLumaMax: Float,
        fingerOcclusionRedOverGreenMin: Float,
        fingerOcclusionRedOverBlueMin: Float,
        lapStepDivisor: Int,
        roiX0: Int,
        roiY0: Int,
        roiX1: Int,
        roiY1: Int,
    ): FloatArray?

    external fun nativeEnhanceRgbForTask(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        mode: Int,
    ): ByteArray?

    external fun nativeVlmLoad(
        bundleDir: String,
        pluginId: String,
        deviceId: String,
        nCtx: Int,
        imageMaxTokens: Int,
        ephemeralDir: String,
    ): Boolean

    external fun nativeVlmUnload()

    external fun nativeVlmGenerateWithConfig(
        rgb512: ByteArray?,
        hasImage: Boolean,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        resetKv: Boolean,
        temperature: Float,
        topP: Float,
        topK: Int,
        repetitionPenalty: Float,
        seed: Int,
        callback: TokenStreamCallback?,
    ): String?

    external fun nativeVlmWasLastTruncated(): Boolean

    external fun nativeRunYoloDetector(
        key: String,
        modelPath: String,
        backendPath: String,
        systemPath: String,
        rgbBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        imgsz: Int,
        numClasses: Int,
        confThresh: Float,
        iouThresh: Float,
        maxDet: Int,
        perClassThresholds: FloatArray?,
    ): FloatArray?

    external fun nativeDetectSignsWithGate(
        key: String,
        modelPath: String,
        backendPath: String,
        systemPath: String,
        rgbBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        imgsz: Int,
        numClasses: Int,
        confThresh: Float,
        iouThresh: Float,
        maxDet: Int,
        marginThreshold: Float,
        perClassThresholds: FloatArray?,
        gateMinScore: Float,
        maxClassEntropy: Float,
        oodMaxLogitThreshold: Float,
        candidateMinScore: Float,
        candidateMaxOverlapIou: Float,
        candidateMaxUnionArea: Float,
    ): FloatArray?

    external fun nativeRunVndFusion(
        detPath: String,
        clsPath: String,
        backendPath: String,
        systemPath: String,
        rgbBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        confThresh: Float,
        nmsIou: Float,
        containment: Float,
        maxNotes: Int,
        expectedClasses: Int,
        stageInfo: LongArray,
    ): FloatArray?

    external fun nativeTranscribeMoonshine(
        bundleDir: String,
        gpuBackendPath: String,
        cpuBackendPath: String,
        systemPath: String,
        pcm16k: FloatArray,
        stages: LongArray,
    ): String?

    external fun nativeSynthesizePiperClause(
        bundleDir: String,
        espeakSoPath: String,
        espeakDataDir: String,
        gpuBackendPath: String,
        cpuBackendPath: String,
        systemPath: String,
        clauseVi: String,
        lengthScale: Float,
    ): ShortArray?

    external fun nativeRequestVlmAbort()
    external fun nativeClearVlmAbort()
    external fun nativeRequestSpeechAbort()
    external fun nativeClearSpeechAbort()
}
