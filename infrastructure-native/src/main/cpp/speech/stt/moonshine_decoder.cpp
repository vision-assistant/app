#include "speech/stt/moonshine_graph.h"
#include "speech/stt/moonshine_kv_step.h"
#include "speech/stt/moonshine_tokenizer.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "runtime/native_utils.h"

#include <android/log.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <utility>

namespace va_native::moonshine {

namespace {

constexpr float kMaskedAttention = -10000.0f;

bool appendDecodedMoonshineToken(
    std::vector<float>& logits,
    const std::vector<int64_t>& domainBiasTokens,
    DecodedTokens& result,
    int64_t& nextIdOut
) {
    if (logits.size() != kVocabularySize ||
        !std::all_of(logits.begin(), logits.end(), [](float x) { return std::isfinite(x); })) {
        return false;
    }
    double stepLogProb = 0.0;
    const int64_t nextId = selectNextMoonshineToken(logits, result.ids, domainBiasTokens, kBosId, stepLogProb);
    if (nextId != kEosId) {
        result.sumLogProb += stepLogProb;
        ++result.logProbCount;
    }
    result.ids.push_back(nextId);
    nextIdOut = nextId;
    return true;
}

bool resolveMoonshineStaticQnnOrder(
    const DecoderInput& input,
    std::array<int, kStepInputs>& slots
) {
    // Canonical positional order: [ids, self_mask, cross_mask, cos, sin, encoder_hidden_states, last_index]
    slots = {0, 1, 2, 3, 4, 5, 6};
    QnnGraphIoMeta decMeta;
    if (!input.qnn.getGraphIoMeta(input.key, decMeta) || decMeta.inputShapes.size() != kStepInputs) {
        return true;
    }

    const size_t idsNumel = input.bucket.maxSeqLen;
    const size_t selfMaskNumel = input.bucket.maxSeqLen * input.bucket.maxSeqLen;
    const size_t crossMaskNumel = input.bucket.maxSeqLen * input.bucket.encFrames;
    const size_t ropeNumel = input.ropeCos.size();
    const size_t encNumel = input.encoded.size();

    std::array<int, kStepInputs> mapped{-1, -1, -1, -1, -1, -1, -1};
    std::array<bool, kStepInputs> used{false, false, false, false, false, false, false};

    for (size_t i = 0; i < kStepInputs; ++i) {
        const std::string nm = (i < decMeta.inputNames.size()) ? toLowerAscii(decMeta.inputNames[i]) : "";
        int role = -1;
        if (nm == "ids" || nm == "input_ids") role = 0;
        else if (nm == "self_mask") role = 1;
        else if (nm == "cross_mask" || nm == "encoder_attention_mask") role = 2;
        else if (nm == "cos") role = 3;
        else if (nm == "sin") role = 4;
        else if (nm == "encoder_hidden_states") role = 5;
        else if (nm == "last_index" || nm == "step" || nm == "position") role = 6;
        if (role >= 0 && mapped[static_cast<size_t>(role)] < 0) {
            mapped[static_cast<size_t>(role)] = static_cast<int>(i);
            used[i] = true;
        }
    }

    for (size_t i = 0; i < kStepInputs; ++i) {
        if (used[i]) continue;
        const size_t n = shapeNumel(decMeta.inputShapes[i]);
        int role = -1;
        if (n == 1 && mapped[6] < 0) role = 6;
        else if (n == idsNumel && mapped[0] < 0) role = 0;
        else if (n == selfMaskNumel && mapped[1] < 0) role = 1;
        else if (n == crossMaskNumel && mapped[2] < 0) role = 2;
        else if (n == encNumel && mapped[5] < 0) role = 5;
        else if (n == ropeNumel && mapped[3] < 0) role = 3;
        else if (n == ropeNumel && mapped[4] < 0) role = 4;
        if (role >= 0) {
            mapped[static_cast<size_t>(role)] = static_cast<int>(i);
            used[i] = true;
        }
    }

    if (std::any_of(mapped.begin(), mapped.end(), [](int idx) { return idx < 0; })) {
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "MoonshineStt static QNN decoder input mapping incomplete key=%s",
            input.key.c_str()
        );
        return false;
    }
    slots = mapped;
    return true;
}

bool decodeMoonshineStaticSteps(const DecoderInput& input, DecodedTokens& result) {
    const auto& bucket = input.bucket;
    std::array<int, kStepInputs> qnnSlots{0, 1, 2, 3, 4, 5, 6};
    if (!input.useOrt && !resolveMoonshineStaticQnnOrder(input, qnnSlots)) {
        return false;
    }
    std::vector<float> crossMask(bucket.maxSeqLen * bucket.encFrames, 0.0f);
    for (size_t r = 0; r < bucket.maxSeqLen; ++r) {
        for (size_t c = input.validEncFrames; c < bucket.encFrames; ++c) {
            crossMask[r * bucket.encFrames + c] = kMaskedAttention;
        }
    }
    std::vector<float> seqIds(bucket.maxSeqLen, static_cast<float>(kEosId));
    seqIds[0] = static_cast<float>(kBosId);
    std::vector<float> selfMask(bucket.maxSeqLen * bucket.maxSeqLen, kMaskedAttention);

    for (size_t step = 0; step < input.maxNewTokens; ++step) {
        if (input.abort.load(std::memory_order_relaxed)) return false;
        for (size_t c = 0; c <= step; ++c) selfMask[step * bucket.maxSeqLen + c] = 0.0f;
        float lastIdx = static_cast<float>(step);

        std::vector<float> logits;
        if (input.useOrt) {
            std::vector<OrtTensorOutput> outs;
            if (!input.ort.infer(input.key, {
                    OrtTensorInput{"ids", seqIds.data(), seqIds.size()},
                    OrtTensorInput{"self_mask", selfMask.data(), selfMask.size()},
                    OrtTensorInput{"cross_mask", crossMask.data(), crossMask.size()},
                    OrtTensorInput{"cos", input.ropeCos.data(), input.ropeCos.size()},
                    OrtTensorInput{"sin", input.ropeSin.data(), input.ropeSin.size()},
                    OrtTensorInput{"encoder_hidden_states", input.encoded.data(), input.encoded.size()},
                    OrtTensorInput{"last_index", &lastIdx, 1}
                }, outs) || outs.empty() || outs[0].data.empty()) return false;
            logits = std::move(outs[0].data);
        } else {
            const float* rolePtr[kStepInputs] = {
                seqIds.data(), selfMask.data(), crossMask.data(), input.ropeCos.data(),
                input.ropeSin.data(), input.encoded.data(), &lastIdx
            };
            const size_t roleSz[kStepInputs] = {
                seqIds.size(), selfMask.size(), crossMask.size(), input.ropeCos.size(),
                input.ropeSin.size(), input.encoded.size(), 1
            };
            const float* inPtr[kStepInputs]{};
            size_t inSz[kStepInputs]{};
            for (size_t role = 0; role < kStepInputs; ++role) {
                const auto slot = static_cast<size_t>(qnnSlots[role]);
                inPtr[slot] = rolePtr[role];
                inSz[slot] = roleSz[role];
            }
            std::vector<std::vector<float>> outs;
            if (!input.qnn.infer(input.key, inPtr, inSz, kStepInputs, outs) || outs.empty() || outs[0].empty()) return false;
            logits = std::move(outs[0]);
        }

        int64_t nextId = kEosId;
        if (!appendDecodedMoonshineToken(logits, input.domainBias, result, nextId)) return false;
        if (nextId == kEosId) break;
        if (step + 1 < bucket.maxSeqLen) seqIds[step + 1] = static_cast<float>(nextId);
    }
    return true;
}

bool decodeMoonshineKvSteps(const DecoderInput& input, DecodedTokens& result) {
    const auto& bucket = input.bucket;
    const size_t defaultKvNumel = kNumHeads * bucket.maxSeqLen * kHeadDim;
    std::vector<float> crossMask(bucket.encFrames, 0.0f);
    for (size_t c = input.validEncFrames; c < bucket.encFrames; ++c) crossMask[c] = kMaskedAttention;
    std::vector<float> selfMask(bucket.maxSeqLen, kMaskedAttention);
    std::vector<float> writeMask(bucket.maxSeqLen, 0.0f);
    float curTok = static_cast<float>(kBosId);

    std::vector<OrtTensorMeta> ortInMetas;
    MoonshineQnnKvPlan qnnPlan;
    KvCache pastKv;
    if (input.useOrt) {
        input.ort.getInputMetas(input.key, ortInMetas);
        pastKv.resize(kKvLayers * 2);
        for (auto& tensor : pastKv) tensor.resize(defaultKvNumel);
    } else if (!buildMoonshineQnnKvPlan(input.qnn, input.key, bucket.encFrames, bucket.maxSeqLen, input.encoded.size(), qnnPlan)) {
        return false;
    } else {
        pastKv.reserve(qnnPlan.kvTensorNumels.size());
        for (size_t count : qnnPlan.kvTensorNumels) pastKv.emplace_back(count, 0.0f);
    }

    for (size_t step = 0; step < input.maxNewTokens; ++step) {
        if (input.abort.load(std::memory_order_relaxed)) return false;
        selfMask[step] = 0.0f;
        std::fill(writeMask.begin(), writeMask.end(), 0.0f);
        writeMask[step] = 1.0f;
        const KvStep current{step, curTok, selfMask, crossMask, writeMask};

        std::vector<float> logits;
        const bool stepOk = input.useOrt
            ? runMoonshineOrtKvStep(input, ortInMetas, current, pastKv, logits)
            : runMoonshineQnnKvStep(input, qnnPlan, current, pastKv, logits);
        if (!stepOk) return false;

        int64_t nextId = kEosId;
        if (!appendDecodedMoonshineToken(logits, input.domainBias, result, nextId)) return false;
        if (nextId == kEosId) break;
        curTok = static_cast<float>(nextId);
    }
    return true;
}

}  // namespace

bool decode(const DecoderInput& input, DecodedTokens& result) {
    return input.bucket.isKvCache
        ? decodeMoonshineKvSteps(input, result)
        : decodeMoonshineStaticSteps(input, result);
}

}  // namespace va_native::moonshine
