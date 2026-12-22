// Float-for-float oracle for the banknote input. No model, camera or network required.
#include "image/note_tensor.h"
#include "image/vision_prep.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "vision/yolo_detector.cpp"
#include "vision/vnd_banknote_fusion.cpp"
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstring>
#include <iostream>
#include <random>
#include <vector>

namespace {
int gYoloCall = 0;
float gYoloPass1Score = 0.12f;
bool gFusionMockMode = false;
bool gQnnNhwcMode = false;
float gObservedDetPixel0Ch0 = -1.f;
float gObservedDetPixel0Ch1 = -1.f;
float gObservedClsPixel0Ch0 = -1.f;
float gObservedClsPixel0Ch1 = -1.f;
int gClsCalls = 0;
struct MockSignAnchor {
    int cls;
    float score;
    float cx;
    float cy;
    float w;
    float h;
};
int gSignMockNumClasses = 0;
std::vector<MockSignAnchor> gSignMockAnchors;
}

namespace va_native {
QnnGraphExecutor::~QnnGraphExecutor() = default;
bool QnnGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&, const std::string&) { return gQnnNhwcMode; }
bool QnnGraphExecutor::getGraphIoMeta(const std::string& key, QnnGraphIoMeta& out) const {
    if (!gQnnNhwcMode) return false;
    if (key == "vnd_classifier") {
        out.inputShapes = {{1u, 224u, 224u, 3u}};
        return true;
    }
    out.inputShapes = {{1u, 640u, 640u, 3u}};
    return true;
}
bool QnnGraphExecutor::infer(
    const std::string& key,
    const float* const* inputs,
    const size_t* inputFloats,
    size_t inputCount,
    std::vector<std::vector<float>>& outputs
) {
    if (!gQnnNhwcMode || inputCount < 1 || !inputs || !inputs[0] || !inputFloats || inputFloats[0] < 2) return false;
    if (key == "vnd_detector") {
        gObservedDetPixel0Ch0 = inputs[0][0];
        gObservedDetPixel0Ch1 = inputs[0][1];
        constexpr int kClasses = 9;
        constexpr int kAnchors = 8400;
        std::vector<float> t(static_cast<size_t>((kClasses + 4) * kAnchors), 0.0f);
        t[0 * kAnchors + 0] = 320.0f;
        t[1 * kAnchors + 0] = 320.0f;
        t[2 * kAnchors + 0] = 256.0f;
        t[3 * kAnchors + 0] = 144.0f;
        t[(4 + 3) * kAnchors + 0] = 0.85f;
        outputs = {std::move(t)};
        return true;
    }
    if (key == "vnd_classifier") {
        gObservedClsPixel0Ch0 = inputs[0][0];
        gObservedClsPixel0Ch1 = inputs[0][1];
        outputs = {std::vector<float>(9u, 0.1f)};
        outputs[0][3] = 4.0f;
        return true;
    }
    return false;
}
OrtGraphExecutor::~OrtGraphExecutor() = default;
bool OrtGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&) { return true; }
bool OrtGraphExecutor::getInputMetas(const std::string&, std::vector<OrtTensorMeta>& out) const {
    out.clear();
    return true;
}
bool OrtGraphExecutor::infer(const std::string& key, const std::vector<OrtTensorInput>&, std::vector<OrtTensorOutput>& outputs) {
    if (gFusionMockMode) {
        if (key == "vnd_detector") {
            constexpr int kClasses = 9;
            constexpr int kAnchors = 8400; // imgsz=640 -> grid=20 -> 20*20*21
            OrtTensorOutput t;
            t.name = "output0";
            t.shape = {1, kClasses + 4, kAnchors};
            t.data.assign(static_cast<size_t>((kClasses + 4) * kAnchors), 0.0f);
            // Anchor 0: degenerate 2x2 px (< 4px) box inside 640x480 frame
            t.data[0 * kAnchors + 0] = 64.0f;
            t.data[1 * kAnchors + 0] = 120.0f;
            t.data[2 * kAnchors + 0] = 2.0f;
            t.data[3 * kAnchors + 0] = 2.0f;
            t.data[(4 + 0) * kAnchors + 0] = 0.95f;
            // Anchor 1: valid 256x144 px banknote box
            t.data[0 * kAnchors + 1] = 320.0f;
            t.data[1 * kAnchors + 1] = 320.0f;
            t.data[2 * kAnchors + 1] = 256.0f;
            t.data[3 * kAnchors + 1] = 144.0f;
            t.data[(4 + 3) * kAnchors + 1] = 0.85f;
            outputs = {std::move(t)};
            return true;
        }
        if (key == "vnd_classifier") {
            ++gClsCalls;
            OrtTensorOutput t;
            t.name = "logits";
            t.shape = {1, 9};
            t.data.assign(9u, 0.0f);
            t.data[3] = 6.0f;
            outputs = {std::move(t)};
            return true;
        }
        return false;
    }
    ++gYoloCall;
    if (gSignMockNumClasses > 0) {
        constexpr int kAnchors = 21;
        OrtTensorOutput t;
        t.name = "output0";
        t.shape = {1, gSignMockNumClasses + 4, kAnchors};
        t.data.assign(static_cast<size_t>((gSignMockNumClasses + 4) * kAnchors), 0.0f);
        if (gYoloCall == 1) {
            const size_t n = std::min(gSignMockAnchors.size(), static_cast<size_t>(kAnchors));
            for (size_t i = 0; i < n; ++i) {
                const auto& m = gSignMockAnchors[i];
                t.data[0 * kAnchors + i] = m.cx;
                t.data[1 * kAnchors + i] = m.cy;
                t.data[2 * kAnchors + i] = m.w;
                t.data[3 * kAnchors + i] = m.h;
                t.data[static_cast<size_t>(4 + m.cls) * kAnchors + i] = m.score;
            }
        }
        outputs = {std::move(t)};
        return true;
    }
    constexpr int kClasses = 2;
    constexpr int kAnchors = 21; // imgsz=32 -> grid=1 -> 16+4+1 = 21
    OrtTensorOutput t;
    t.name = "output0";
    t.shape = {1, kClasses + 4, kAnchors};
    t.data.assign(static_cast<size_t>((kClasses + 4) * kAnchors), 0.0f);
    if (gYoloCall == 1) {
        t.data[0 * kAnchors + 0] = 16.0f;
        t.data[1 * kAnchors + 0] = 16.0f;
        t.data[2 * kAnchors + 0] = 3.0f;
        t.data[3 * kAnchors + 0] = 3.0f;
        t.data[4 * kAnchors + 0] = gYoloPass1Score;
    } else {
        t.data[0 * kAnchors + 0] = 16.0f;
        t.data[1 * kAnchors + 0] = 16.0f;
        t.data[2 * kAnchors + 0] = 20.0f;
        t.data[3 * kAnchors + 0] = 20.0f;
        t.data[4 * kAnchors + 0] = 0.80f;
    }
    outputs = {std::move(t)};
    return true;
}
}  // namespace va_native

using namespace va_native;
using Clock = std::chrono::steady_clock;
using Bytes = std::vector<uint8_t>;
using Tensor = std::vector<float>;

namespace {
constexpr int width = 1920;
constexpr int height = 1920;
struct Box {
    int x, y, w, h;
    bool portrait() const {return h > 1.05f * w;}
};

// Independent reconstruction of the original crop, optional rotation, resize and normalization.
Tensor oracle(const Bytes& frame, Box b, bool planar) {
    Bytes crop(3 * b.w * b.h);
    for (int y = 0; y < b.h; ++y) {
        std::memcpy(crop.data() + 3*y*b.w, frame.data() + 3*((y+b.y)*width+b.x), 3*b.w);
    }
    Bytes transformed;
    const uint8_t* pixels = crop.data();
    int cols = b.w, rows = b.h;
    if (b.portrait()) {
        transformed.resize(crop.size());
        cols = b.h;
        rows = b.w;
        for (int y = 0; y < rows; ++y)
            for (int x = 0; x < cols; ++x)
                for (int c = 0; c < 3; ++c)
                    transformed[(y*cols+x)*3+c] = crop[(x*b.w+(b.w-1-y))*3+c];
        pixels = transformed.data();
    }
    Bytes resized(3*224*224);
    resizeRgbBilinear(pixels,cols,rows,224,224,resized.data());
    Tensor result(resized.size());
    constexpr float mean[] = {.485f, .456f, .406f}, sd[] = {.229f, .224f, .225f};
    for (int i=0; i<224*224; ++i)
        for (int c=0; c<3; ++c)
            result[planar ? c*224*224+i : 3*i+c] = (resized[i*3+c]/255.0f-mean[c])/sd[c];
    return result;
}

int64_t micros(Clock::time_point start) {
    return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - start).count();
}
int64_t percentile(std::vector<int64_t> values, int p) {
    std::sort(values.begin(),values.end());
    return values[(values.size()*p+99)/100-1];
}
}

int main() {
    std::mt19937 rng(720412);
    Bytes bytes(width*height*3);
    for (auto& pixel : bytes) pixel = static_cast<uint8_t>(rng());
    static_assert(kNoteElements == 3*224*224);
    Tensor actual(kNoteElements, -9.f);
    auto test = [&](Box b, bool planar) {
        return packNoteTensor(bytes.data(),width,height,b.x,b.y,b.w,b.h,planar,actual.data(),actual.size());
    };
    for (Box b : {Box{-1,0,4,4}, {0,-1,5,5}, {0,0,0,4}, {5,5,20,0}, {0,0,2000,40}, {100,100,3,1850}}) {
        assert(!test(b,true));
    }
    assert(!packNoteTensor(bytes.data(),width,height,0,0,4,4,true,actual.data(),actual.size()-1));
    assert(!packNoteTensor(nullptr,width,height,0,0,4,4,true,actual.data(),actual.size()));
    assert(std::all_of(actual.begin(),actual.end(),[](float v){return v == -9.f;}));

    const std::vector<Box> probes{
        {0,0,4,4}, {1840,1836,80,84}, {0,0,80,85}, {187,33,224,224},
        {133,457,110,237}, {4,9,370,160}, {12,10,510,960},
        {10,0,1080,1920}, {0,475,1920,1080}, {0,0,1920,1920}};
    std::vector<Box> fixtures = probes;
    for (int k=0; k<246; ++k) {
        const int w=4+static_cast<int>(rng()%805);
        const int h=4+static_cast<int>(rng()%901);
        fixtures.push_back({static_cast<int>(rng()%(width-w+1)),static_cast<int>(rng()%(height-h+1)),w,h});
    }
    for (Box b:fixtures) for (bool planar:{true,false}) {
        Tensor expected=oracle(bytes,b,planar);
        assert(test(b,planar));
        if (std::memcmp(expected.data(),actual.data(),actual.size()*sizeof(float))!=0) {
            std::cerr << "mismatch " << b.x << ' ' << b.y << ' ' << b.w << ' ' << b.h << ' ' << planar << '\n';
            return 2;
        }
    }
    // #R4: Content-ROI sharpness exclusion ignores uniform padded borders outside ROI
    Bytes letterboxed(64 * 64 * 3, 0);
    for (int y = 16; y < 48; ++y) {
        for (int x = 16; x < 48; ++x) {
            const uint8_t v = ((x + y) % 2 == 0) ? 200u : 60u;
            const size_t idx = static_cast<size_t>(y * 64 + x) * 3u;
            letterboxed[idx] = v;
            letterboxed[idx + 1] = v;
            letterboxed[idx + 2] = v;
        }
    }
    const IqaMetrics fullMetrics = evaluate8x8TilesRgb(letterboxed.data(), 64, 64, 42.0f, 248);
    assert(fullMetrics.darkTileRatio > 0.70f);
    IqaConfig roiCfg;
    roiCfg.roiX0 = 16;
    roiCfg.roiY0 = 16;
    roiCfg.roiX1 = 48;
    roiCfg.roiY1 = 48;
    const IqaMetrics roiMetrics = evaluate8x8TilesRgbWithConfig(letterboxed.data(), 64, 64, roiCfg);
    assert(roiMetrics.darkTileRatio == 0.0f);
    assert(roiMetrics.meanLuma > 100.0f);
    assert(roiMetrics.laplacianP90 > 20.0f);
    assert(roiMetrics.occludedClusterRatio == 0.0f);

    // Gate 2 regression: exact-threshold proposal score == pass1FloorMin (0.12f) triggers ROI zoom and returns 1 box
    {
        QnnGraphExecutor qnn;
        OrtGraphExecutor ort;
        YoloDetector yolo;
        SignGateConfig gateCfg;
        std::vector<uint8_t> signRgb(800u * 800u * 3u, 128u);

        gYoloCall = 0;
        gYoloPass1Score = gateCfg.pass1FloorMin; // 0.12f exact boundary
        const SignDetectResult exactRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 2, 0.25f, 0.45f, 10,
            0.0f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(exactRes.inferSucceeded);
        assert(gYoloCall == 2);
        assert(exactRes.boxes.size() == 1);
        assert(!exactRes.hasCandidateRoiBox);
        assert(exactRes.boxes[0].classId == 0);
        assert(std::fabs(exactRes.boxes[0].score - 0.80f) < 1e-4f);

        gYoloCall = 0;
        gYoloPass1Score = gateCfg.pass1FloorMin - 0.001f;
        const SignDetectResult belowRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 2, 0.25f, 0.45f, 10,
            0.0f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(belowRes.inferSucceeded);
        assert(gYoloCall == 1);
        assert(belowRes.boxes.empty());
        assert(!belowRes.hasCandidateRoiBox);

        // OOD-rejected sign candidate surfaces normalized candidateRoiBox when boxes is empty
        gYoloCall = 0;
        gYoloPass1Score = 0.30f;
        const SignDetectResult oodRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 2, 0.25f, 0.45f, 10,
            0.90f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(oodRes.inferSucceeded);
        assert(oodRes.hadAmbiguousMargin);
        assert(oodRes.boxes.empty());
        assert(oodRes.hasCandidateRoiBox);
        assert(oodRes.candidateRoiX1Norm >= 0.0f && oodRes.candidateRoiX1Norm < oodRes.candidateRoiX2Norm);
        assert(oodRes.candidateRoiX2Norm <= 1.0f);
        assert(oodRes.candidateRoiY1Norm >= 0.0f && oodRes.candidateRoiY1Norm < oodRes.candidateRoiY2Norm);
        assert(oodRes.candidateRoiY2Norm <= 1.0f);

        // Multi-ROI union and weak-noise blank-leak guards:
        // (a) Clustered multi-sign candidates (unionArea <= 0.65f) yield tight union box
        gYoloCall = 0;
        gSignMockNumClasses = 56;
        gSignMockAnchors = {
            {0, 0.55f, 12.0f, 10.0f, 4.0f, 4.0f},
            {1, 0.52f, 13.0f, 16.0f, 4.0f, 4.0f},
        };
        const SignDetectResult clusterRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 56, 0.25f, 0.45f, 10,
            0.90f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(clusterRes.inferSucceeded && clusterRes.hadAmbiguousMargin && clusterRes.boxes.empty());
        assert(clusterRes.hasCandidateRoiBox && clusterRes.candidateIsUnionCluster);
        assert(clusterRes.candidateRoiX1Norm <= 0.32f && clusterRes.candidateRoiX2Norm >= 0.46f);
        assert(clusterRes.candidateRoiY1Norm <= 0.26f && clusterRes.candidateRoiY2Norm >= 0.55f);

        // (b) Spread-out candidates (unionArea > 0.65f) clear candidateRoiBox for full-frame VLM fallback
        gYoloCall = 0;
        gSignMockAnchors = {
            {0, 0.55f, 3.0f, 3.0f, 4.0f, 4.0f},
            {1, 0.52f, 29.0f, 29.0f, 4.0f, 4.0f},
        };
        const SignDetectResult spreadRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 56, 0.25f, 0.45f, 10,
            0.90f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(spreadRes.inferSucceeded && spreadRes.hadAmbiguousMargin && spreadRes.boxes.empty());
        assert(!spreadRes.hasCandidateRoiBox);

        // (c) Traffic light classes 54/55 and weak noise < max(pass1FloorMin, 0.25f) never populate candidateRoiBox
        gYoloCall = 0;
        gSignMockAnchors = {
            {54, 0.60f, 16.0f, 16.0f, 6.0f, 6.0f},
            {55, 0.58f, 18.0f, 18.0f, 6.0f, 6.0f},
            {0, 0.20f, 8.0f, 8.0f, 4.0f, 4.0f},
        };
        const SignDetectResult filteredRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 56, 0.05f, 0.45f, 10,
            0.90f, {}, 0.0f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(filteredRes.inferSucceeded && filteredRes.boxes.empty());
        assert(!filteredRes.hasCandidateRoiBox);

        // (d) #125A Case 4 Mixed (K != empty && U != empty): overlapping competing box on K excluded (IoU >= 0.30),
        //     separate threshold/OOD-rejected candidate >= 0.25f survives into candidateRoiBox!
        gYoloCall = 0;
        gSignMockAnchors = {
            {0, 0.85f, 6.0f, 8.0f, 4.0f, 4.0f},   // K: left [0.125..0.25, 0.1875..0.3125]
            {1, 0.40f, 6.1f, 8.1f, 4.0f, 4.0f},   // overlaps K (IoU > 0.30) -> must NOT trigger U
            {2, 0.42f, 22.0f, 12.0f, 4.0f, 4.0f}, // U: right [0.625..0.75, 0.3125..0.4375]
        };
        const SignDetectResult mixedRes = yolo.detectSignsWithRoiZoom(
            qnn, ort, "sign_det", "sign.onnx", "libonnxruntime.so", "",
            signRgb.data(), 800, 800, 32, 56, 0.25f, 0.45f, 10,
            0.20f, {}, 0.50f,
            std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::quiet_NaN(),
            gateCfg
        );
        assert(mixedRes.inferSucceeded);
        assert(mixedRes.boxes.size() == 1 && mixedRes.boxes[0].classId == 0);
        assert(mixedRes.hasCandidateRoiBox && !mixedRes.candidateIsUnionCluster);
        assert(mixedRes.candidateRoiX1Norm >= 0.62f && mixedRes.candidateRoiX2Norm <= 0.76f);

        gSignMockNumClasses = 0;
        gSignMockAnchors.clear();
    }

    // #AUDIT-APP-4: Degenerate < 4px box inside filteredBoxes is skipped cleanly while valid banknote succeeds
    {
        gFusionMockMode = true;
        gClsCalls = 0;
        QnnGraphExecutor qnn;
        OrtGraphExecutor ort;
        YoloDetector yolo;
        VndBanknoteFusion fusion;
        FusionTrace trace{};
        bool inferOk = false;
        std::vector<uint8_t> frame640x480(640u * 480u * 3u, 140u);
        const auto res = fusion.run(
            yolo, qnn, ort, "det.onnx", "cls.onnx", "libonnxruntime.so", "",
            frame640x480.data(), 640, 480, 0.30f, 0.45f, 0.58f, 10, 9, trace, &inferOk
        );
        gFusionMockMode = false;
        assert(inferOk);
        assert(trace.detectorOk);
        assert(!trace.invalidOutput);
        assert(gClsCalls == 1);
        assert(trace.classified == 1);
        assert(res.size() == 1);
        assert(res[0].detClassIdx == 3);
    }

    // QNN branches inspect getGraphIoMeta() and use NHWC layout when shape[3] == 3.
    {
        gQnnNhwcMode = true;
        gObservedDetPixel0Ch0 = gObservedDetPixel0Ch1 = -1.f;
        gObservedClsPixel0Ch0 = gObservedClsPixel0Ch1 = -1.f;
        QnnGraphExecutor qnn;
        OrtGraphExecutor ort;
        YoloDetector yolo;
        VndBanknoteFusion fusion;
        FusionTrace trace{};
        bool inferOk = false;
        // Pure red (R=255, G=0, B=0) 640x640 frame: NHWC pixel[0] is (R_norm, G_norm), NCHW pixel[0] is (R_norm, R_norm)!
        std::vector<uint8_t> redFrame(640u * 640u * 3u, 0u);
        for (size_t i = 0; i < 640u * 640u; ++i) redFrame[i * 3u] = 255u;
        const auto res = fusion.run(
            yolo, qnn, ort, "det.bin", "cls.bin", "libQnnHtp.so", "libQnnSystem.so",
            redFrame.data(), 640, 640, 0.30f, 0.45f, 0.58f, 10, 9, trace, &inferOk
        );
        gQnnNhwcMode = false;
        assert(inferOk && res.size() == 1);
        assert(gObservedDetPixel0Ch0 > 0.9f && gObservedDetPixel0Ch1 == 0.0f);
        assert(gObservedClsPixel0Ch0 > 0.0f && gObservedClsPixel0Ch1 < 0.0f);
    }

    // #IQA-1..#IQA-5: 1600x1200 ISP-smoothed synthetic scenes pass cleanly while unusable scenes reject
    {
        constexpr int kW = 1600;
        constexpr int kH = 1200;
        IqaConfig iqaCfg{};
        auto fillSolid = [&](uint8_t r, uint8_t g, uint8_t b) {
            Bytes buf(static_cast<size_t>(kW) * kH * 3u);
            for (size_t i = 0; i < static_cast<size_t>(kW) * kH; ++i) {
                buf[i * 3u] = r;
                buf[i * 3u + 1u] = g;
                buf[i * 3u + 2u] = b;
            }
            return buf;
        };
        auto drawRect = [&](Bytes& buf, int x0, int y0, int x1, int y1, uint8_t r, uint8_t g, uint8_t b) {
            for (int y = std::max(0, y0); y < std::min(kH, y1); ++y) {
                for (int x = std::max(0, x0); x < std::min(kW, x1); ++x) {
                    const size_t idx = (static_cast<size_t>(y) * kW + x) * 3u;
                    buf[idx] = r;
                    buf[idx + 1u] = g;
                    buf[idx + 2u] = b;
                }
            }
        };
        auto smoothBox3 = [&](const Bytes& src) {
            Bytes dst(src.size(), 0);
            for (int y = 0; y < kH; ++y) {
                for (int x = 0; x < kW; ++x) {
                    int sr = 0, sg = 0, sb = 0, cnt = 0;
                    for (int dy = -1; dy <= 1; ++dy) {
                        const int yy = std::clamp(y + dy, 0, kH - 1);
                        for (int dx = -1; dx <= 1; ++dx) {
                            const int xx = std::clamp(x + dx, 0, kW - 1);
                            const size_t sIdx = (static_cast<size_t>(yy) * kW + xx) * 3u;
                            sr += src[sIdx];
                            sg += src[sIdx + 1u];
                            sb += src[sIdx + 2u];
                            ++cnt;
                        }
                    }
                    const size_t dIdx = (static_cast<size_t>(y) * kW + x) * 3u;
                    dst[dIdx] = static_cast<uint8_t>(sr / cnt);
                    dst[dIdx + 1u] = static_cast<uint8_t>(sg / cnt);
                    dst[dIdx + 2u] = static_cast<uint8_t>(sb / cnt);
                }
            }
            return dst;
        };

        // (a) White A4 paper with crisp ISP-smoothed black text -> passes OCR (>= 3.5f, luma <= 248)
        {
            Bytes a4 = fillSolid(243u, 243u, 241u);
            for (int row = 220; row < 980; row += 42) {
                for (int col = 220; col < 1360; col += 28) {
                    drawRect(a4, col, row, col + 14, row + 10, 28u, 28u, 30u);
                }
            }
            const Bytes ispA4 = smoothBox3(a4);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(ispA4.data(), kW, kH, iqaCfg);
            assert(m.meanLuma >= 14.0f && m.meanLuma <= 248.0f);
            assert(m.occludedClusterRatio < 0.70f);
            assert(m.laplacianP90 >= 3.5f);
        }

        // (b) Smooth 200.000d polymer banknote on desk -> passes Currency (>= 2.2f)
        {
            Bytes note = fillSolid(116u, 112u, 108u);
            drawRect(note, 260, 260, 1340, 940, 186u, 134u, 118u);
            for (int row = 310; row < 890; row += 44) {
                for (int col = 310; col < 1290; col += 48) {
                    drawRect(note, col, row, col + 20, row + 14, 118u, 72u, 62u);
                }
            }
            const Bytes ispNote = smoothBox3(note);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(ispNote.data(), kW, kH, iqaCfg);
            assert(m.meanLuma >= 14.0f && m.meanLuma <= 248.0f);
            assert(m.occludedClusterRatio < 0.70f);
            assert(m.laplacianP90 >= 2.2f);
        }

        // (c) Mid-light indoor room -> passes Scene / VQA (>= 2.2f)
        {
            Bytes room = fillSolid(122u, 118u, 114u);
            for (int row = 160; row < 1040; row += 64) {
                for (int col = 160; col < 1440; col += 72) {
                    drawRect(room, col, row, col + 28, row + 20, 74u, 64u, 56u);
                }
            }
            const Bytes ispRoom = smoothBox3(room);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(ispRoom.data(), kW, kH, iqaCfg);
            assert(m.meanLuma >= 14.0f && m.meanLuma <= 248.0f);
            assert(m.occludedClusterRatio < 0.70f);
            assert(m.laplacianP90 >= 2.2f);
        }

        // (d) Bright sky with crisp traffic sign -> passes Traffic Sign (>= 2.2f, luma <= 248)
        {
            Bytes sky = fillSolid(222u, 234u, 246u);
            for (int row = 220; row < 980; row += 68) {
                for (int col = 240; col < 1360; col += 74) {
                    drawRect(sky, col, row, col + 30, row + 24, 198u, 42u, 42u);
                    drawRect(sky, col + 6, row + 6, col + 24, row + 18, 242u, 242u, 242u);
                }
            }
            const Bytes ispSign = smoothBox3(sky);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(ispSign.data(), kW, kH, iqaCfg);
            assert(m.meanLuma >= 14.0f && m.meanLuma <= 248.0f);
            assert(m.occludedClusterRatio < 0.70f);
            assert(m.laplacianP90 >= 2.2f);
        }

        // Unusable (a): Full finger occlusion (red glow, low detail) -> occludedClusterRatio >= 0.70 & lap < 2.0
        {
            const Bytes finger = fillSolid(160u, 74u, 68u);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(finger.data(), kW, kH, iqaCfg);
            assert(m.occludedClusterRatio >= 0.70f);
            assert(m.laplacianP90 < 2.0f);
        }

        // Unusable (b): Pitch-dark -> meanLuma < 14 and darkTileRatio > 0.85
        {
            const Bytes dark = fillSolid(6u, 6u, 6u);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(dark.data(), kW, kH, iqaCfg);
            assert(m.meanLuma < 14.0f);
            assert(m.darkTileRatio > 0.85f);
        }

        // Unusable (c): Extreme blow-out -> meanLuma > 248
        {
            const Bytes blown = fillSolid(252u, 252u, 252u);
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(blown.data(), kW, kH, iqaCfg);
            assert(m.meanLuma > 248.0f);
        }

        // Unusable (d): Extreme blur (flat ultra-soft shading) -> laplacianP90 <= 2.2
        {
            Bytes blurry(static_cast<size_t>(kW) * kH * 3u);
            for (int y = 0; y < kH; ++y) {
                const uint8_t v = static_cast<uint8_t>(100 + (y / 40));
                for (int x = 0; x < kW; ++x) {
                    const size_t idx = (static_cast<size_t>(y) * kW + x) * 3u;
                    blurry[idx] = v;
                    blurry[idx + 1u] = v;
                    blurry[idx + 2u] = v;
                }
            }
            const IqaMetrics m = evaluate8x8TilesRgbWithConfig(blurry.data(), kW, kH, iqaCfg);
            assert(m.meanLuma >= 14.0f && m.meanLuma <= 248.0f);
            assert(m.laplacianP90 <= 2.2f);
        }
    }

    std::cout << "width\theight\trotated\tn_pairs\tbefore_p50_us\tafter_p50_us\tbefore_p95_us\tafter_p95_us\tremoved_rgb_bytes\tchecked_tensors\tfloat_count\n";
    for (Box b:probes) {
        std::vector<int64_t> before,after;
        for (int i=-4; i<41; ++i) {
            Tensor baseline;
            auto original = [&] {
                auto start=Clock::now();
                baseline = oracle(bytes,b,true);
                if (i>=0) before.push_back(micros(start));
            };
            auto optimized = [&] {
                auto start=Clock::now();
                const bool ok=test(b,true);
                if (i>=0) after.push_back(micros(start));
                assert(ok);
            };
            if (i%2==0) {original();optimized();} else {optimized();original();}
            assert(baseline==actual);
        }
        std::cout << b.w << '\t' << b.h << '\t' << b.portrait() << '\t' << before.size()
                  << '\t' << percentile(before,50) << '\t' << percentile(after,50)
                  << '\t' << percentile(before,95) << '\t' << percentile(after,95)
                  << '\t' << 3*b.w*b.h*(1+static_cast<int>(b.portrait())) + kNoteElements
                  << '\t' << 2*fixtures.size() << '\t' << 2*fixtures.size()*kNoteElements << '\n';
    }

    // Letterboxed 16:9 dark frame at 512x512 enhances ONLY ROI pixels while keeping border == 128
    {
        Bytes src169(640u * 360u * 3u);
        for (size_t i = 0; i < 640u * 360u; ++i) {
            const uint8_t v = (i % 2u == 0u) ? 95u : 45u;
            src169[i * 3u + 0u] = v;
            src169[i * 3u + 1u] = v;
            src169[i * 3u + 2u] = v;
        }
        Bytes letterbox(512u * 512u * 3u, 0u);
        resizeRgbLetterbox(src169.data(), 640, 360, 512, 512, letterbox.data(), 128u);
        uint8_t roiMinBefore = 255u;
        for (int y = 112; y < 400; ++y) {
            for (int x = 0; x < 512; ++x) {
                roiMinBefore = std::min(roiMinBefore, letterbox[(static_cast<size_t>(y) * 512u + x) * 3u]);
            }
        }
        enhanceRgbRegionForTask(letterbox.data(), 512, 512, 0, 112, 512, 288, FrameEnhanceMode::OcrContrastLift);
        for (int y = 0; y < 112; ++y) {
            for (int x = 0; x < 512; ++x) {
                const size_t idx = (static_cast<size_t>(y) * 512u + x) * 3u;
                assert(letterbox[idx] == 128u && letterbox[idx + 1u] == 128u && letterbox[idx + 2u] == 128u);
            }
        }
        for (int y = 400; y < 512; ++y) {
            for (int x = 0; x < 512; ++x) {
                const size_t idx = (static_cast<size_t>(y) * 512u + x) * 3u;
                assert(letterbox[idx] == 128u && letterbox[idx + 1u] == 128u && letterbox[idx + 2u] == 128u);
            }
        }
        uint8_t roiMinAfter = 255u;
        for (int y = 112; y < 400; ++y) {
            for (int x = 0; x < 512; ++x) {
                roiMinAfter = std::min(roiMinAfter, letterbox[(static_cast<size_t>(y) * 512u + x) * 3u]);
            }
        }
        assert(roiMinAfter < roiMinBefore);
        releaseVisionPrepScratch();
    }

    // Pack #182: packLetterboxTensorFloat performs smooth bilinear interpolation (no nearest staircase)
    {
        const uint8_t srcGrad[2u * 2u * 3u] = {
            0u,   0u,   0u,     255u, 255u, 255u,
            0u,   0u,   0u,     255u, 255u, 255u,
        };
        std::vector<float> tensor(4u * 4u * 3u, -1.0f);
        const float mean[3] = {0.f, 0.f, 0.f};
        const float stdV[3] = {1.f, 1.f, 1.f};
        float gain = 0.f;
        int padL = 0, padT = 0;
        packLetterboxTensorFloat(srcGrad, 2, 2, 4, 4, 0u, false, 1.0f / 255.0f, mean, stdV, tensor.data(), gain, padL, padT);
        // Row 0 pixels across x=0..3 must be strictly monotonic intermediate bilinear floats (0.0 < c1 < c2 < 1.0)
        const float p0 = tensor[(0u * 4u + 0u) * 3u];
        const float p1 = tensor[(0u * 4u + 1u) * 3u];
        const float p2 = tensor[(0u * 4u + 2u) * 3u];
        const float p3 = tensor[(0u * 4u + 3u) * 3u];
        assert(p0 < p1 && p1 < p2 && p2 < p3);
        assert(p1 > 0.1f && p1 < 0.9f && p2 > 0.1f && p2 < 0.9f);
        releaseVisionPrepScratch();
    }
}
