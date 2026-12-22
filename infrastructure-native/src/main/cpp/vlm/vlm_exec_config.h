#pragma once

#include <algorithm>
#include <cstdint>

namespace va_native {

struct VlmExecConfig {
    static constexpr int kDefaultContextTokens = 4096;
    static constexpr int kMinContextTokens = 512;
    static constexpr int kMaxContextTokens = 4096;
    static constexpr int kDefaultImageMaxTokens = 512;
    static constexpr int kMinImageMaxTokens = 64;
    static constexpr int kMaxImageMaxTokens = 2048;
    static constexpr int kDefaultMaxPredictTokens = 192;
    static constexpr int kMinMaxPredictTokens = 16;
    static constexpr int kMaxBatchTokens = 512;

    static constexpr int contextTokens(int requested) {
        return std::clamp(requested > 0 ? requested : kDefaultContextTokens,
                          kMinContextTokens, kMaxContextTokens);
    }

    float temperature = 0.0f;
    float topP = 1.0f;
    int topK = 1;
    float repetitionPenalty = 1.05f;
    uint32_t seed = 42u;
};

}  // namespace va_native
