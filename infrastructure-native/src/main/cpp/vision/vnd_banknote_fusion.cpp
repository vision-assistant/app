#include "vision/vnd_banknote_fusion.h"
#include "runtime/native_utils.h"
#include <chrono>
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "image/note_tensor.h"

#include <algorithm>
#include <cmath>

namespace va_native {

std::vector<RawVndCandidate> VndBanknoteFusion::run(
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
    bool* inferSucceeded
) const {
    if (inferSucceeded) *inferSucceeded = false;
    using Clock = std::chrono::steady_clock;
    trace = {};
    if (expectedClasses != kVndDenominations && expectedClasses != kVndWithRejection) {
        trace.invalidOutput = true;
        return {};
    }
    if (!(nmsIou > 0.0f && nmsIou <= 1.0f && containment > 0.0f && containment <= 1.0f &&
            maxNotes > 0 && maxNotes <= kMaxBanknotesPerFrame)) return {};
    const auto started = Clock::now();
    bool detOk = false;
    auto detBoxes = yolo.detect(
        qnn, ort, "vnd_detector", detModelPath, backendPath, systemPath,
        rgbBytes, srcW, srcH, kBanknoteDetectorInputPx, kVndDenominations, confThresh, nmsIou, maxNotes, &detOk
    );
    std::vector<RawVndCandidate> out;
    trace.detectorUs = std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - started).count();
    trace.detectorOk = detOk;
    if (!detOk) return out;
    if (detBoxes.empty() || !rgbBytes || srcW <= 0 || srcH <= 0) {
        if (inferSucceeded) *inferSucceeded = true;
        return out;
    }

    std::stable_sort(detBoxes.begin(), detBoxes.end(), [](const RawDetBox& a, const RawDetBox& b) {
        return a.score > b.score;
    });
    auto boxIoMin = [](const RawDetBox& a, const RawDetBox& b) -> float {
        const float ix1 = std::max(a.x1Norm, b.x1Norm);
        const float iy1 = std::max(a.y1Norm, b.y1Norm);
        const float ix2 = std::min(a.x2Norm, b.x2Norm);
        const float iy2 = std::min(a.y2Norm, b.y2Norm);
        const float inter = std::max(0.0f, ix2 - ix1) * std::max(0.0f, iy2 - iy1);
        const float areaA = std::max(0.0f, a.x2Norm - a.x1Norm) * std::max(0.0f, a.y2Norm - a.y1Norm);
        const float areaB = std::max(0.0f, b.x2Norm - b.x1Norm) * std::max(0.0f, b.y2Norm - b.y1Norm);
        const float minArea = std::min(areaA, areaB);
        return (minArea > 1e-9f) ? (inter / minArea) : 0.0f;
    };
    std::vector<RawDetBox> filteredBoxes;
    filteredBoxes.reserve(detBoxes.size());
    for (const auto& b : detBoxes) {
        bool suppressed = false;
        for (const auto& kept : filteredBoxes) {
            const float iou = rectIou(kept.x1Norm, kept.y1Norm, kept.x2Norm, kept.y2Norm,
                                      b.x1Norm, b.y1Norm, b.x2Norm, b.y2Norm);
            if (iou > nmsIou || boxIoMin(kept, b) > containment) {
                suppressed = true;
                break;
            }
        }
        if (!suppressed) {
            filteredBoxes.push_back(b);
            if (filteredBoxes.size() >= static_cast<size_t>(maxNotes)) break;
        }
    }

    trace.classifierRequested = true;
    const auto classStart = Clock::now();
    const bool useOrt = isOnnxModelOrBackend(clsModelPath, backendPath);
    bool clsNchw = true;
    if (useOrt) {
        if (!ort.ensureLoaded("vnd_classifier", clsModelPath, backendPath)) return out;
        std::vector<OrtTensorMeta> metas;
        if (ort.getInputMetas("vnd_classifier", metas) && !metas.empty() &&
            metas[0].shape.size() == 4 && metas[0].shape[3] == 3) {
            clsNchw = false;
        }
    } else {
        if (!qnn.ensureLoaded("vnd_classifier", clsModelPath, backendPath, systemPath)) return out;
        QnnGraphIoMeta qnnMeta{};
        if (qnn.getGraphIoMeta("vnd_classifier", qnnMeta) && !qnnMeta.inputShapes.empty() &&
            qnnMeta.inputShapes[0].size() == 4 && qnnMeta.inputShapes[0][3] == 3) {
            clsNchw = false;
        }
    }

    // One fixed-size tensor for the entire frame, reused across classified detections.
    std::vector<float> clsIn(kNoteElements);

    for (const auto& b : filteredBoxes) {
        const int x1 = std::clamp(static_cast<int>(b.x1Norm * srcW), 0, srcW - 1);
        const int y1 = std::clamp(static_cast<int>(b.y1Norm * srcH), 0, srcH - 1);
        const int x2 = std::clamp(static_cast<int>(b.x2Norm * srcW), x1 + 1, srcW);
        const int y2 = std::clamp(static_cast<int>(b.y2Norm * srcH), y1 + 1, srcH);
        const int cw = x2 - x1;
        const int ch = y2 - y1;
        if (cw < kMinBanknoteCropPx || ch < kMinBanknoteCropPx) {
            continue;
        }

        if (!packNoteTensor(rgbBytes, srcW, srcH, x1, y1, cw, ch, clsNchw, clsIn.data(), clsIn.size())) {
            trace.invalidOutput = true;
            return {};
        }

        RawVndCandidate cand{};
        cand.x1Norm = b.x1Norm;
        cand.y1Norm = b.y1Norm;
        cand.x2Norm = b.x2Norm;
        cand.y2Norm = b.y2Norm;
        cand.detClassIdx = b.classId;
        cand.detScore = b.score;

        std::vector<float> logits;
        if (useOrt) {
            const std::vector<OrtTensorInput> ortInputs = {OrtTensorInput{"image", clsIn.data(), clsIn.size()}};
            std::vector<OrtTensorOutput> ortOuts;
            if (ort.infer("vnd_classifier", ortInputs, ortOuts) &&
                ortOuts.size() == 1) {
                logits = std::move(ortOuts[0].data);
            }
        } else {
            const float* inPtrs[1] = {clsIn.data()};
            const size_t inFloats[1] = {clsIn.size()};
            std::vector<std::vector<float>> qnnOuts;
            if (qnn.infer("vnd_classifier", inPtrs, inFloats, 1, qnnOuts) && qnnOuts.size() == 1) {
                logits = std::move(qnnOuts[0]);
            }
        }

        // One failed crop invalidates this entire attempt. Do not pad a 9-class model with zero rejection.
        if (logits.empty()) return {};
        const int nClasses = expectedClasses;
        if (logits.size() != static_cast<size_t>(nClasses) ||
            !std::all_of(logits.begin(), logits.end(), [](float x) { return std::isfinite(x); })) {
            trace.invalidOutput = true;
            return {};
        }
        {
            // Compute Open-Set Free Energy BEFORE softmax over the 9 VND logits: E(x) = -T * logsumexp(z_vnd / T)
            constexpr float kEnergyTemp = 1.0f;
            float maxVndLogit = logits[0];
            for (int k = 1; k < kVndDenominations; ++k) maxVndLogit = std::max(maxVndLogit, logits[k]);
            double vndExpSum = 0.0;
            for (int k = 0; k < kVndDenominations; ++k) {
                vndExpSum += std::exp(static_cast<double>(logits[k] - maxVndLogit) / kEnergyTemp);
            }
            cand.freeEnergy = -kEnergyTemp * (
                (maxVndLogit / kEnergyTemp) + static_cast<float>(std::log(std::max(vndExpSum, 1e-12)))
            );

            float maxL = logits[0];
            for (int k = 1; k < nClasses; ++k) maxL = std::max(maxL, logits[k]);
            float sumP = 0.0f;
            for (int k = 0; k < nClasses; ++k) {
                cand.clsProbs[k] = std::exp(logits[k] - maxL);
                sumP += cand.clsProbs[k];
            }
            for (int k = 0; k < nClasses; ++k) {
                cand.clsProbs[k] /= std::max(sumP, 1e-9f);
            }
        }
        ++trace.classified;
        out.push_back(cand);
    }
    trace.classifierUs = std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - classStart).count();
    if (inferSucceeded) *inferSucceeded = true;
    return out;
}

}  // namespace va_native
