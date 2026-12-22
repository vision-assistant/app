#include "jni/jni_registry.h"

#include <algorithm>
#include <functional>
#include <vector>

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeVlmLoad(
    JNIEnv* env, jobject /*thiz*/, jstring jBundleDir, jstring jPluginId,
    jstring jDeviceId, jint nCtx, jint imageMaxTokens, jstring jEphemeralDir
) {
    const bool ok = va_native::gRegistry().loadVlm(
        va_native::jstrToStd(env, jBundleDir), va_native::jstrToStd(env, jPluginId),
        va_native::jstrToStd(env, jDeviceId), static_cast<int>(nCtx),
        static_cast<int>(imageMaxTokens), va_native::jstrToStd(env, jEphemeralDir)
    );
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeVlmUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    va_native::gRegistry().unloadVlm();
}

JNIEXPORT jstring JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeVlmGenerateWithConfig(
    JNIEnv* env, jobject /*thiz*/, jbyteArray jRgb512, jboolean jHasImage,
    jstring jSystemPrompt, jstring jUserPrompt, jint maxTokens, jboolean resetKv,
    jfloat temperature, jfloat topP, jint topK, jfloat repetitionPenalty, jint seed,
    jobject jCallback
) {
    if ((jHasImage == JNI_TRUE) != (jRgb512 != nullptr)) return nullptr;
    const bool hasImg = jHasImage == JNI_TRUE;
    std::vector<uint8_t> rgb512;
    if (hasImg) {
        const jsize len = env->GetArrayLength(jRgb512);
        if (static_cast<size_t>(len) != 512u * 512u * 3u) return nullptr;
        rgb512.resize(512u * 512u * 3u);
        env->GetByteArrayRegion(jRgb512, 0, static_cast<jsize>(rgb512.size()), reinterpret_cast<jbyte*>(rgb512.data()));
    }

    JavaVM* jvm = nullptr;
    jobject globalCb = nullptr;
    jmethodID onChunkMid = nullptr;
    if (jCallback && env->GetJavaVM(&jvm) == JNI_OK && jvm) {
        jclass cbCls = env->GetObjectClass(jCallback);
        if (cbCls) {
            onChunkMid = env->GetMethodID(cbCls, "onTokenChunk", "(Ljava/lang/String;)Z");
            env->DeleteLocalRef(cbCls);
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (onChunkMid) {
            globalCb = env->NewGlobalRef(jCallback);
        }
    }

    struct GlobalRefGuard {
        JNIEnv* callerEnv;
        jobject ref;
        ~GlobalRefGuard() {
            if (ref && callerEnv) callerEnv->DeleteGlobalRef(ref);
        }
    } cbGuard{env, globalCb};

    std::function<bool(const std::string&)> onTokenChunk;
    if (jvm && globalCb && onChunkMid) {
        onTokenChunk = [jvm, globalCb, onChunkMid](const std::string& chunk) -> bool {
            if (chunk.empty()) return true;
            JNIEnv* cbEnv = nullptr;
            bool attachedHere = false;
            const jint getRc = jvm->GetEnv(reinterpret_cast<void**>(&cbEnv), JNI_VERSION_1_6);
            if (getRc == JNI_EDETACHED) {
                if (jvm->AttachCurrentThread(&cbEnv, nullptr) != JNI_OK || !cbEnv) {
                    return false;
                }
                attachedHere = true;
            } else if (getRc != JNI_OK || !cbEnv) {
                return false;
            }
            struct DetachGuard {
                JavaVM* vm;
                bool detach;
                ~DetachGuard() {
                    if (detach && vm) vm->DetachCurrentThread();
                }
            } detachGuard{jvm, attachedHere};

            jstring jChunk = va_native::toJString(cbEnv, chunk);
            if (!jChunk || cbEnv->ExceptionCheck()) {
                if (cbEnv->ExceptionCheck()) cbEnv->ExceptionClear();
                if (jChunk) cbEnv->DeleteLocalRef(jChunk);
                return false;
            }
            const jboolean keepGoing = cbEnv->CallBooleanMethod(globalCb, onChunkMid, jChunk);
            cbEnv->DeleteLocalRef(jChunk);
            if (cbEnv->ExceptionCheck()) {
                cbEnv->ExceptionClear();
                return false;
            }
            return keepGoing == JNI_TRUE;
        };
    }

    va_native::VlmExecConfig execCfg;
    execCfg.temperature = temperature;
    execCfg.topP = topP;
    execCfg.topK = static_cast<int>(topK);
    execCfg.repetitionPenalty = repetitionPenalty;
    execCfg.seed = static_cast<uint32_t>(seed);

    const auto outcome = va_native::gRegistry().generateVlm(
        hasImg ? rgb512.data() : nullptr, hasImg,
        va_native::jstrToStd(env, jSystemPrompt), va_native::jstrToStd(env, jUserPrompt),
        static_cast<int>(maxTokens), resetKv == JNI_TRUE, onTokenChunk, execCfg
    );

    if (!rgb512.empty()) std::fill(rgb512.begin(), rgb512.end(), 0u);
    return outcome.completed ? va_native::toJString(env, outcome.text) : nullptr;
}

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeVlmWasLastTruncated(JNIEnv* /*env*/, jobject /*thiz*/) {
    return va_native::gRegistry().wasLastVlmTruncated() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeRequestVlmAbort(JNIEnv* /*env*/, jobject /*thiz*/) {
    va_native::gRegistry().requestVlmAbort();
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeClearVlmAbort(JNIEnv* /*env*/, jobject /*thiz*/) {
    va_native::gRegistry().clearVlmAbort();
}

}  // extern "C"
