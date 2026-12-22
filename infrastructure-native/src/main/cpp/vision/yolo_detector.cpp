#include "vision/yolo_detector.h"
#include "runtime/native_utils.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "image/vision_prep.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace va_native {

namespace {

constexpr uint8_t kYoloLetterboxPadRgb = 114u;
constexpr float kYoloPixelScale = 1.0f / 255.0f;
// YOLOv11 multi-scale DFL grid strides (8, 16, 32): (16 + 4 + 1) * (imgsz/32)^2 = 8400 anchors at 640px.
constexpr size_t kYoloDflStrideMultiplier = 16u + 4u + 1u;
// Ignore near-zero softmax tail below 1% when computing class entropy to avoid log(0) noise on 365 classes.
constexpr float kEntropyMinProbCutoff = 0.01f;

struct InternalCand {
    float x1, y1, x2, y2, score, margin, classEntropy, top1Logit;
    int cls;
};

float candIou(const InternalCand& a, const InternalCand& b) {
    return rectIou(a.x1, a.y1, a.x2, a.y2, b.x1, b.y1, b.x2, b.y2);
}

float normBoxIou(const RawDetBox& a, const RawDetBox& b) {
    return rectIou(a.x1Norm, a.y1Norm, a.x2Norm, a.y2Norm, b.x1Norm, b.y1Norm, b.x2Norm, b.y2Norm);
}

bool isPass2AlignedWithProposal(const RawDetBox& mapped, const RawDetBox& proposal) {
    if (normBoxIou(mapped, proposal) >= 0.30f) return true;
    const float propW = std::max(0.0f, proposal.x2Norm - proposal.x1Norm);
    const float propH = std::max(0.0f, proposal.y2Norm - proposal.y1Norm);
    if (propW <= 0.0f || propH <= 0.0f) return false;
    const float propCx = 0.5f * (proposal.x1Norm + proposal.x2Norm);
    const float propCy = 0.5f * (proposal.y1Norm + proposal.y2Norm);
    const float mapCx = 0.5f * (mapped.x1Norm + mapped.x2Norm);
    const float mapCy = 0.5f * (mapped.y1Norm + mapped.y2Norm);
    return std::fabs(mapCx - propCx) <= 0.75f * propW &&
           std::fabs(mapCy - propCy) <= 0.75f * propH;
}

struct RawDetWithMargin {
    RawDetBox box;
    float margin = 1.0f;
    float classEntropy = 0.0f;
    float top1Logit = 0.0f;
};

template <typename BoxT, typename ClassFn, typename IouFn>
void applyPerClassNms(
    const std::vector<BoxT>& sortedCandidates,
    float iouThresh,
    int maxDet,
    ClassFn&& classOf,
    IouFn&& iouFn,
    std::vector<BoxT>& outKept
) {
    for (const auto& c : sortedCandidates) {
        bool sup = false;
        for (const auto& k : outKept) {
            if (classOf(k) == classOf(c) && iouFn(k, c) > iouThresh) {
                sup = true;
                break;
            }
        }
        if (!sup) {
            outKept.push_back(c);
            if (static_cast<int>(outKept.size()) >= maxDet) break;
        }
    }
}

void assignCandidateRoi(SignDetectResult& res, const RawDetBox& box, bool isUnion) {
    res.hasCandidateRoiBox = true;
    res.candidateIsUnionCluster = isUnion;
    res.candidateRoiX1Norm = box.x1Norm;
    res.candidateRoiY1Norm = box.y1Norm;
    res.candidateRoiX2Norm = box.x2Norm;
    res.candidateRoiY2Norm = box.y2Norm;
}

void selectCandidateRoi(
    std::vector<RawDetBox>& candidatePool,
    float iouThresh,
    const SignGateConfig& gateCfg,
    SignDetectResult& res
) {
    if (candidatePool.empty()) return;
    std::stable_sort(candidatePool.begin(), candidatePool.end(), [](const RawDetBox& a, const RawDetBox& b) {
        return a.score > b.score;
    });
    std::vector<RawDetBox> dedupedCandidates;
    for (const auto& c : candidatePool) {
        bool overlapsKnownOrLight = false;
        for (const auto& kl : res.boxes) {
            if (normBoxIou(kl, c) >= gateCfg.candidateMaxOverlapIou) {
                overlapsKnownOrLight = true;
                break;
            }
        }
        if (overlapsKnownOrLight) continue;
        bool sup = false;
        for (const auto& k : dedupedCandidates) {
            if (normBoxIou(k, c) > iouThresh) {
                sup = true;
                break;
            }
        }
        if (!sup) {
            dedupedCandidates.push_back(c);
        }
    }
    if (dedupedCandidates.empty()) return;
    if (dedupedCandidates.size() == 1) {
        assignCandidateRoi(res, dedupedCandidates.front(), false);
        return;
    }

    float ux1 = dedupedCandidates.front().x1Norm;
    float uy1 = dedupedCandidates.front().y1Norm;
    float ux2 = dedupedCandidates.front().x2Norm;
    float uy2 = dedupedCandidates.front().y2Norm;
    for (size_t i = 1; i < dedupedCandidates.size(); ++i) {
        ux1 = std::min(ux1, dedupedCandidates[i].x1Norm);
        uy1 = std::min(uy1, dedupedCandidates[i].y1Norm);
        ux2 = std::max(ux2, dedupedCandidates[i].x2Norm);
        uy2 = std::max(uy2, dedupedCandidates[i].y2Norm);
    }
    const float unionArea = std::max(0.0f, ux2 - ux1) * std::max(0.0f, uy2 - uy1);
    bool unionSafeFromKL = true;
    for (const auto& kl : res.boxes) {
        const float ix1 = std::max(ux1, kl.x1Norm);
        const float iy1 = std::max(uy1, kl.y1Norm);
        const float ix2 = std::min(ux2, kl.x2Norm);
        const float iy2 = std::min(uy2, kl.y2Norm);
        const float interArea = std::max(0.0f, ix2 - ix1) * std::max(0.0f, iy2 - iy1);
        const float klArea = std::max(0.0f, kl.x2Norm - kl.x1Norm) * std::max(0.0f, kl.y2Norm - kl.y1Norm);
        if (klArea > 1e-6f && interArea > 0.05f * klArea) {
            unionSafeFromKL = false;
            break;
        }
    }
    if (unionArea > 0.0f && unionArea <= gateCfg.candidateMaxUnionArea && unionSafeFromKL) {
        assignCandidateRoi(res, {0, 0.0f, ux1, uy1, ux2, uy2}, true);
    } else if (!res.boxes.empty()) {
        // Mixed case fallback when U boxes span across K: keep top U crop rather than re-including K.
        // When res.boxes is empty and spread-out candidates exceed candidateMaxUnionArea, clear
        // candidateRoiBox to trigger full-frame VLM fallback (verified by note_contract.cpp).
        assignCandidateRoi(res, dedupedCandidates.front(), false);
    }
}

std::vector<RawDetWithMargin> detectRawInternal(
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
    const std::vector<float>& perClassThresholds,
    bool* inferSucceeded,
    std::mutex& scratchMu,
    std::vector<float>& inputTensor
) {
    if (inferSucceeded) *inferSucceeded = false;
    std::vector<RawDetWithMargin> out;
    if (!rgbBytes || srcW <= 0 || srcH <= 0 || imgsz <= 0 || numClasses <= 0 || maxDet <= 0) return out;

    const bool useOrt = isOnnxModelOrBackend(modelPath, backendPath);
    bool layoutNchw = true;
    if (useOrt) {
        if (!ort.ensureLoaded(key, modelPath, backendPath)) return out;
        std::vector<OrtTensorMeta> inMetas;
        if (ort.getInputMetas(key, inMetas) && !inMetas.empty() &&
            inMetas[0].shape.size() == 4 && inMetas[0].shape[3] == 3) {
            layoutNchw = false;
        }
    } else {
        if (!qnn.ensureLoaded(key, modelPath, backendPath, systemPath)) return out;
        QnnGraphIoMeta qnnMeta{};
        if (qnn.getGraphIoMeta(key, qnnMeta) && !qnnMeta.inputShapes.empty() &&
            qnnMeta.inputShapes[0].size() == 4 && qnnMeta.inputShapes[0][3] == 3) {
            layoutNchw = false;
        }
    }

    float gain = 1.0f;
    int padL = 0;
    int padT = 0;
    std::vector<float> detOutput;
    {
        std::lock_guard<std::mutex> scratchLock(scratchMu);
        inputTensor.resize(static_cast<size_t>(imgsz) * imgsz * 3);
        const float mean[3] = {0.f, 0.f, 0.f};
        const float stdv[3] = {1.f, 1.f, 1.f};
        packLetterboxTensorFloat(
            rgbBytes, srcW, srcH, imgsz, imgsz, kYoloLetterboxPadRgb, layoutNchw,
            kYoloPixelScale, mean, stdv, inputTensor.data(), gain, padL, padT
        );

        if (useOrt) {
            const std::vector<OrtTensorInput> ortInputs = {OrtTensorInput{"images", inputTensor.data(), inputTensor.size()}};
            std::vector<OrtTensorOutput> ortOuts;
            if (!ort.infer(key, ortInputs, ortOuts) ||
                ortOuts.empty() || ortOuts[0].data.empty()) {
                return out;
            }
            const auto& shape = ortOuts[0].shape;
            if (shape.size() != 3 || shape[0] != 1 || shape[1] != numClasses + 4) return out;
            detOutput = std::move(ortOuts[0].data);
        } else {
            const float* inPtrs[1] = {inputTensor.data()};
            const size_t inFloats[1] = {inputTensor.size()};
            std::vector<std::vector<float>> qnnOuts;
            if (!qnn.infer(key, inPtrs, inFloats, 1, qnnOuts) || qnnOuts.empty() || qnnOuts[0].empty()) {
                return out;
            }
            detOutput = std::move(qnnOuts[0]);
        }
    }

    const size_t channels = static_cast<size_t>(numClasses + 4);
    const size_t totalFloats = detOutput.size();
    const size_t anchors = totalFloats / channels;
    // The signed YOLO11 exports use stride 8, 16 and 32. Refuse to decode a different tensor as no boxes.
    const size_t grid = static_cast<size_t>(imgsz / 32);
    if (imgsz % 32 != 0 || anchors != grid * grid * kYoloDflStrideMultiplier ||
        totalFloats != channels * anchors) return out;
    const float* p = detOutput.data();
    const bool usePerClass = (perClassThresholds.size() == static_cast<size_t>(numClasses));

    std::vector<InternalCand> cands;
    if (anchors > 0 && totalFloats == channels * anchors) {
        std::vector<int> bestCls(anchors, -1);
        std::vector<float> bestScore(anchors, -1.0f);
        std::vector<float> rawTop1(anchors, -1.0f);
        std::vector<float> rawTop2(anchors, -1.0f);
        // Sequential row-major sweep eliminates multi-kilobyte per-anchor strides for 365-class heads.
        for (int c = 0; c < numClasses; ++c) {
            const float* clsRow = p + static_cast<size_t>(c + 4) * anchors;
            const float thr = usePerClass ? perClassThresholds[static_cast<size_t>(c)] : -1.0f;
            for (size_t a = 0; a < anchors; ++a) {
                const float sc = clsRow[a];
                if (!std::isfinite(sc)) return out;
                if (sc > rawTop1[a]) {
                    rawTop2[a] = rawTop1[a];
                    rawTop1[a] = sc;
                } else if (sc > rawTop2[a]) {
                    rawTop2[a] = sc;
                }
                if (usePerClass) {
                    if (sc >= thr && sc > bestScore[a]) {
                        bestScore[a] = sc;
                        bestCls[a] = c;
                    }
                } else if (sc > bestScore[a]) {
                    bestScore[a] = sc;
                    bestCls[a] = c;
                }
            }
        }
        for (size_t a = 0; a < anchors; ++a) {
            const int bCls = bestCls[a];
            const float bScore = bestScore[a];
            if (bCls < 0) continue;
            if (!usePerClass && (!std::isfinite(bScore) || bScore < confThresh)) continue;

            const float margin = (rawTop2[a] >= 0.0f) ? (rawTop1[a] - rawTop2[a]) : rawTop1[a];
            const float bestClamped = std::clamp(bScore, 1e-6f, 1.0f - 1e-6f);
            const float top1Logit = std::log(bestClamped / (1.0f - bestClamped));
            double sumP = 0.0;
            for (int c = 0; c < numClasses; ++c) {
                const float sc = p[static_cast<size_t>(c + 4) * anchors + a];
                if (!std::isfinite(sc) || sc <= kEntropyMinProbCutoff) continue;
                sumP += static_cast<double>(sc);
            }
            double entropyAcc = 0.0;
            if (sumP > 0.0) {
                for (int c = 0; c < numClasses; ++c) {
                    const float sc = p[static_cast<size_t>(c + 4) * anchors + a];
                    if (!std::isfinite(sc) || sc <= kEntropyMinProbCutoff) continue;
                    const double q = static_cast<double>(sc) / sumP;
                    entropyAcc -= q * std::log(q);
                }
            }
            const float classEntropy = static_cast<float>(entropyAcc);
            const float cx = p[a];
            const float cy = p[anchors + a];
            const float bw = p[2 * anchors + a];
            const float bh = p[3 * anchors + a];
            if (!std::isfinite(cx) || !std::isfinite(cy) || !std::isfinite(bw) || !std::isfinite(bh)) return out;
            if (bw <= 0 || bh <= 0) continue;
            cands.push_back({cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f, bScore, margin, classEntropy, top1Logit, bCls});
        }
    }

    std::stable_sort(cands.begin(), cands.end(), [](const InternalCand& a, const InternalCand& b) {
        return a.score > b.score;
    });

    std::vector<InternalCand> kept;
    applyPerClassNms(
        cands, iouThresh, maxDet,
        [](const InternalCand& c) { return c.cls; },
        candIou, kept
    );

    for (const auto& k : kept) {
        const float px1 = std::clamp((k.x1 - static_cast<float>(padL)) / gain, 0.0f, static_cast<float>(srcW));
        const float py1 = std::clamp((k.y1 - static_cast<float>(padT)) / gain, 0.0f, static_cast<float>(srcH));
        const float px2 = std::clamp((k.x2 - static_cast<float>(padL)) / gain, 0.0f, static_cast<float>(srcW));
        const float py2 = std::clamp((k.y2 - static_cast<float>(padT)) / gain, 0.0f, static_cast<float>(srcH));
        if (px2 <= px1 || py2 <= py1) continue;
        RawDetWithMargin item;
        item.box = {
            k.cls,
            k.score,
            px1 / static_cast<float>(srcW),
            py1 / static_cast<float>(srcH),
            px2 / static_cast<float>(srcW),
            py2 / static_cast<float>(srcH)
        };
        item.margin = k.margin;
        item.classEntropy = k.classEntropy;
        item.top1Logit = k.top1Logit;
        out.push_back(item);
    }
    if (inferSucceeded) *inferSucceeded = true;
    return out;
}

}  // namespace

std::vector<RawDetBox> YoloDetector::detect(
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
    bool* inferSucceeded,
    const std::vector<float>& perClassThresholds
) const {
    const auto raw = detectRawInternal(
        qnn, ort, key, modelPath, backendPath, systemPath,
        rgbBytes, srcW, srcH, imgsz, numClasses, confThresh, iouThresh, maxDet,
        perClassThresholds, inferSucceeded, scratchMu_, inputTensor_
    );
    std::vector<RawDetBox> out;
    out.reserve(raw.size());
    for (const auto& r : raw) out.push_back(r.box);
    return out;
}

SignDetectResult YoloDetector::detectSignsWithRoiZoom(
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
    float marginThreshold,
    const std::vector<float>& perClassThresholds,
    float gateMinScore,
    float maxClassEntropy,
    float oodMaxLogitThreshold,
    const SignGateConfig& gateCfg
) const {
    SignDetectResult res;
    if (!rgbBytes || srcW <= 0 || srcH <= 0 || imgsz <= 0 || numClasses <= 0 || maxDet <= 0) {
        return res;
    }

    res.placardEdgePassed = evaluatePlacardEdgeGateRgb(rgbBytes, srcW, srcH);

    const bool usePerClass = (perClassThresholds.size() == static_cast<size_t>(numClasses));
    const float effectiveGateMin = (gateMinScore > 0.0f)
        ? gateMinScore
        : (usePerClass ? 0.0f : confThresh);
    float minPerClassThresh = confThresh;
    if (usePerClass && !perClassThresholds.empty()) {
        minPerClassThresh = *std::min_element(perClassThresholds.begin(), perClassThresholds.end());
    }

    // Pass 1: full-frame scan down to pass1FloorMin to catch small distant sign proposals
    const float pass1Floor = std::min(minPerClassThresh, gateCfg.pass1FloorMin);
    bool pass1Ok = false;
    const auto pass1 = detectRawInternal(
        qnn, ort, key, modelPath, backendPath, systemPath,
        rgbBytes, srcW, srcH, imgsz, numClasses, pass1Floor, iouThresh, std::max(maxDet, 30),
        {}, &pass1Ok, scratchMu_, inputTensor_
    );
    res.inferSucceeded = pass1Ok;
    if (!pass1Ok) return res;

    auto passesOodGate = [&](const RawDetWithMargin& item) -> bool {
        const bool marginOk = (marginThreshold <= 0.0f) || (item.margin >= marginThreshold);
        const bool logitOk = !std::isfinite(oodMaxLogitThreshold) || (item.top1Logit >= oodMaxLogitThreshold);
        const bool entropyOk = !std::isfinite(maxClassEntropy) || (item.classEntropy <= maxClassEntropy);
        return marginOk && logitOk && entropyOk;
    };

    std::vector<RawDetBox> merged;
    std::vector<RawDetBox> roiProposals;
    std::vector<RawDetBox> candidatePool;
    constexpr int kBlockedTrafficLightClassA = 54;
    constexpr int kBlockedTrafficLightClassB = 55;
    const float uMinScore = std::max(gateCfg.pass1FloorMin, gateCfg.candidateMinScore);
    auto considerCandidate = [&](const RawDetBox& box) {
        if (box.score < uMinScore) return;
        if (box.classId == kBlockedTrafficLightClassA || box.classId == kBlockedTrafficLightClassB) return;
        const float bw = box.x2Norm - box.x1Norm;
        const float bh = box.y2Norm - box.y1Norm;
        if (bw <= 0.0f || bh <= 0.0f) return;
        candidatePool.push_back(box);
    };
    for (const auto& item : pass1) {
        considerCandidate(item.box);
        const float areaNorm = std::max(0.0f, item.box.x2Norm - item.box.x1Norm) *
                               std::max(0.0f, item.box.y2Norm - item.box.y1Norm);
        const float clsThr = usePerClass
            ? std::max(effectiveGateMin, perClassThresholds[static_cast<size_t>(item.box.classId)])
            : effectiveGateMin;
        if (item.box.score >= clsThr) {
            if (!passesOodGate(item)) {
                res.hadAmbiguousMargin = true;
            } else {
                merged.push_back(item.box);
            }
        }
        if (item.box.score >= gateCfg.pass1FloorMin &&
            item.box.score < gateCfg.roiProposalMaxScore &&
            areaNorm > 0.0f && areaNorm < gateCfg.roiProposalMaxAreaNorm) {
            roiProposals.push_back(item.box);
        }
    }

    // Pass 2: 2-Pass Native High-Res ROI Zoom (max maxRoiZoomProposals distant small proposals)
    if (!roiProposals.empty() &&
        (srcW >= gateCfg.minRoiZoomSourceDim || srcH >= gateCfg.minRoiZoomSourceDim)) {
        std::stable_sort(roiProposals.begin(), roiProposals.end(), [](const RawDetBox& a, const RawDetBox& b) {
            return a.score > b.score;
        });
        if (static_cast<int>(roiProposals.size()) > gateCfg.maxRoiZoomProposals) {
            roiProposals.resize(static_cast<size_t>(gateCfg.maxRoiZoomProposals));
        }

        const int cropW = std::min(imgsz, srcW);
        const int cropH = std::min(imgsz, srcH);
        std::vector<uint8_t> cropBuf(static_cast<size_t>(cropW) * cropH * 3);

        for (const auto& prop : roiProposals) {
            const float cxNorm = 0.5f * (prop.x1Norm + prop.x2Norm);
            const float cyNorm = 0.5f * (prop.y1Norm + prop.y2Norm);
            const int cxPx = static_cast<int>(std::nearbyint(cxNorm * static_cast<float>(srcW)));
            const int cyPx = static_cast<int>(std::nearbyint(cyNorm * static_cast<float>(srcH)));
            const int x0 = std::clamp(cxPx - cropW / 2, 0, srcW - cropW);
            const int y0 = std::clamp(cyPx - cropH / 2, 0, srcH - cropH);

            for (int r = 0; r < cropH; ++r) {
                const uint8_t* srcRow = rgbBytes + (static_cast<size_t>(y0 + r) * srcW + x0) * 3;
                std::memcpy(cropBuf.data() + static_cast<size_t>(r) * cropW * 3, srcRow, static_cast<size_t>(cropW) * 3);
            }

            bool pass2Ok = false;
            const float pass2MinScore = usePerClass
                ? std::max(effectiveGateMin, gateCfg.pass2MinScoreFloor)
                : std::max(confThresh, gateCfg.pass2MinScoreFloor);
            const float pass2ScanFloor = usePerClass
                ? std::max(minPerClassThresh, gateCfg.pass2MinScoreFloor)
                : pass2MinScore;
            const auto pass2 = detectRawInternal(
                qnn, ort, key, modelPath, backendPath, systemPath,
                cropBuf.data(), cropW, cropH, imgsz, numClasses, pass2ScanFloor, iouThresh, maxDet,
                {}, &pass2Ok, scratchMu_, inputTensor_
            );
            if (!pass2Ok) continue;

            for (const auto& item : pass2) {
                const float p2ClsThr = usePerClass
                    ? std::max(perClassThresholds[static_cast<size_t>(item.box.classId)], pass2MinScore)
                    : pass2MinScore;
                if (item.box.score < p2ClsThr) continue;
                RawDetBox mapped = item.box;
                mapped.x1Norm = std::clamp((static_cast<float>(x0) + mapped.x1Norm * cropW) / static_cast<float>(srcW), 0.0f, 1.0f);
                mapped.y1Norm = std::clamp((static_cast<float>(y0) + mapped.y1Norm * cropH) / static_cast<float>(srcH), 0.0f, 1.0f);
                mapped.x2Norm = std::clamp((static_cast<float>(x0) + mapped.x2Norm * cropW) / static_cast<float>(srcW), 0.0f, 1.0f);
                mapped.y2Norm = std::clamp((static_cast<float>(y0) + mapped.y2Norm * cropH) / static_cast<float>(srcH), 0.0f, 1.0f);
                if (mapped.x2Norm <= mapped.x1Norm || mapped.y2Norm <= mapped.y1Norm) continue;
                if (!isPass2AlignedWithProposal(mapped, prop)) continue;
                considerCandidate(mapped);
                if (!passesOodGate(item)) {
                    res.hadAmbiguousMargin = true;
                    continue;
                }
                merged.push_back(mapped);
            }
        }
    }

    std::stable_sort(merged.begin(), merged.end(), [](const RawDetBox& a, const RawDetBox& b) {
        return a.score > b.score;
    });
    applyPerClassNms(
        merged, iouThresh, maxDet,
        [](const RawDetBox& b) { return b.classId; },
        normBoxIou, res.boxes
    );
    selectCandidateRoi(candidatePool, iouThresh, gateCfg, res);
    return res;
}

}  // namespace va_native
