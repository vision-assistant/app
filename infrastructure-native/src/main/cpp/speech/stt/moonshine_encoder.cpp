#include "speech/stt/moonshine_graph.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "runtime/native_utils.h"

#include <android/log.h>
#include <utility>

namespace va_native::moonshine {

namespace {

bool isAudioInput(const std::string& name) {
    return name == "input_values" || name == "audio" || name == "waveform";
}

}  // namespace

bool runMoonshineFrontend(
    OrtGraphExecutor& ort,
    QnnGraphExecutor& qnn,
    const std::string& feKey,
    bool feOrt,
    const std::vector<float>& audioPad,
    const std::vector<float>& attnMask,
    size_t validSamples,
    size_t expectedFrames,
    std::vector<float>& feOutData,
    bool& feIsMasked
) {
    feIsMasked = false;
    float validSamplesF = static_cast<float>(validSamples);
    if (feOrt) {
        std::vector<OrtTensorMeta> feInMetas;
        ort.getInputMetas(feKey, feInMetas);
        feIsMasked = (feInMetas.size() >= 2);
        std::vector<OrtTensorInput> feInputs;
        if (feIsMasked) {
            // PCM and padding mask both have bucket length. Shapes cannot distinguish them.
            for (const auto& m : feInMetas) {
                const std::string nm = toLowerAscii(m.name);
                if (isAudioInput(nm)) {
                    feInputs.push_back({m.name, audioPad.data(), audioPad.size(), m.shape});
                } else if (nm == "attention_mask" || (nm.find("mask") != std::string::npos && m.numel() == attnMask.size())) {
                    feInputs.push_back({m.name, attnMask.data(), attnMask.size(), m.shape});
                } else if (nm == "valid_samples" || m.numel() == 1) {
                    feInputs.push_back({m.name, &validSamplesF, 1, m.shape});
                } else {
                    feInputs.push_back({m.name, audioPad.data(), audioPad.size(), m.shape});
                }
            }
        } else {
            feInputs.push_back({"input_values", audioPad.data(), audioPad.size()});
        }
        std::vector<OrtTensorOutput> outs;
        if (!ort.infer(feKey, feInputs, outs) || outs.empty()) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt ORT frontend infer failed key=%s", feKey.c_str());
            return false;
        }
        feOutData = std::move(outs[0].data);
    } else {
        QnnGraphIoMeta feMeta;
        std::vector<const float*> fePtrs;
        std::vector<size_t> feSizes;
        feIsMasked = (qnn.getGraphIoMeta(feKey, feMeta) && feMeta.inputShapes.size() >= 2);
        if (feIsMasked) {
            fePtrs.assign(feMeta.inputShapes.size(), nullptr);
            feSizes.assign(feMeta.inputShapes.size(), 0);
            for (size_t i = 0; i < feMeta.inputShapes.size(); ++i) {
                const std::string nm = (i < feMeta.inputNames.size()) ? toLowerAscii(feMeta.inputNames[i]) : "";
                const size_t n = shapeNumel(feMeta.inputShapes[i]);
                if (isAudioInput(nm)) {
                    fePtrs[i] = audioPad.data();
                    feSizes[i] = audioPad.size();
                } else if (nm == "attention_mask" || (i == 1 && n == attnMask.size())) {
                    fePtrs[i] = attnMask.data();
                    feSizes[i] = attnMask.size();
                } else if (nm == "valid_samples" || n == 1) {
                    fePtrs[i] = &validSamplesF;
                    feSizes[i] = 1;
                } else {
                    fePtrs[i] = audioPad.data();
                    feSizes[i] = audioPad.size();
                }
            }
        } else {
            fePtrs = {audioPad.data()};
            feSizes = {audioPad.size()};
        }
        std::vector<std::vector<float>> outs;
        if (!qnn.infer(feKey, fePtrs.data(), feSizes.data(), fePtrs.size(), outs) || outs.empty()) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt QNN frontend infer failed key=%s", feKey.c_str());
            return false;
        }
        feOutData = std::move(outs[0]);
    }
    return feOutData.size() == expectedFrames * kHiddenSize;
}

bool runMoonshineEncoder(
    OrtGraphExecutor& ort,
    QnnGraphExecutor& qnn,
    const std::string& encKey,
    bool encOrt,
    const std::vector<float>& feOutData,
    const std::vector<float>& attnMask,
    size_t expectedFrames,
    std::vector<float>& encOutData
) {
    if (encOrt) {
        std::vector<OrtTensorOutput> outs;
        if (!ort.infer(encKey, {
                OrtTensorInput{"hidden_states", feOutData.data(), feOutData.size()},
                OrtTensorInput{"attention_mask", attnMask.data(), attnMask.size()}
            }, outs) || outs.empty()) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt ORT encoder infer failed key=%s", encKey.c_str());
            return false;
        }
        encOutData = std::move(outs[0].data);
    } else {
        int encIdxHidden = 0;
        int encIdxMask = 1;
        QnnGraphIoMeta encMeta;
        if (qnn.getGraphIoMeta(encKey, encMeta) && encMeta.inputShapes.size() == 2) {
            int hIdx = -1;
            int mIdx = -1;
            for (size_t i = 0; i < encMeta.inputShapes.size(); ++i) {
                const std::string nm = (i < encMeta.inputNames.size()) ? toLowerAscii(encMeta.inputNames[i]) : "";
                const size_t n = shapeNumel(encMeta.inputShapes[i]);
                if (nm == "hidden_states" || n == feOutData.size()) hIdx = static_cast<int>(i);
                else if (nm == "attention_mask" || n == attnMask.size()) mIdx = static_cast<int>(i);
            }
            if (hIdx >= 0 && mIdx >= 0 && hIdx != mIdx) {
                encIdxHidden = hIdx;
                encIdxMask = mIdx;
            }
        } else {
            __android_log_print(ANDROID_LOG_WARN, "VaNative", "MoonshineStt encoder %s metadata unavailable; using default order", encKey.c_str());
        }
        const float* inPtr[2] = {nullptr, nullptr};
        size_t inSz[2] = {0, 0};
        inPtr[encIdxHidden] = feOutData.data();
        inSz[encIdxHidden] = feOutData.size();
        inPtr[encIdxMask] = attnMask.data();
        inSz[encIdxMask] = attnMask.size();
        std::vector<std::vector<float>> outs;
        if (!qnn.infer(encKey, inPtr, inSz, 2, outs) || outs.empty()) {
            __android_log_print(
                ANDROID_LOG_ERROR, "VaNative",
                "MoonshineStt QNN encoder infer failed key=%s idxH=%d(%zu) idxM=%d(%zu)",
                encKey.c_str(), encIdxHidden, feOutData.size(), encIdxMask, attnMask.size()
            );
            return false;
        }
        encOutData = std::move(outs[0]);
    }
    return encOutData.size() == expectedFrames * kHiddenSize;
}

}  // namespace va_native::moonshine
