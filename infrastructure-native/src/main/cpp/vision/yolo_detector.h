#pragma once

#include <cstdint>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

namespace va_native {

class QnnGraphExecutor;
class OrtGraphExecutor;

struct RawDetBox {
    int classId = 0;
    float score = 0.0f;
    float x1Norm = 0.0f;
    float y1Norm = 0.0f;
    float x2Norm = 0.0f;
    float y2Norm = 0.0f;
};

struct SignGateConfig {
    float pass1FloorMin = 0.12f;
    float roiProposalMaxScore = 0.42f;
    float roiProposalMaxAreaNorm = 0.025f;
    int maxRoiZoomProposals = 2;
    int minRoiZoomSourceDim = 800;
    float pass2MinScoreFloor = 0.45f;
    float candidateMinScore = 0.25f;
    float candidateMaxOverlapIou = 0.30f;
    float candidateMaxUnionArea = 0.65f;
};

struct SignDetectResult {
    std::vector<RawDetBox> boxes;
    bool placardEdgePassed = false;
    bool hadAmbiguousMargin = false;
    bool inferSucceeded = false;
    bool hasCandidateRoiBox = false;
    bool candidateIsUnionCluster = false;
    float candidateRoiX1Norm = 0.0f;
    float candidateRoiY1Norm = 0.0f;
    float candidateRoiX2Norm = 0.0f;
    float candidateRoiY2Norm = 0.0f;
};

/**
 * Specialist YOLO object & traffic-sign detector (yoloe-11s / yolo11s-vietnam82 / vnd detector).
 * Routes .onnx / onnxruntime backend to OrtGraphExecutor, otherwise QnnGraphExecutor.
 */
class YoloDetector {
public:
    std::vector<RawDetBox> detect(
        QnnGraphExecutor& qnn,
        OrtGraphExecutor& ort,
        const std::string& key,
        const std::string& modelPath,
        const std::string& backendPath,
        const std::string& systemPath,
        const uint8_t* rgbBytes,
        int srcW,
        int srcH,
        int imgsz,
        int numClasses,
        float confThresh,
        float iouThresh,
        int maxDet,
        bool* inferSucceeded = nullptr,
        const std::vector<float>& perClassThresholds = {}
    ) const;

    SignDetectResult detectSignsWithRoiZoom(
        QnnGraphExecutor& qnn,
        OrtGraphExecutor& ort,
        const std::string& key,
        const std::string& modelPath,
        const std::string& backendPath,
        const std::string& systemPath,
        const uint8_t* rgbBytes,
        int srcW,
        int srcH,
        int imgsz,
        int numClasses,
        float confThresh,
        float iouThresh,
        int maxDet,
        float marginThreshold = 0.15f,
        const std::vector<float>& perClassThresholds = {},
        float gateMinScore = 0.0f,
        float maxClassEntropy = std::numeric_limits<float>::quiet_NaN(),
        float oodMaxLogitThreshold = std::numeric_limits<float>::quiet_NaN(),
        const SignGateConfig& gateCfg = SignGateConfig{}
    ) const;

    void clearScratch() const {
        std::lock_guard<std::mutex> lock(scratchMu_);
        std::vector<float>().swap(inputTensor_);
    }

private:
    mutable std::mutex scratchMu_;
    mutable std::vector<float> inputTensor_;
};

}  // namespace va_native
