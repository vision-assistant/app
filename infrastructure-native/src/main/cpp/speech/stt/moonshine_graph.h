#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace va_native {
class OrtGraphExecutor;
class QnnGraphExecutor;
}  // namespace va_native

namespace va_native::moonshine {

// Tensor dimensions and special tokens are part of the exported Moonshine Tiny contract.
inline constexpr size_t kNumHeads = 8;
inline constexpr size_t kHeadDim = 36;
inline constexpr size_t kHiddenSize = kNumHeads * kHeadDim;
inline constexpr size_t kRotaryDim = 32;
inline constexpr size_t kVocabularySize = 32768;
inline constexpr int64_t kBosId = 1;
inline constexpr int64_t kEosId = 2;

struct SttBucketSpec {
    std::string key;
    size_t fixedSamples;
    size_t encFrames;
    size_t maxSeqLen;
    std::string feModel;
    std::string encModel;
    std::string decModel;
    bool isKvCache = false;
};

inline size_t shapeNumel(const std::vector<size_t>& shape) {
    if (shape.empty()) return 0;
    size_t n = 1;
    for (size_t d : shape) n *= d;
    return n;
}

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
);

bool runMoonshineEncoder(
    OrtGraphExecutor& ort,
    QnnGraphExecutor& qnn,
    const std::string& encKey,
    bool encOrt,
    const std::vector<float>& feOutData,
    const std::vector<float>& attnMask,
    size_t expectedFrames,
    std::vector<float>& encOutData
);

// All tensors are borrowed for a single call. Neither backend may retain these views.
struct DecoderInput {
    OrtGraphExecutor& ort;
    QnnGraphExecutor& qnn;
    const std::string& key;
    bool useOrt;
    const SttBucketSpec& bucket;
    size_t validEncFrames;
    size_t maxNewTokens;
    const std::vector<float>& ropeCos;
    const std::vector<float>& ropeSin;
    const std::vector<float>& encoded;
    const std::vector<int64_t>& domainBias;
    std::atomic<bool>& abort;
};

struct DecodedTokens {
    std::vector<int64_t> ids{kBosId};
    double sumLogProb = 0.0;
    size_t logProbCount = 0;

    double meanLogProb() const {
        return logProbCount ? sumLogProb / static_cast<double>(logProbCount) : -100.0;
    }
};

bool decode(const DecoderInput& input, DecodedTokens& result);

}  // namespace va_native::moonshine
