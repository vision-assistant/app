package com.visionassistant.infrastructure.nativeapi

import com.visionassistant.data.nativebridge.NativeJniBridge

object NativeVision {
    fun interface TokenReceiver {
        fun onTokenChunk(chunkUtf8: String): Boolean
    }

    private class TokenCallback(private val receiver: TokenReceiver) : NativeJniBridge.TokenStreamCallback {
        override fun onTokenChunk(chunkUtf8: String): Boolean = receiver.onTokenChunk(chunkUtf8)
    }

    fun vlmLoad(
        bundleDir: String,
        pluginId: String,
        deviceId: String,
        nCtx: Int,
        imageMaxTokens: Int,
        ephemeralDir: String,
    ): Boolean =
        NativeJniBridge.nativeVlmLoad(
            bundleDir, pluginId, deviceId, nCtx, imageMaxTokens, ephemeralDir,
        )

    fun vlmUnload() =
        NativeJniBridge.nativeVlmUnload()

    fun vlmGenerateWithConfig(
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
        callback: TokenReceiver?,
    ): String? =
        NativeJniBridge.nativeVlmGenerateWithConfig(
            rgb512, hasImage, systemPrompt, userPrompt, maxTokens, resetKv, temperature, topP, topK,
            repetitionPenalty, seed, callback?.let(::TokenCallback),
        )

    fun vlmWasLastTruncated(): Boolean =
        NativeJniBridge.nativeVlmWasLastTruncated()

    fun requestVlmAbort() =
        NativeJniBridge.nativeRequestVlmAbort()

    fun clearVlmAbort() =
        NativeJniBridge.nativeClearVlmAbort()

    fun runYoloDetector(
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
    ): FloatArray? =
        NativeJniBridge.nativeRunYoloDetector(
            key, modelPath, backendPath, systemPath, rgbBytes, srcW, srcH, imgsz, numClasses, confThresh,
            iouThresh, maxDet, perClassThresholds,
        )

    fun detectSignsWithGate(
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
    ): FloatArray? =
        NativeJniBridge.nativeDetectSignsWithGate(
            key, modelPath, backendPath, systemPath, rgbBytes, srcW, srcH, imgsz, numClasses, confThresh,
            iouThresh, maxDet, marginThreshold, perClassThresholds, gateMinScore, maxClassEntropy,
            oodMaxLogitThreshold, candidateMinScore, candidateMaxOverlapIou, candidateMaxUnionArea,
        )

    fun runVndFusion(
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
    ): FloatArray? =
        NativeJniBridge.nativeRunVndFusion(
            detPath, clsPath, backendPath, systemPath, rgbBytes, srcW, srcH, confThresh, nmsIou, containment,
            maxNotes, expectedClasses, stageInfo,
        )
}
