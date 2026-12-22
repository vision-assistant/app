#include "jni/jni_registry.h"
#include "runtime/memory_probe.h"
#include "runtime/utf8_sanitizer.h"

#include <algorithm>
#include <cctype>
#include <cstdlib>

namespace va_native {

std::string jstrToStd(JNIEnv* env, jstring js) {
    if (!js) return "";
    const jsize count = env->GetStringLength(js);
    const jchar* raw = env->GetStringChars(js, nullptr);
    if (!raw) return "";
    std::string out = utf16ToUtf8(raw, static_cast<size_t>(count));
    env->ReleaseStringChars(js, raw);
    return out;
}

jstring toJString(JNIEnv* env, const std::string& utf8) {
    const std::string mod = utf8ToModifiedUtf8(utf8);
    return env->NewStringUTF(mod.c_str());
}

}  // namespace va_native

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeConfigureEnvironment(
    JNIEnv* env, jobject /*thiz*/, jstring jSkelDir, jstring jNativeLibDir
) {
    const std::string skelStr = va_native::jstrToStd(env, jSkelDir);
    const std::string libStr = va_native::jstrToStd(env, jNativeLibDir);
    return va_native::gRegistry().configureEnvironment(skelStr, libStr) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeSetThermalLevel(
    JNIEnv* /*env*/, jobject /*thiz*/, jint level
) {
    va_native::gRegistry().setThermalLevel(static_cast<int>(level));
}

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeProbeGraphBridge(
    JNIEnv* env, jobject /*thiz*/, jstring nativeDir
) {
    return va_native::gRegistry().probeGraphBridge(va_native::jstrToStd(env, nativeDir)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeProbeLibrary(
    JNIEnv* env, jobject /*thiz*/, jstring jSoName
) {
    return va_native::gRegistry().probeRuntimeLibrary(va_native::jstrToStd(env, jSoName)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeProbeQnnHtpReady(
    JNIEnv* env, jobject /*thiz*/, jstring jHtpBackendPath, jstring jCdsprpcPath
) {
    return va_native::gRegistry().probeQnnHtpReady(
        va_native::jstrToStd(env, jHtpBackendPath),
        va_native::jstrToStd(env, jCdsprpcPath)
    ) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeReadMemoryStatsMb(JNIEnv* env, jobject /*thiz*/) {
    jint stats[2] = {
        va_native::MemoryProbe::readMemAvailableMb(),
        va_native::MemoryProbe::readProcessRssMb()
    };
    jintArray arr = env->NewIntArray(2);
    if (arr) env->SetIntArrayRegion(arr, 0, 2, stats);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeUnloadPrefix(
    JNIEnv* env, jobject /*thiz*/, jstring jPrefix
) {
    va_native::gRegistry().unloadPrefix(va_native::jstrToStd(env, jPrefix));
}

}  // extern "C"
