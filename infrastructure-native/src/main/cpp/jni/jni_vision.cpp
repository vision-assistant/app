#include "jni/jni_registry.h"
#include "vision/yolo_detector.h"
#include "vision/vnd_banknote_fusion.h"
#include "image/vision_prep.h"
#include "vlm/vlm_image.h"

#ifndef NDEBUG
#include <android/log.h>
#endif

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <vector>

namespace {

struct DirectYuvPlanes {
    const uint8_t* y = nullptr;
    const uint8_t* u = nullptr;
    const uint8_t* v = nullptr;
    size_t rgbByteCount = 0;
};

bool extractDirectYuvPlanes(
    JNIEnv* env,
    jobject yBuf, jint yRowStride, jobject uBuf, jint uvRowStride, jint uvPixelStride,
    jobject vBuf, jint srcWidth, jint srcHeight, DirectYuvPlanes& out
) {
    if (!yBuf || !uBuf || !vBuf || srcWidth <= 0 || srcHeight <= 0 ||
        yRowStride < srcWidth || uvRowStride <= 0 || uvPixelStride <= 0) {
        return false;
    }

    const jlong rgbBytes = static_cast<jlong>(srcWidth) * static_cast<jlong>(srcHeight) * 3LL;
    if (rgbBytes <= 0 || rgbBytes > static_cast<jlong>(std::numeric_limits<jsize>::max())) {
        return false;
    }

    const jlong yCap = env->GetDirectBufferCapacity(yBuf);
    const jlong uCap = env->GetDirectBufferCapacity(uBuf);
    const jlong vCap = env->GetDirectBufferCapacity(vBuf);
    const jlong yNeed = static_cast<jlong>(yRowStride) * (srcHeight - 1) + srcWidth;
    const jlong uvH = (srcHeight + 1) / 2;
    const jlong uvW = (srcWidth + 1) / 2;
    const jlong uvNeed = static_cast<jlong>(uvRowStride) * (uvH - 1) + static_cast<jlong>(uvPixelStride) * (uvW - 1) + 1;
    if (yCap < yNeed || uCap < uvNeed || vCap < uvNeed) {
        return false;
    }

    out.y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    out.u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf));
    out.v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!out.y || !out.u || !out.v) {
        return false;
    }
    out.rgbByteCount = static_cast<size_t>(rgbBytes);
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jbyteArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeConvertYuv420AndEvaluateIqaWithPolicy(
    JNIEnv* env, jobject /*thiz*/,
    jobject yBuf, jint yRowStride, jobject uBuf, jint uvRowStride, jint uvPixelStride,
    jobject vBuf, jint srcWidth, jint srcHeight, jint rotationDeg,
    jfloat darkLumaThreshold, jint glareLumaThreshold,
    jfloat sharpnessPercentile, jfloat tileGlareFractionThreshold,
    jfloat flatDarkOcclusionSharpMax, jfloat flatDarkOcclusionLumaMax,
    jfloat fingerOcclusionSharpMax, jfloat fingerOcclusionLumaMax,
    jfloat fingerOcclusionRedOverGreenMin, jfloat fingerOcclusionRedOverBlueMin,
    jint lapStepDivisor, jfloatArray jOutIqa6
) {
    DirectYuvPlanes planes;
    if (!jOutIqa6 || env->GetArrayLength(jOutIqa6) < 6 ||
        !extractDirectYuvPlanes(
            env, yBuf, yRowStride, uBuf, uvRowStride, uvPixelStride, vBuf, srcWidth, srcHeight, planes)) {
        return nullptr;
    }

    int outW = 0;
    int outH = 0;
    std::vector<uint8_t> rgb(planes.rgbByteCount);
    va_native::IqaConfig cfg;
    cfg.darkLumaThreshold = darkLumaThreshold;
    cfg.glareLumaThreshold = glareLumaThreshold;
    cfg.sharpnessPercentile = sharpnessPercentile;
    cfg.tileGlareFractionThreshold = tileGlareFractionThreshold;
    cfg.flatDarkOcclusionSharpMax = flatDarkOcclusionSharpMax;
    cfg.flatDarkOcclusionLumaMax = flatDarkOcclusionLumaMax;
    cfg.fingerOcclusionSharpMax = fingerOcclusionSharpMax;
    cfg.fingerOcclusionLumaMax = fingerOcclusionLumaMax;
    cfg.fingerOcclusionRedOverGreenMin = fingerOcclusionRedOverGreenMin;
    cfg.fingerOcclusionRedOverBlueMin = fingerOcclusionRedOverBlueMin;
    cfg.lapStepDivisor = static_cast<int>(lapStepDivisor);

    va_native::IqaMetrics m{};
    va_native::convertYuv420AndEvaluateIqaWithConfig(
        planes.y, yRowStride, planes.u, uvRowStride, uvPixelStride, planes.v,
        srcWidth, srcHeight, rotationDeg, rgb.data(), outW, outH, cfg, m
    );

    jfloat iqaVals[6] = {
        m.laplacianP90,
        m.meanLuma,
        m.darkTileRatio,
        m.glareTileRatio,
        m.occludedClusterRatio,
        m.colorCastStrength
    };
    env->SetFloatArrayRegion(jOutIqa6, 0, 6, iqaVals);

    jbyteArray outArr = env->NewByteArray(static_cast<jsize>(rgb.size()));
    if (outArr) {
        env->SetByteArrayRegion(outArr, 0, static_cast<jsize>(rgb.size()), reinterpret_cast<const jbyte*>(rgb.data()));
    }
    std::fill(rgb.begin(), rgb.end(), 0u);
    return outArr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativePrepareVlmRgb512(
    JNIEnv* env, jobject /*thiz*/, jbyteArray jRgbBytes, jint srcW, jint srcH, jint mode
) {
    // Keep the existing JNI signature. R2 accepts only the original, upright RGB.
    if (!jRgbBytes || srcW <= 0 || srcH <= 0 ||
        mode != static_cast<jint>(va_native::FrameEnhanceMode::None)) return nullptr;
    const auto sourceBytes = static_cast<size_t>(env->GetArrayLength(jRgbBytes));
    std::vector<uint8_t> dst(va_native::kVlmRgbBytes);
    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;
    const bool ok = va_native::stretchVlmRgb512(
        reinterpret_cast<const uint8_t*>(raw), sourceBytes, srcW, srcH, dst.data(), dst.size());
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);
    if (!ok) return nullptr;

    constexpr auto length = static_cast<jsize>(va_native::kVlmRgbBytes);
    jbyteArray outArr = env->NewByteArray(length);
    if (outArr) {
        env->SetByteArrayRegion(outArr, 0, length, reinterpret_cast<const jbyte*>(dst.data()));
#ifndef NDEBUG
        if (!env->ExceptionCheck()) {
            __android_log_print(ANDROID_LOG_INFO, "VaVlm",
                "image src=%dx%d rgb=%dx%d resize=stretch filter=bilinear enhance=none",
                srcW, srcH, va_native::kVlmImageSide, va_native::kVlmImageSide);
        }
#endif
    }
    std::fill(dst.begin(), dst.end(), 0u);
    return outArr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeResizeRgbBilinear(
    JNIEnv* env, jobject /*thiz*/, jbyteArray jRgbBytes, jint srcW, jint srcH, jint dstW, jint dstH
) {
    if (!jRgbBytes || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return nullptr;
    const jsize len = env->GetArrayLength(jRgbBytes);
    if (static_cast<size_t>(len) < static_cast<size_t>(srcW) * static_cast<size_t>(srcH) * 3u) return nullptr;
    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    std::vector<uint8_t> dst(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 3u);
    va_native::resizeRgbBilinear(reinterpret_cast<const uint8_t*>(raw), srcW, srcH, dstW, dstH, dst.data());
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);

    jbyteArray outArr = env->NewByteArray(static_cast<jsize>(dst.size()));
    if (outArr) {
        env->SetByteArrayRegion(outArr, 0, static_cast<jsize>(dst.size()), reinterpret_cast<const jbyte*>(dst.data()));
    }
    std::fill(dst.begin(), dst.end(), 0u);
    return outArr;
}

JNIEXPORT jfloatArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeEvaluateIqaWithPolicy(
    JNIEnv* env, jobject /*thiz*/, jbyteArray jRgbBytes, jint width, jint height,
    jfloat darkLumaThreshold, jint glareLumaThreshold,
    jfloat sharpnessPercentile, jfloat tileGlareFractionThreshold,
    jfloat flatDarkOcclusionSharpMax, jfloat flatDarkOcclusionLumaMax,
    jfloat fingerOcclusionSharpMax, jfloat fingerOcclusionLumaMax,
    jfloat fingerOcclusionRedOverGreenMin, jfloat fingerOcclusionRedOverBlueMin,
    jint lapStepDivisor,
    jint roiX0, jint roiY0, jint roiX1, jint roiY1
) {
    if (!jRgbBytes || width <= 0 || height <= 0) return nullptr;
    const jsize len = env->GetArrayLength(jRgbBytes);
    if (static_cast<size_t>(len) < static_cast<size_t>(width) * static_cast<size_t>(height) * 3u) return nullptr;
    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    va_native::IqaConfig cfg;
    cfg.darkLumaThreshold = darkLumaThreshold;
    cfg.glareLumaThreshold = glareLumaThreshold;
    cfg.sharpnessPercentile = sharpnessPercentile;
    cfg.tileGlareFractionThreshold = tileGlareFractionThreshold;
    cfg.flatDarkOcclusionSharpMax = flatDarkOcclusionSharpMax;
    cfg.flatDarkOcclusionLumaMax = flatDarkOcclusionLumaMax;
    cfg.fingerOcclusionSharpMax = fingerOcclusionSharpMax;
    cfg.fingerOcclusionLumaMax = fingerOcclusionLumaMax;
    cfg.fingerOcclusionRedOverGreenMin = fingerOcclusionRedOverGreenMin;
    cfg.fingerOcclusionRedOverBlueMin = fingerOcclusionRedOverBlueMin;
    cfg.lapStepDivisor = static_cast<int>(lapStepDivisor);
    cfg.roiX0 = roiX0;
    cfg.roiY0 = roiY0;
    cfg.roiX1 = roiX1;
    cfg.roiY1 = roiY1;

    const va_native::IqaMetrics m = va_native::evaluate8x8TilesRgbWithConfig(
        reinterpret_cast<const uint8_t*>(raw), width, height, cfg
    );
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);

    jfloat vals[6] = {
        m.laplacianP90,
        m.meanLuma,
        m.darkTileRatio,
        m.glareTileRatio,
        m.occludedClusterRatio,
        m.colorCastStrength
    };
    jfloatArray out = env->NewFloatArray(6);
    if (out) env->SetFloatArrayRegion(out, 0, 6, vals);
    return out;
}

JNIEXPORT jbyteArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeEnhanceRgbForTask(
    JNIEnv* env, jobject /*thiz*/, jbyteArray jRgbBytes, jint width, jint height, jint mode
) {
    if (!jRgbBytes || width <= 0 || height <= 0) return nullptr;
    const size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 3u;
    if (static_cast<size_t>(env->GetArrayLength(jRgbBytes)) < expected) return nullptr;
    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    std::vector<uint8_t> buf(expected);
    std::memcpy(buf.data(), raw, expected);
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);

    const auto enhanceMode = (mode >= 0 && mode <= 3)
        ? static_cast<va_native::FrameEnhanceMode>(mode)
        : va_native::FrameEnhanceMode::None;
    va_native::enhanceRgbForTask(buf.data(), width, height, enhanceMode);

    jbyteArray outArr = env->NewByteArray(static_cast<jsize>(expected));
    if (outArr) {
        env->SetByteArrayRegion(outArr, 0, static_cast<jsize>(expected), reinterpret_cast<const jbyte*>(buf.data()));
    }
    std::fill(buf.begin(), buf.end(), 0u);
    return outArr;
}

JNIEXPORT jfloatArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeRunYoloDetector(
    JNIEnv* env, jobject /*thiz*/,
    jstring jKey, jstring jModelPath, jstring jBackendPath, jstring jSystemPath,
    jbyteArray jRgbBytes, jint srcW, jint srcH, jint imgsz, jint numClasses,
    jfloat confThresh, jfloat iouThresh, jint maxDet, jfloatArray jPerClassThresholds
) {
    if (!jRgbBytes || srcW <= 0 || srcH <= 0) return nullptr;
    if (static_cast<size_t>(env->GetArrayLength(jRgbBytes)) < static_cast<size_t>(srcW) * static_cast<size_t>(srcH) * 3u) return nullptr;

    std::vector<float> perClassThresh;
    if (jPerClassThresholds) {
        const jsize tLen = env->GetArrayLength(jPerClassThresholds);
        if (tLen > 0) {
            perClassThresh.resize(static_cast<size_t>(tLen));
            env->GetFloatArrayRegion(jPerClassThresholds, 0, tLen, perClassThresh.data());
        }
    }

    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    auto& reg = va_native::gRegistry();
    bool inferOk = false;
    std::vector<va_native::RawDetBox> boxes;
    {
        auto sharedLock = reg.acquireSpecialistShared();
        boxes = reg.yolo().detect(
            reg.qnn(), reg.ort(), va_native::jstrToStd(env, jKey), va_native::jstrToStd(env, jModelPath),
            va_native::jstrToStd(env, jBackendPath), va_native::jstrToStd(env, jSystemPath),
            reinterpret_cast<const uint8_t*>(raw), srcW, srcH, imgsz, numClasses,
            confThresh, iouThresh, maxDet, &inferOk, perClassThresh
        );
    }
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);
    if (!inferOk) return nullptr;

    std::vector<jfloat> packed(boxes.size() * 6);
    for (size_t i = 0; i < boxes.size(); ++i) {
        packed[i * 6 + 0] = static_cast<jfloat>(boxes[i].classId);
        packed[i * 6 + 1] = boxes[i].score;
        packed[i * 6 + 2] = boxes[i].x1Norm;
        packed[i * 6 + 3] = boxes[i].y1Norm;
        packed[i * 6 + 4] = boxes[i].x2Norm;
        packed[i * 6 + 5] = boxes[i].y2Norm;
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (out && !packed.empty()) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(packed.size()), packed.data());
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeDetectSignsWithGate(
    JNIEnv* env, jobject /*thiz*/,
    jstring jKey, jstring jModelPath, jstring jBackendPath, jstring jSystemPath,
    jbyteArray jRgbBytes, jint srcW, jint srcH, jint imgsz, jint numClasses,
    jfloat confThresh, jfloat iouThresh, jint maxDet, jfloat marginThreshold,
    jfloatArray jPerClassThresholds, jfloat gateMinScore, jfloat maxClassEntropy,
    jfloat oodMaxLogitThreshold, jfloat candidateMinScore, jfloat candidateMaxOverlapIou,
    jfloat candidateMaxUnionArea
) {
    if (!jRgbBytes || srcW <= 0 || srcH <= 0) return nullptr;
    if (static_cast<size_t>(env->GetArrayLength(jRgbBytes)) < static_cast<size_t>(srcW) * static_cast<size_t>(srcH) * 3u) return nullptr;

    std::vector<float> perClassThresh;
    if (jPerClassThresholds) {
        const jsize tLen = env->GetArrayLength(jPerClassThresholds);
        if (tLen > 0) {
            perClassThresh.resize(static_cast<size_t>(tLen));
            env->GetFloatArrayRegion(jPerClassThresholds, 0, tLen, perClassThresh.data());
        }
    }

    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    auto& reg = va_native::gRegistry();
    va_native::SignGateConfig gateCfg;
    if (std::isfinite(candidateMinScore) && candidateMinScore > 0.0f) {
        gateCfg.candidateMinScore = candidateMinScore;
    }
    if (std::isfinite(candidateMaxOverlapIou) && candidateMaxOverlapIou > 0.0f) {
        gateCfg.candidateMaxOverlapIou = candidateMaxOverlapIou;
    }
    if (std::isfinite(candidateMaxUnionArea) && candidateMaxUnionArea > 0.0f) {
        gateCfg.candidateMaxUnionArea = candidateMaxUnionArea;
    }
    va_native::SignDetectResult res;
    {
        auto sharedLock = reg.acquireSpecialistShared();
        res = reg.yolo().detectSignsWithRoiZoom(
            reg.qnn(), reg.ort(), va_native::jstrToStd(env, jKey), va_native::jstrToStd(env, jModelPath),
            va_native::jstrToStd(env, jBackendPath), va_native::jstrToStd(env, jSystemPath),
            reinterpret_cast<const uint8_t*>(raw), srcW, srcH, imgsz, numClasses,
            confThresh, iouThresh, maxDet, marginThreshold, perClassThresh,
            gateMinScore, maxClassEntropy, oodMaxLogitThreshold, gateCfg
        );
    }
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);
    if (!res.inferSucceeded) return nullptr;

    constexpr size_t kSignHeaderFloats = 7u;
    std::vector<jfloat> packed(kSignHeaderFloats + res.boxes.size() * 6u);
    packed[0] = res.placardEdgePassed ? 1.0f : 0.0f;
    packed[1] = res.hadAmbiguousMargin ? 1.0f : 0.0f;
    packed[2] = !res.hasCandidateRoiBox ? 0.0f : (res.candidateIsUnionCluster ? 2.0f : 1.0f);
    packed[3] = res.candidateRoiX1Norm;
    packed[4] = res.candidateRoiY1Norm;
    packed[5] = res.candidateRoiX2Norm;
    packed[6] = res.candidateRoiY2Norm;
    for (size_t i = 0; i < res.boxes.size(); ++i) {
        const size_t base = kSignHeaderFloats + i * 6u;
        packed[base + 0] = static_cast<jfloat>(res.boxes[i].classId);
        packed[base + 1] = res.boxes[i].score;
        packed[base + 2] = res.boxes[i].x1Norm;
        packed[base + 3] = res.boxes[i].y1Norm;
        packed[base + 4] = res.boxes[i].x2Norm;
        packed[base + 5] = res.boxes[i].y2Norm;
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (out) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(packed.size()), packed.data());
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_com_visionassistant_data_nativebridge_NativeJniBridge_nativeRunVndFusion(
    JNIEnv* env, jobject /*thiz*/,
    jstring jDetPath, jstring jClsPath, jstring jBackendPath, jstring jSystemPath,
    jbyteArray jRgbBytes, jint srcW, jint srcH, jfloat confThresh, jfloat nmsIou,
    jfloat containment, jint maxNotes, jint expectedClasses, jlongArray jTrace
) {
    if (!jTrace || env->GetArrayLength(jTrace) < 6) return nullptr;
    if (expectedClasses != va_native::kVndDenominations && expectedClasses != va_native::kVndWithRejection) return nullptr;
    va_native::FusionTrace stats{};
    if (!jRgbBytes || srcW <= 0 || srcH <= 0) return nullptr;
    if (static_cast<size_t>(env->GetArrayLength(jRgbBytes)) < static_cast<size_t>(srcW) * static_cast<size_t>(srcH) * 3u) return nullptr;
    jbyte* raw = env->GetByteArrayElements(jRgbBytes, nullptr);
    if (!raw) return nullptr;

    auto& reg = va_native::gRegistry();
    bool inferOk = false;
    std::vector<va_native::RawVndCandidate> notes;
    {
        auto sharedLock = reg.acquireSpecialistShared();
        notes = reg.vnd().run(
            reg.yolo(), reg.qnn(), reg.ort(),
            va_native::jstrToStd(env, jDetPath), va_native::jstrToStd(env, jClsPath),
            va_native::jstrToStd(env, jBackendPath), va_native::jstrToStd(env, jSystemPath),
            reinterpret_cast<const uint8_t*>(raw), srcW, srcH, confThresh, nmsIou, containment, maxNotes, expectedClasses, stats, &inferOk
        );
    }
    env->ReleaseByteArrayElements(jRgbBytes, raw, JNI_ABORT);
    const jlong trace[6] = {stats.detectorOk, stats.classifierRequested, stats.invalidOutput,
        stats.classified, stats.detectorUs, stats.classifierUs};
    env->SetLongArrayRegion(jTrace, 0, 6, trace);
    if (!inferOk) return nullptr;

    // 6 detector fields + exactly the declared classifier probabilities + one free energy.
    const auto stride = static_cast<size_t>(va_native::kBoxFields + expectedClasses + 1);
    std::vector<jfloat> packed(notes.size() * stride);
    for (size_t i = 0; i < notes.size(); ++i) {
        const size_t base = i * stride;
        packed[base + 0] = notes[i].x1Norm;
        packed[base + 1] = notes[i].y1Norm;
        packed[base + 2] = notes[i].x2Norm;
        packed[base + 3] = notes[i].y2Norm;
        packed[base + 4] = static_cast<jfloat>(notes[i].detClassIdx);
        packed[base + 5] = notes[i].detScore;
        for (int k = 0; k < expectedClasses; ++k) packed[base + va_native::kBoxFields + k] = notes[i].clsProbs[k];
        packed[base + stride - 1] = notes[i].freeEnergy;
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (out && !packed.empty()) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(packed.size()), packed.data());
    return out;
}

}  // extern "C"
