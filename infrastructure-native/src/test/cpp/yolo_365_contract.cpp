#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "image/vision_iqa.h"
#include "vision/yolo_detector.h"

#include <cassert>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <iostream>
#include <limits>
#include <string>
#include <vector>

namespace va_native {

namespace {

constexpr int kNumClasses = 365;
constexpr int kImgsz = 640;
constexpr size_t kAnchors = 8400;  // 80*80 + 40*40 + 20*20
constexpr size_t kChannels = kNumClasses + 4;

struct SyntheticTensorFixture {
    std::vector<float> flat;
    bool injectNonFinite = false;
    size_t overrideLen = 0;
};

SyntheticTensorFixture gFixture;

void resetFixture(size_t customLen = 0, bool nonFinite = false) {
    gFixture.injectNonFinite = nonFinite;
    gFixture.overrideLen = customLen;
    gFixture.flat.assign(customLen ? customLen : kChannels * kAnchors, 0.0f);
}

void putDetection(
    size_t anchorIdx,
    int classId,
    float cxPx,
    float cyPx,
    float wPx,
    float hPx,
    float score
) {
    gFixture.flat[0 * kAnchors + anchorIdx] = cxPx;
    gFixture.flat[1 * kAnchors + anchorIdx] = cyPx;
    gFixture.flat[2 * kAnchors + anchorIdx] = wPx;
    gFixture.flat[3 * kAnchors + anchorIdx] = hPx;
    gFixture.flat[static_cast<size_t>(4 + classId) * kAnchors + anchorIdx] = score;
}

}  // namespace

// Minimal host stubs for QNN/ORT dynamic libraries; image/IQA helpers link directly from vision_prep/yuv/iqa.
QnnGraphExecutor::~QnnGraphExecutor() = default;
bool QnnGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&, const std::string&) {
    return false;
}
bool QnnGraphExecutor::getGraphIoMeta(const std::string&, QnnGraphIoMeta&) const {
    return false;
}
bool QnnGraphExecutor::infer(
    const std::string&, const float* const*, const size_t*, size_t, std::vector<std::vector<float>>&
) {
    return false;
}

OrtGraphExecutor::~OrtGraphExecutor() = default;
bool OrtGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&) {
    return true;
}
bool OrtGraphExecutor::getInputMetas(const std::string&, std::vector<OrtTensorMeta>& out) const {
    OrtTensorMeta meta;
    meta.name = "images";
    meta.shape = {1, 3, kImgsz, kImgsz};
    meta.dtype = OrtDataType::Float;
    out = {meta};
    return true;
}
bool OrtGraphExecutor::infer(
    const std::string&, const std::vector<OrtTensorInput>& inputs, std::vector<OrtTensorOutput>& outputs
) {
    if (inputs.empty() || inputs[0].numFloats != static_cast<size_t>(kImgsz) * kImgsz * 3) return false;
    OrtTensorOutput out;
    out.name = "output0";
    out.shape = {1, static_cast<int64_t>(kChannels), static_cast<int64_t>(kAnchors)};
    out.data = gFixture.flat;
    if (gFixture.overrideLen > 0) {
        out.shape = {1, static_cast<int64_t>(kChannels), 1};
    }
    outputs = {std::move(out)};
    return true;
}

}  // namespace va_native

int main() {
    using namespace va_native;

    YoloDetector detector;
    QnnGraphExecutor qnn;
    OrtGraphExecutor ort;
    std::vector<uint8_t> rgb(static_cast<size_t>(1280) * 960 * 3, 128u);

    std::vector<float> thresholds(kNumClasses, 0.25f);
    thresholds[0] = 0.3593f;    // Person
    thresholds[251] = 0.25f;    // Key (non-COCO assistive highlight)
    thresholds[364] = 0.25f;    // Table Tennis (last class index)

    // 1. Row-major [1, 369, 8400] decode + 365 per-class thresholds + class-aware NMS + letterbox unproject.
    resetFixture();
    // Anchor 10: Person (class 0) above calibrated threshold (0.3593) -> KEEP
    putDetection(10, 0, 320.0f, 320.0f, 160.0f, 120.0f, 0.72f);
    // Anchor 11: Duplicate overlapping Person with lower score -> SUPPRESS by class-aware NMS
    putDetection(11, 0, 322.0f, 321.0f, 160.0f, 120.0f, 0.55f);
    // Anchor 12: Person below class-0 threshold (0.30 < 0.3593, even though > 0.25!) -> REJECT
    putDetection(12, 0, 120.0f, 150.0f, 60.0f, 60.0f, 0.30f);
    // Anchor 4200: Key (class 251) overlapping same box as Person, score 0.41 >= 0.25 -> KEEP (distinct class)
    putDetection(4200, 251, 320.0f, 320.0f, 160.0f, 120.0f, 0.41f);
    // Anchor 8399: Table Tennis (class 364) score 0.63 >= 0.25 -> KEEP at last anchor & last channel
    // Original 1280x960 -> letterboxed to 640x480 with gain=0.5, padT=80 -> y in [80, 560]
    putDetection(8399, 364, 480.0f, 440.0f, 160.0f, 120.0f, 0.63f);

    bool ok = false;
    const auto boxes = detector.detect(
        qnn, ort, "yoloe_test", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, kNumClasses, 0.25f, 0.45f, 100, &ok, thresholds
    );
    assert(ok);
    assert(boxes.size() == 3);
    assert(boxes[0].classId == 0 && std::fabs(boxes[0].score - 0.72f) < 1e-5f);
    assert(boxes[1].classId == 364 && std::fabs(boxes[1].score - 0.63f) < 1e-5f);
    assert(boxes[2].classId == 251 && std::fabs(boxes[2].score - 0.41f) < 1e-5f);
    // Verify letterbox inverse mapping for anchor 8399: x=[400,560]/0.5/1280 = [0.625, 0.875], y=[(380-80)/0.5/960, (500-80)/0.5/960] = [0.625, 0.875]
    assert(std::fabs(boxes[1].x1Norm - 0.625f) < 1e-4f);
    assert(std::fabs(boxes[1].y1Norm - 0.625f) < 1e-4f);
    assert(std::fabs(boxes[1].x2Norm - 0.875f) < 1e-4f);
    assert(std::fabs(boxes[1].y2Norm - 0.875f) < 1e-4f);

    // 2. Mismatched 80-class model vs 365-class expectation -> inferSucceeded = false
    ok = true;
    const auto wrongClasses = detector.detect(
        qnn, ort, "yoloe_wrong", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, 80, 0.25f, 0.45f, 100, &ok
    );
    assert(!ok && wrongClasses.empty());

    // 3. Non-finite logit / coordinate -> reject safely with inferSucceeded = false
    resetFixture();
    putDetection(5, 251, 320.0f, 320.0f, 100.0f, 100.0f, std::numeric_limits<float>::quiet_NaN());
    ok = true;
    const auto nanOut = detector.detect(
        qnn, ort, "yoloe_nan", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, kNumClasses, 0.25f, 0.45f, 100, &ok, thresholds
    );
    assert(!ok && nanOut.empty());

    // 4. Malformed anchor count -> reject safely
    resetFixture(kChannels);
    ok = true;
    const auto badShape = detector.detect(
        qnn, ort, "yoloe_shape", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, kNumClasses, 0.25f, 0.45f, 100, &ok, thresholds
    );
    assert(!ok && badShape.empty());

    // 5a. Spread-out unknown candidates with empty res.boxes clear candidateRoiBox for full-frame VLM fallback.
    resetFixture();
    // Large distant-exempt proposals spanning top-left to bottom-right (union area > 0.65), below gateMinScore=0.80.
    putDetection(10, 10, 80.0f, 140.0f, 140.0f, 140.0f, 0.45f);
    putDetection(20, 20, 560.0f, 460.0f, 140.0f, 140.0f, 0.35f);
    const auto spreadSignRes = detector.detectSignsWithRoiZoom(
        qnn, ort, "sign_spread_fallback", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, kNumClasses, 0.25f, 0.45f, 100,
        0.15f, {}, 0.80f
    );
    assert(spreadSignRes.inferSucceeded);
    assert(spreadSignRes.boxes.empty());
    assert(!spreadSignRes.hasCandidateRoiBox);

    // 5b. Mixed case (!res.boxes.empty()) with spread-out unknown candidates falls back to top-score U crop.
    resetFixture();
    putDetection(5, 5, 320.0f, 320.0f, 80.0f, 80.0f, 0.92f);
    putDetection(10, 10, 80.0f, 140.0f, 140.0f, 140.0f, 0.45f);
    putDetection(20, 20, 560.0f, 460.0f, 140.0f, 140.0f, 0.35f);
    const auto mixedSignRes = detector.detectSignsWithRoiZoom(
        qnn, ort, "sign_mixed_fallback", "detector.onnx", "libonnxruntime.so", "",
        rgb.data(), 1280, 960, kImgsz, kNumClasses, 0.25f, 0.45f, 100,
        0.15f, {}, 0.80f
    );
    assert(mixedSignRes.inferSucceeded);
    assert(mixedSignRes.boxes.size() == 1 && mixedSignRes.boxes[0].classId == 5);
    assert(mixedSignRes.hasCandidateRoiBox);
    assert(!mixedSignRes.candidateIsUnionCluster);
    assert(mixedSignRes.candidateRoiX1Norm < 0.05f && mixedSignRes.candidateRoiX2Norm < 0.30f);

    std::cout << "yoloe365_contract: decode=ok per_class_thresholds=365 nms=ok letterbox=ok guards=ok sign_fallback=ok\n";
    return 0;
}
