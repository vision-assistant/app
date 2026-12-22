#pragma once

#include "speech/stt/moonshine_graph.h"

namespace va_native {
struct OrtTensorMeta;
}  // namespace va_native

namespace va_native::moonshine {

inline constexpr size_t kStepInputs = 7;
inline constexpr size_t kKvLayers = 6;

struct MoonshineQnnKvPlan {
    size_t numInputs = 0;
    int idxIds = -1;
    int idxSelfMask = -1;
    int idxCrossMask = -1;
    int idxCos = -1;
    int idxSin = -1;
    int idxEncHidden = -1;
    int idxWriteMask = -1;
    int outLogitsIdx = -1;
    std::vector<int> pastKvInIndices;
    std::vector<int> presentKvOutIndices;
    std::vector<size_t> kvTensorNumels;
};

bool buildMoonshineQnnKvPlan(
    QnnGraphExecutor& qnn,
    const std::string& decKey,
    size_t encFrames,
    size_t maxSeqLen,
    size_t encOutSize,
    MoonshineQnnKvPlan& plan
);

struct KvStep {
    size_t position;
    float token;
    const std::vector<float>& selfMask;
    const std::vector<float>& crossMask;
    const std::vector<float>& writeMask;
};

using KvCache = std::vector<std::vector<float>>;

bool runMoonshineOrtKvStep(
    const DecoderInput& input,
    const std::vector<OrtTensorMeta>& ortInMetas,
    const KvStep& current,
    KvCache& pastKv,
    std::vector<float>& logitsOut
);

bool runMoonshineQnnKvStep(
    const DecoderInput& input,
    const MoonshineQnnKvPlan& plan,
    const KvStep& current,
    KvCache& pastKv,
    std::vector<float>& logitsOut
);

}  // namespace va_native::moonshine
