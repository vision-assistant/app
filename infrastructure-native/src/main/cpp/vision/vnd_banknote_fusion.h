#pragma once

#include "vision/yolo_detector.h"

#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace va_native {

inline constexpr int kVndDenominations = 9;
inline constexpr int kVndWithRejection = kVndDenominations + 1;
inline constexpr int kBoxFields = 6;
inline constexpr int kBanknoteDetectorInputPx = 640;
inline constexpr int kMaxBanknotesPerFrame = 100;
inline constexpr int kMinBanknoteCropPx = 4;

struct RawVndCandidate {
    float x1Norm = 0.0f;
    float y1Norm = 0.0f;
    float x2Norm = 0.0f;
    float y2Norm = 0.0f;
    int detClassIdx = 0;
    float detScore = 0.0f;
    std::array<float, kVndWithRejection> clsProbs{};
    float freeEnergy = 0.0f;
};

/**
 * VND Banknote Fusion Pipeline: 640x640 detector -> crop -> 224x224 ImageNet classifier -> softmax.
 * Supports both QNN and ONNX Runtime backends.
 */
struct FusionTrace {
    bool detectorOk = false;
    bool classifierRequested = false;
    bool invalidOutput = false;
    int classified = 0;
    int64_t detectorUs = 0;
    int64_t classifierUs = 0;
};

class VndBanknoteFusion {
public:
    std::vector<RawVndCandidate> run(
        const YoloDetector& yolo,
        QnnGraphExecutor& qnn,
        OrtGraphExecutor& ort,
        const std::string& detModelPath,
        const std::string& clsModelPath,
        const std::string& backendPath,
        const std::string& systemPath,
        const uint8_t* rgbBytes,
        int srcW,
        int srcH,
        float confThresh,
        float nmsIou,
        float containment,
        int maxNotes,
        int expectedClasses,
        FusionTrace& trace,
        bool* inferSucceeded = nullptr
    ) const;
};

}  // namespace va_native
