package com.visionassistant.infrastructure.nativeapi

import com.visionassistant.data.nativebridge.NativeJniBridge

object NativeSpeech {
    fun transcribeMoonshine(
        bundleDir: String,
        gpuBackendPath: String,
        cpuBackendPath: String,
        systemPath: String,
        pcm16k: FloatArray,
        stages: LongArray,
    ): String? =
        NativeJniBridge.nativeTranscribeMoonshine(
            bundleDir, gpuBackendPath, cpuBackendPath, systemPath, pcm16k, stages,
        )

    fun synthesizePiperClause(
        bundleDir: String,
        espeakSoPath: String,
        espeakDataDir: String,
        gpuBackendPath: String,
        cpuBackendPath: String,
        systemPath: String,
        clauseVi: String,
        lengthScale: Float,
    ): ShortArray? =
        NativeJniBridge.nativeSynthesizePiperClause(
            bundleDir, espeakSoPath, espeakDataDir, gpuBackendPath, cpuBackendPath, systemPath, clauseVi,
            lengthScale,
        )

    fun requestSpeechAbort() =
        NativeJniBridge.nativeRequestSpeechAbort()

    fun clearSpeechAbort() =
        NativeJniBridge.nativeClearSpeechAbort()
}
