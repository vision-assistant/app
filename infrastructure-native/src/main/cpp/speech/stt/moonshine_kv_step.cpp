#include "speech/stt/moonshine_kv_step.h"
#include "speech/stt/moonshine_kv.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "runtime/native_utils.h"

#include <android/log.h>
#include <bitset>
#include <map>
#include <utility>

namespace va_native::moonshine {

bool buildMoonshineQnnKvPlan(
    QnnGraphExecutor& qnn,
    const std::string& decKey,
    size_t encFrames,
    size_t maxSeqLen,
    size_t encOutSize,
    MoonshineQnnKvPlan& plan
) {
    QnnGraphIoMeta decMeta;
    if (!qnn.getGraphIoMeta(decKey, decMeta) || decMeta.inputShapes.empty() || decMeta.outputShapes.empty()) {
        // Unknown KV order cannot be inferred from equal tensor sizes. Try a complete alternative.
        return false;
    }
    plan = MoonshineQnnKvPlan{};
    plan.numInputs = decMeta.inputShapes.size();

    std::vector<int> rawPast;
    for (size_t i = 0; i < decMeta.inputShapes.size(); ++i) {
        const std::string nm = (i < decMeta.inputNames.size()) ? toLowerAscii(decMeta.inputNames[i]) : "";
        const size_t n = shapeNumel(decMeta.inputShapes[i]);
        if (nm == "input_ids" || nm == "ids" || (plan.idxIds < 0 && n == 1)) {
            plan.idxIds = static_cast<int>(i);
        } else if (nm == "self_mask") {
            plan.idxSelfMask = static_cast<int>(i);
        } else if (nm == "cross_mask" || nm == "encoder_attention_mask") {
            plan.idxCrossMask = static_cast<int>(i);
        } else if (nm == "write_mask") {
            plan.idxWriteMask = static_cast<int>(i);
        } else if (nm == "cos") {
            plan.idxCos = static_cast<int>(i);
        } else if (nm == "sin") {
            plan.idxSin = static_cast<int>(i);
        } else if (nm == "encoder_hidden_states" || n == encOutSize) {
            plan.idxEncHidden = static_cast<int>(i);
        } else if (nm.find("past") != std::string::npos) {
            rawPast.push_back(static_cast<int>(i));
        } else if (n == encFrames && plan.idxCrossMask < 0) {
            plan.idxCrossMask = static_cast<int>(i);
        } else if (n == kRotaryDim) {
            if (plan.idxCos < 0) plan.idxCos = static_cast<int>(i);
            else if (plan.idxSin < 0) plan.idxSin = static_cast<int>(i);
        } else if (n == maxSeqLen) {
            if (plan.idxSelfMask < 0) plan.idxSelfMask = static_cast<int>(i);
            else if (plan.idxWriteMask < 0) plan.idxWriteMask = static_cast<int>(i);
        } else if (decMeta.inputShapes[i].size() == 4) {
            rawPast.push_back(static_cast<int>(i));
        }
    }
    if (plan.idxIds < 0 || plan.idxSelfMask < 0 || plan.idxCrossMask < 0 || plan.idxCos < 0 ||
        plan.idxSin < 0 || plan.idxEncHidden < 0 || plan.idxWriteMask < 0 ||
        rawPast.size() != 2 * kKvLayers) {
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "MoonshineStt QNN decoder missing inputs key=%s ids=%d sm=%d cm=%d cos=%d sin=%d enc=%d past=%zu",
            decKey.c_str(), plan.idxIds, plan.idxSelfMask, plan.idxCrossMask,
            plan.idxCos, plan.idxSin, plan.idxEncHidden, rawPast.size()
        );
        return false;
    }

    std::vector<int> rawPresent;
    for (size_t i = 0; i < decMeta.outputShapes.size(); ++i) {
        const std::string nm = (i < decMeta.outputNames.size()) ? toLowerAscii(decMeta.outputNames[i]) : "";
        if (nm == "logits" || nm.find("logits") != std::string::npos) {
            plan.outLogitsIdx = static_cast<int>(i);
        } else if (nm.find("present") != std::string::npos) {
            rawPresent.push_back(static_cast<int>(i));
        } else if (decMeta.outputShapes[i].size() <= 3 && shapeNumel(decMeta.outputShapes[i]) >= 1000 && plan.outLogitsIdx < 0) {
            plan.outLogitsIdx = static_cast<int>(i);
        } else {
            rawPresent.push_back(static_cast<int>(i));
        }
    }
    if (plan.outLogitsIdx < 0 || rawPresent.size() != rawPast.size()) {
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "MoonshineStt QNN decoder output meta mismatch key=%s logits=%d present=%zu past=%zu",
            decKey.c_str(), plan.outLogitsIdx, rawPresent.size(), rawPast.size()
        );
        return false;
    }

    std::map<size_t, int> present;
    for (int outI : rawPresent) {
        if (static_cast<size_t>(outI) >= decMeta.outputNames.size()) return false;
        const auto slot = moonshineSlot(toLowerAscii(decMeta.outputNames[outI]), false, kKvLayers);
        if (!slot || !present.emplace(*slot, outI).second) return false;
    }
    std::bitset<2 * kKvLayers> seen;
    for (int inI : rawPast) {
        if (static_cast<size_t>(inI) >= decMeta.inputNames.size()) return false;
        const auto slot = moonshineSlot(toLowerAscii(decMeta.inputNames[inI]), true, kKvLayers);
        if (!slot || seen.test(*slot) || !present.count(*slot)) return false;
        seen.set(*slot);
        const int matchedOut = present.at(*slot);
        const size_t nIn = shapeNumel(decMeta.inputShapes[inI]);
        const size_t nOut = shapeNumel(decMeta.outputShapes[matchedOut]);
        if (nIn == 0 || nIn != nOut) {
            __android_log_print(
                ANDROID_LOG_ERROR, "VaNative",
                "MoonshineStt QNN decoder KV size mismatch key=%s nIn=%zu nOut=%zu",
                decKey.c_str(), nIn, nOut
            );
            return false;
        }
        plan.pastKvInIndices.push_back(inI);
        plan.presentKvOutIndices.push_back(matchedOut);
        plan.kvTensorNumels.push_back(nIn);
    }
    return true;
}

bool runMoonshineOrtKvStep(
    const DecoderInput& input,
    const std::vector<OrtTensorMeta>& ortInMetas,
    const KvStep& current,
    KvCache& pastKv,
    std::vector<float>& logitsOut
) {
    const float* cosStep = input.ropeCos.data() + current.position * kRotaryDim;
    const float* sinStep = input.ropeSin.data() + current.position * kRotaryDim;
    std::vector<OrtTensorInput> ortInputs;
    std::bitset<2 * kKvLayers> pastSeen;
    std::bitset<2 * kKvLayers> presentSeen;
    ortInputs.reserve(ortInMetas.size());
    for (const auto& meta : ortInMetas) {
        const std::string low = toLowerAscii(meta.name);
        if (low == "input_ids" || low == "ids") {
            ortInputs.push_back({meta.name, &current.token, 1, meta.shape});
        } else if (low == "self_mask") {
            ortInputs.push_back({meta.name, current.selfMask.data(), current.selfMask.size(), meta.shape});
        } else if (low == "cross_mask" || low == "encoder_attention_mask") {
            ortInputs.push_back({meta.name, current.crossMask.data(), current.crossMask.size(), meta.shape});
        } else if (low == "cos") {
            ortInputs.push_back({meta.name, cosStep, kRotaryDim, meta.shape});
        } else if (low == "sin") {
            ortInputs.push_back({meta.name, sinStep, kRotaryDim, meta.shape});
        } else if (low == "encoder_hidden_states") {
            ortInputs.push_back({meta.name, input.encoded.data(), input.encoded.size(), meta.shape});
        } else if (low == "write_mask") {
            ortInputs.push_back({meta.name, current.writeMask.data(), current.writeMask.size(), meta.shape});
        } else if (low.find("past") != std::string::npos) {
            const auto slot = moonshineSlot(low, true, kKvLayers);
            if (!slot || pastSeen.test(*slot) || meta.numel() != pastKv[*slot].size()) return false;
            pastSeen.set(*slot);
            ortInputs.push_back({meta.name, pastKv[*slot].data(), pastKv[*slot].size(), meta.shape});
        } else {
            return false;
        }
    }
    std::vector<OrtTensorOutput> outs;
    if (!pastSeen.all() || ortInputs.size() != kStepInputs + pastKv.size()) return false;
    if (ortInputs.empty() || !input.ort.infer(input.key, ortInputs, outs) || outs.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt ORT decoder infer failed key=%s step=%zu", input.key.c_str(), current.position);
        return false;
    }
    int logitsIdx = -1;
    for (size_t oi = 0; oi < outs.size(); ++oi) {
        const std::string low = toLowerAscii(outs[oi].name);
        if (low == "logits" || low.find("logits") != std::string::npos) {
            logitsIdx = static_cast<int>(oi);
        } else if (low.find("present") != std::string::npos) {
            const auto slot = moonshineSlot(low, false, kKvLayers);
            if (!slot || presentSeen.test(*slot) || outs[oi].data.size() != pastKv[*slot].size()) return false;
            presentSeen.set(*slot);
            pastKv[*slot] = std::move(outs[oi].data);
        } else {
            return false;
        }
    }
    if (!presentSeen.all() || outs.size() != 1 + pastKv.size() || logitsIdx < 0 ||
        outs[static_cast<size_t>(logitsIdx)].data.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt ORT decoder missing logits key=%s step=%zu", input.key.c_str(), current.position);
        return false;
    }
    logitsOut = std::move(outs[static_cast<size_t>(logitsIdx)].data);
    return true;
}

bool runMoonshineQnnKvStep(
    const DecoderInput& input,
    const MoonshineQnnKvPlan& plan,
    const KvStep& current,
    KvCache& pastKv,
    std::vector<float>& logitsOut
) {
    const float* cosStep = input.ropeCos.data() + current.position * kRotaryDim;
    const float* sinStep = input.ropeSin.data() + current.position * kRotaryDim;
    std::vector<const float*> inPtr(plan.numInputs, nullptr);
    std::vector<size_t> inSz(plan.numInputs, 0);
    inPtr[static_cast<size_t>(plan.idxIds)] = &current.token;
    inSz[static_cast<size_t>(plan.idxIds)] = 1;
    inPtr[static_cast<size_t>(plan.idxSelfMask)] = current.selfMask.data();
    inSz[static_cast<size_t>(plan.idxSelfMask)] = current.selfMask.size();
    inPtr[static_cast<size_t>(plan.idxCrossMask)] = current.crossMask.data();
    inSz[static_cast<size_t>(plan.idxCrossMask)] = current.crossMask.size();
    inPtr[static_cast<size_t>(plan.idxCos)] = cosStep;
    inSz[static_cast<size_t>(plan.idxCos)] = kRotaryDim;
    inPtr[static_cast<size_t>(plan.idxSin)] = sinStep;
    inSz[static_cast<size_t>(plan.idxSin)] = kRotaryDim;
    inPtr[static_cast<size_t>(plan.idxEncHidden)] = input.encoded.data();
    inSz[static_cast<size_t>(plan.idxEncHidden)] = input.encoded.size();
    if (plan.idxWriteMask >= 0) {
        inPtr[static_cast<size_t>(plan.idxWriteMask)] = current.writeMask.data();
        inSz[static_cast<size_t>(plan.idxWriteMask)] = current.writeMask.size();
    }
    for (size_t p = 0; p < plan.pastKvInIndices.size(); ++p) {
        const size_t inIdx = static_cast<size_t>(plan.pastKvInIndices[p]);
        inPtr[inIdx] = pastKv[p].data();
        inSz[inIdx] = pastKv[p].size();
    }

    std::vector<std::vector<float>> outs;
    if (!input.qnn.infer(input.key, inPtr.data(), inSz.data(), inPtr.size(), outs) ||
        outs.size() <= static_cast<size_t>(plan.outLogitsIdx) ||
        outs[static_cast<size_t>(plan.outLogitsIdx)].empty()) {
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "MoonshineStt QNN decoder infer failed key=%s step=%zu outs=%zu logitsIdx=%d",
            input.key.c_str(), current.position, outs.size(), plan.outLogitsIdx
        );
        return false;
    }
    logitsOut = std::move(outs[static_cast<size_t>(plan.outLogitsIdx)]);
    for (size_t p = 0; p < plan.presentKvOutIndices.size(); ++p) {
        const size_t outIdx = static_cast<size_t>(plan.presentKvOutIndices[p]);
        if (outIdx >= outs.size() || outs[outIdx].size() != pastKv[p].size()) {
            __android_log_print(
                ANDROID_LOG_ERROR, "VaNative",
                "MoonshineStt QNN decoder KV out mismatch key=%s step=%zu outIdx=%zu got=%zu want=%zu",
                input.key.c_str(), current.position, outIdx,
                (outIdx < outs.size()) ? outs[outIdx].size() : 0, pastKv[p].size()
            );
            return false;
        }
        pastKv[p] = std::move(outs[outIdx]);
    }
    return true;
}

}  // namespace va_native::moonshine
