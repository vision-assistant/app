#include "jni/jni_registry.h"
#include "speech/stt/moonshine_stt.h"
#include "speech/tts/espeak_phonemizer.h"
#include "speech/tts/piper_tts.h"
#include "runtime/utf8_sanitizer.h"

#include <algorithm>
#include <vector>

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeTranscribeMoonshine(
    JNIEnv* env, jobject /*thiz*/, jstring jBundleDir, jstring jGpuBackendPath,
    jstring jCpuBackendPath, jstring jSystemPath, jfloatArray jPcm16k, jlongArray jStages
) {
    if (!jStages || env->GetArrayLength(jStages) < 7) return nullptr;
    va_native::SttTrace stages{};
    if (!jPcm16k) return va_native::toJString(env, "");
    const jsize n = env->GetArrayLength(jPcm16k);
    if (n <= 0) return va_native::toJString(env, "");
    jboolean isCopy = JNI_FALSE;
    jfloat* pcm = env->GetFloatArrayElements(jPcm16k, &isCopy);
    if (!pcm) return va_native::toJString(env, "");

    auto& reg = va_native::gRegistry();
    bool inferOk = false;
    std::string text;
    {
        auto sttLock = reg.acquireSttLock();
        text = reg.stt().transcribe(
            reg.qnn(), reg.ort(),
            va_native::jstrToStd(env, jBundleDir), va_native::jstrToStd(env, jGpuBackendPath),
            va_native::jstrToStd(env, jCpuBackendPath), va_native::jstrToStd(env, jSystemPath),
            pcm, static_cast<size_t>(n), reg.speechAbortFlag(), &inferOk, stages
        );
    }
    if (isCopy == JNI_TRUE) {
        std::fill(pcm, pcm + n, 0.0f);
    }
    env->ReleaseFloatArrayElements(jPcm16k, pcm, JNI_ABORT);
    const jlong report[7] = {stages.state[0], stages.state[1], stages.state[2],
        stages.micros[0], stages.micros[1], stages.micros[2], stages.kv};
    env->SetLongArrayRegion(jStages, 0, 7, report);
    return inferOk ? va_native::toJString(env, text) : nullptr;
}

JNIEXPORT jshortArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeSynthesizePiperClause(
    JNIEnv* env, jobject /*thiz*/, jstring jBundleDir, jstring jEspeakSoPath, jstring jEspeakDataDir,
    jstring jGpuBackendPath, jstring jCpuBackendPath, jstring jSystemPath, jstring jClauseVi, jfloat lengthScale
) {
    auto& reg = va_native::gRegistry();
    auto ttsLock = reg.acquireTtsLock();
    if (!reg.espeak().initialize(va_native::jstrToStd(env, jEspeakSoPath), va_native::jstrToStd(env, jEspeakDataDir))) {
        return nullptr;
    }
    std::vector<int16_t> pcm16 = reg.tts().synthesizeClause(
        reg.qnn(), reg.ort(), reg.espeak(),
        va_native::jstrToStd(env, jBundleDir), va_native::jstrToStd(env, jGpuBackendPath),
        va_native::jstrToStd(env, jCpuBackendPath), va_native::jstrToStd(env, jSystemPath),
        va_native::jstrToStd(env, jClauseVi), lengthScale
    );
    if (pcm16.empty()) return nullptr;
    jshortArray out = env->NewShortArray(static_cast<jsize>(pcm16.size()));
    if (out) env->SetShortArrayRegion(out, 0, static_cast<jsize>(pcm16.size()), reinterpret_cast<const jshort*>(pcm16.data()));
    std::fill(pcm16.begin(), pcm16.end(), 0);
    return out;
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeRequestSpeechAbort(JNIEnv* /*env*/, jobject /*thiz*/) {
    va_native::gRegistry().requestSpeechAbort();
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeClearSpeechAbort(JNIEnv* /*env*/, jobject /*thiz*/) {
    va_native::gRegistry().clearSpeechAbort();
}

}  // extern "C"
