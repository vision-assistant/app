#include "image/vision_prep.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <mutex>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace va_native {

namespace {

constexpr int kLumaWeightR = 77;   // ITU-R BT.601 fixed-point (0.299 * 256)
constexpr int kLumaWeightG = 150;  // ITU-R BT.601 fixed-point (0.587 * 256)
constexpr int kLumaWeightB = 29;   // ITU-R BT.601 fixed-point (0.114 * 256)
constexpr float kU8MaxFloat = 255.0f;

// Low-light boost: lift mid-shadows conservatively without amplifying <32 sensor noise or clipping >=75 daylight frames.
constexpr float kLowLightMinLuma = 32.0f;
constexpr float kLowLightMaxLuma = 75.0f;
constexpr float kLowLightGamma = 0.85f;

// Currency Gray-World + gentle shadow lift: bounded [0.78, 1.32] channel gains preserve VND note hue (blue 500k / red 100k).
constexpr float kWbMinAvgGray = 20.0f;
constexpr float kWbColorCastThreshold = 0.06f;
constexpr float kWbMinGain = 0.78f;
constexpr float kWbMaxGain = 1.32f;
constexpr float kCurrencyShadowMinLuma = 28.0f;
constexpr float kCurrencyShadowMaxLuma = 95.0f;
constexpr float kCurrencyShadowGamma = 0.86f;

// OCR contrast stretch: p2-p98 quantiles reject isolated glare/hot pixels; conservative stretch + gamma lift preserve paper highlights.
constexpr size_t kHistQuantileDenom = 50u;
constexpr size_t kHistHighNum = 49u;
constexpr int kOcrStretchMinSpan = 24;
constexpr int kOcrStretchMaxSpan = 195;
constexpr float kOcrTargetSpan = 235.0f;
constexpr float kOcrMaxGain = 1.45f;
constexpr float kOcrGammaMinLuma = 30.0f;
constexpr float kOcrGammaMaxLuma = 105.0f;
constexpr float kOcrShadowGamma = 0.84f;

inline uint8_t clampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

std::mutex gLetterboxMu;
std::vector<uint8_t> gLetterboxCanvas;

void applyMonoLutToRegion(
    uint8_t* rgb,
    int strideW,
    int x0,
    int y0,
    int x1,
    int y1,
    const std::array<uint8_t, 256>& lut
) {
    const size_t rowBytes = static_cast<size_t>(x1 - x0) * 3u;
    for (int y = y0; y < y1; ++y) {
        uint8_t* row = rgb + (static_cast<size_t>(y) * static_cast<size_t>(strideW) + static_cast<size_t>(x0)) * 3u;
        for (size_t i = 0; i < rowBytes; ++i) {
            row[i] = lut[row[i]];
        }
    }
}

void applyRgbLutsToRegion(
    uint8_t* rgb,
    int strideW,
    int x0,
    int y0,
    int x1,
    int y1,
    const std::array<uint8_t, 256>& lutR,
    const std::array<uint8_t, 256>& lutG,
    const std::array<uint8_t, 256>& lutB
) {
    const int spanW = x1 - x0;
    for (int y = y0; y < y1; ++y) {
        uint8_t* row = rgb + (static_cast<size_t>(y) * static_cast<size_t>(strideW) + static_cast<size_t>(x0)) * 3u;
        for (int x = 0; x < spanW; ++x) {
            const size_t off = static_cast<size_t>(x) * 3u;
            row[off] = lutR[row[off]];
            row[off + 1] = lutG[row[off + 1]];
            row[off + 2] = lutB[row[off + 2]];
        }
    }
}

void resizeRgbRegionBilinear(
    const uint8_t* srcRgb, int srcStrideW, int srcH,
    int roiX0, int roiY0, int roiW, int roiH,
    int dstStrideW, int outOffsetX, int outOffsetY, int scaledW, int scaledH,
    uint8_t* dstRgb
) {
    if (!srcRgb || !dstRgb || roiW <= 0 || roiH <= 0 || scaledW <= 0 || scaledH <= 0) return;
    const int xMax = std::min(srcStrideW - 1, roiX0 + roiW - 1);
    const int yMax = std::min(srcH - 1, roiY0 + roiH - 1);
    const float scaleX = static_cast<float>(roiW) / static_cast<float>(scaledW);
    const float scaleY = static_cast<float>(roiH) / static_cast<float>(scaledH);

    std::vector<int> x0Arr(static_cast<size_t>(scaledW));
    std::vector<int> x1Arr(static_cast<size_t>(scaledW));
    std::vector<float> wxArr(static_cast<size_t>(scaledW));
    for (int dx = 0; dx < scaledW; ++dx) {
        const float fx = static_cast<float>(roiX0) + (static_cast<float>(dx) + 0.5f) * scaleX - 0.5f;
        const int x0 = std::clamp(static_cast<int>(std::floor(fx)), roiX0, xMax);
        x0Arr[static_cast<size_t>(dx)] = x0;
        x1Arr[static_cast<size_t>(dx)] = std::min(x0 + 1, xMax);
        wxArr[static_cast<size_t>(dx)] = std::clamp(fx - static_cast<float>(x0), 0.0f, 1.0f);
    }

    for (int dy = 0; dy < scaledH; ++dy) {
        const float fy = static_cast<float>(roiY0) + (static_cast<float>(dy) + 0.5f) * scaleY - 0.5f;
        const int y0 = std::clamp(static_cast<int>(std::floor(fy)), roiY0, yMax);
        const int y1 = std::min(y0 + 1, yMax);
        const float wy = std::clamp(fy - static_cast<float>(y0), 0.0f, 1.0f);

        const uint8_t* row0 = srcRgb + static_cast<size_t>(y0) * static_cast<size_t>(srcStrideW) * 3u;
        const uint8_t* row1 = srcRgb + static_cast<size_t>(y1) * static_cast<size_t>(srcStrideW) * 3u;
        uint8_t* outRow = dstRgb + (static_cast<size_t>(dy + outOffsetY) * static_cast<size_t>(dstStrideW) + static_cast<size_t>(outOffsetX)) * 3u;

        for (int dx = 0; dx < scaledW; ++dx) {
            const int x0 = x0Arr[static_cast<size_t>(dx)] * 3;
            const int x1 = x1Arr[static_cast<size_t>(dx)] * 3;
            const float wx = wxArr[static_cast<size_t>(dx)];

            for (int c = 0; c < 3; ++c) {
                const float v00 = static_cast<float>(row0[x0 + c]);
                const float v01 = static_cast<float>(row0[x1 + c]);
                const float v10 = static_cast<float>(row1[x0 + c]);
                const float v11 = static_cast<float>(row1[x1 + c]);
                const float top = v00 + wx * (v01 - v00);
                const float bot = v10 + wx * (v11 - v10);
                outRow[dx * 3 + c] = clampU8(static_cast<int>(std::nearbyint(top + wy * (bot - top))));
            }
        }
    }
}

void resizeRgbRegionLetterbox(
    const uint8_t* srcRgb, int srcW, int srcH,
    int roiX0, int roiY0, int roiW, int roiH,
    int dstW, int dstH,
    uint8_t* dstRgb,
    uint8_t padValue
) {
    if (!srcRgb || !dstRgb || srcW <= 0 || srcH <= 0 || roiW <= 0 || roiH <= 0 || dstW <= 0 || dstH <= 0) return;
    std::fill_n(dstRgb, static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 3u, padValue);
    const float scale = std::min(
        static_cast<float>(dstW) / static_cast<float>(roiW),
        static_cast<float>(dstH) / static_cast<float>(roiH)
    );
    const int scaledW = std::max(1, std::min(dstW, static_cast<int>(std::nearbyint(roiW * scale))));
    const int scaledH = std::max(1, std::min(dstH, static_cast<int>(std::nearbyint(roiH * scale))));
    const int padX = (dstW - scaledW) / 2;
    const int padY = (dstH - scaledH) / 2;
    resizeRgbRegionBilinear(
        srcRgb, srcW, srcH,
        roiX0, roiY0, roiW, roiH,
        dstW, padX, padY, scaledW, scaledH,
        dstRgb
    );
}

}  // namespace

void resizeRgbBilinear(
    const uint8_t* srcRgb, int srcW, int srcH,
    int dstW, int dstH,
    uint8_t* dstRgb
) {
    resizeRgbRegionBilinear(srcRgb, srcW, srcH, 0, 0, srcW, srcH, dstW, 0, 0, dstW, dstH, dstRgb);
}

void resizeRgbLetterbox(
    const uint8_t* srcRgb, int srcW, int srcH,
    int dstW, int dstH,
    uint8_t* dstRgb,
    uint8_t padValue
) {
    resizeRgbRegionLetterbox(srcRgb, srcW, srcH, 0, 0, srcW, srcH, dstW, dstH, dstRgb, padValue);
}

void convertYuv420AndEvaluateIqaWithConfig(
    const uint8_t* yPlane, int yRowStride,
    const uint8_t* uPlane, int uvRowStride, int uvPixelStride,
    const uint8_t* vPlane,
    int srcWidth, int srcHeight,
    int rotationDeg,
    uint8_t* dstRgb,
    int& outWidth, int& outHeight,
    const IqaConfig& cfg,
    IqaMetrics& outIqa
) {
    convertYuv420ToUprightRgb(
        yPlane, yRowStride, uPlane, uvRowStride, uvPixelStride, vPlane,
        srcWidth, srcHeight, rotationDeg, dstRgb, outWidth, outHeight
    );
    outIqa = evaluate8x8TilesRgbWithConfig(dstRgb, outWidth, outHeight, cfg);
}

void convertYuv420AndEvaluateIqa(
    const uint8_t* yPlane, int yRowStride,
    const uint8_t* uPlane, int uvRowStride, int uvPixelStride,
    const uint8_t* vPlane,
    int srcWidth, int srcHeight,
    int rotationDeg,
    uint8_t* dstRgb,
    int& outWidth, int& outHeight,
    float darkLumaThreshold,
    int glareLumaThreshold,
    IqaMetrics& outIqa
) {
    IqaConfig cfg;
    cfg.darkLumaThreshold = darkLumaThreshold;
    cfg.glareLumaThreshold = glareLumaThreshold;
    convertYuv420AndEvaluateIqaWithConfig(
        yPlane, yRowStride, uPlane, uvRowStride, uvPixelStride, vPlane,
        srcWidth, srcHeight, rotationDeg, dstRgb, outWidth, outHeight, cfg, outIqa
    );
}

void enhanceRgbRegionForTask(
    uint8_t* rgb,
    int width,
    int height,
    int roiX0,
    int roiY0,
    int roiW,
    int roiH,
    FrameEnhanceMode mode
) {
    if (!rgb || width <= 0 || height <= 0 || roiW <= 0 || roiH <= 0 || mode == FrameEnhanceMode::None) return;
    const int x0 = std::clamp(roiX0, 0, width);
    const int y0 = std::clamp(roiY0, 0, height);
    const int x1 = std::clamp(roiX0 + roiW, x0, width);
    const int y1 = std::clamp(roiY0 + roiH, y0, height);
    if (x1 <= x0 || y1 <= y0) return;

    double sumR = 0.0;
    double sumG = 0.0;
    double sumB = 0.0;
    double sumLuma = 0.0;
    std::array<uint32_t, 256> lumaHist{};
    size_t sampled = 0;

    for (int y = y0; y < y1; y += 2) {
        const size_t rowOff = static_cast<size_t>(y) * static_cast<size_t>(width) * 3u;
        for (int x = x0; x < x1; x += 2) {
            const size_t idx = rowOff + static_cast<size_t>(x) * 3u;
            const uint8_t r = rgb[idx];
            const uint8_t g = rgb[idx + 1];
            const uint8_t b = rgb[idx + 2];
            const int lum = (kLumaWeightR * r + kLumaWeightG * g + kLumaWeightB * b) >> 8;
            sumR += static_cast<double>(r);
            sumG += static_cast<double>(g);
            sumB += static_cast<double>(b);
            sumLuma += static_cast<double>(lum);
            ++lumaHist[static_cast<size_t>(std::clamp(lum, 0, 255))];
            ++sampled;
        }
    }
    if (sampled == 0) return;

    const float meanR = static_cast<float>(sumR / static_cast<double>(sampled));
    const float meanG = static_cast<float>(sumG / static_cast<double>(sampled));
    const float meanB = static_cast<float>(sumB / static_cast<double>(sampled));
    const float meanLuma = static_cast<float>(sumLuma / static_cast<double>(sampled));

    if (mode == FrameEnhanceMode::LowLightMild) {
        if (meanLuma < kLowLightMinLuma || meanLuma >= kLowLightMaxLuma) return;
        std::array<uint8_t, 256> lut{};
        for (int v = 0; v < 256; ++v) {
            const float norm = static_cast<float>(v) / kU8MaxFloat;
            lut[static_cast<size_t>(v)] = clampU8(static_cast<int>(std::nearbyint(std::pow(norm, kLowLightGamma) * kU8MaxFloat)));
        }
        applyMonoLutToRegion(rgb, width, x0, y0, x1, y1, lut);
        return;
    }

    if (mode == FrameEnhanceMode::CurrencyColorBalance) {
        const float avgGray = (meanR + meanG + meanB) / 3.0f;
        const float colorCast = std::max(std::abs(meanR - meanG), std::abs(meanB - meanG)) / std::max(meanLuma, 1.0f);
        const bool needWb = (avgGray >= kWbMinAvgGray) && (colorCast > kWbColorCastThreshold);
        const bool needShadowLift = (meanLuma >= kCurrencyShadowMinLuma) && (meanLuma < kCurrencyShadowMaxLuma);
        if (!needWb && !needShadowLift) return;

        const float gainR = needWb ? std::clamp(avgGray / std::max(meanR, 1.0f), kWbMinGain, kWbMaxGain) : 1.0f;
        const float gainG = needWb ? std::clamp(avgGray / std::max(meanG, 1.0f), kWbMinGain, kWbMaxGain) : 1.0f;
        const float gainB = needWb ? std::clamp(avgGray / std::max(meanB, 1.0f), kWbMinGain, kWbMaxGain) : 1.0f;
        const float gamma = needShadowLift ? kCurrencyShadowGamma : 1.0f;

        std::array<uint8_t, 256> lutR{};
        std::array<uint8_t, 256> lutG{};
        std::array<uint8_t, 256> lutB{};
        for (int v = 0; v < 256; ++v) {
            const float base = (gamma < 1.0f) ? (std::pow(static_cast<float>(v) / kU8MaxFloat, gamma) * kU8MaxFloat) : static_cast<float>(v);
            lutR[static_cast<size_t>(v)] = clampU8(static_cast<int>(std::nearbyint(base * gainR)));
            lutG[static_cast<size_t>(v)] = clampU8(static_cast<int>(std::nearbyint(base * gainG)));
            lutB[static_cast<size_t>(v)] = clampU8(static_cast<int>(std::nearbyint(base * gainB)));
        }
        applyRgbLutsToRegion(rgb, width, x0, y0, x1, y1, lutR, lutG, lutB);
        return;
    }

    if (mode == FrameEnhanceMode::OcrContrastLift) {
        const size_t p2Target = std::max<size_t>(1, sampled / kHistQuantileDenom);
        const size_t p98Target = std::max<size_t>(1, (sampled * kHistHighNum) / kHistQuantileDenom);
        size_t acc = 0;
        int p2 = 0;
        int p98 = 255;
        bool foundP2 = false;
        for (int v = 0; v < 256; ++v) {
            acc += lumaHist[static_cast<size_t>(v)];
            if (!foundP2 && acc >= p2Target) {
                p2 = v;
                foundP2 = true;
            }
            if (acc >= p98Target) {
                p98 = v;
                break;
            }
        }
        const int span = p98 - p2;
        const bool needStretch = (span >= kOcrStretchMinSpan) && (span < kOcrStretchMaxSpan);
        const bool needGamma = (meanLuma >= kOcrGammaMinLuma) && (meanLuma < kOcrGammaMaxLuma);
        if (!needStretch && !needGamma) return;

        const float scale = needStretch ? std::clamp(kOcrTargetSpan / static_cast<float>(span), 1.0f, kOcrMaxGain) : 1.0f;
        const float offset = needStretch ? static_cast<float>(p2) : 0.0f;
        const float gamma = needGamma ? kOcrShadowGamma : 1.0f;

        std::array<uint8_t, 256> lut{};
        for (int v = 0; v < 256; ++v) {
            float val = (static_cast<float>(v) - offset) * scale;
            val = std::clamp(val, 0.0f, kU8MaxFloat);
            if (gamma < 1.0f) {
                val = std::pow(val / kU8MaxFloat, gamma) * kU8MaxFloat;
            }
            lut[static_cast<size_t>(v)] = clampU8(static_cast<int>(std::nearbyint(val)));
        }
        applyMonoLutToRegion(rgb, width, x0, y0, x1, y1, lut);
    }
}

void enhanceRgbForTask(
    uint8_t* rgb,
    int width,
    int height,
    FrameEnhanceMode mode
) {
    enhanceRgbRegionForTask(rgb, width, height, 0, 0, width, height, mode);
}

void releaseVisionPrepScratch() {
    std::lock_guard<std::mutex> lock(gLetterboxMu);
    std::fill(gLetterboxCanvas.begin(), gLetterboxCanvas.end(), 0u);
    std::vector<uint8_t>().swap(gLetterboxCanvas);
}

void packLetterboxTensorFloat(
    const uint8_t* srcRgb, int srcW, int srcH,
    int dstW, int dstH,
    uint8_t padValue,
    bool layoutNchw,
    float normScale,
    const float meanRgb[3],
    const float stdRgb[3],
    float* outTensor,
    float& outGain,
    int& outPadLeft,
    int& outPadTop
) {
    if (!srcRgb || !outTensor || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return;
    outGain = std::min(static_cast<float>(dstW) / static_cast<float>(srcW),
                       static_cast<float>(dstH) / static_cast<float>(srcH));
    const int scaledW = std::clamp(static_cast<int>(std::nearbyint(srcW * outGain)), 1, dstW);
    const int scaledH = std::clamp(static_cast<int>(std::nearbyint(srcH * outGain)), 1, dstH);
    outPadLeft = (dstW - scaledW) / 2;
    outPadTop = (dstH - scaledH) / 2;

    std::lock_guard<std::mutex> lock(gLetterboxMu);
    std::vector<uint8_t>& canvas = gLetterboxCanvas;
    canvas.assign(static_cast<size_t>(dstW) * dstH * 3, padValue);
    resizeRgbRegionBilinear(
        srcRgb, srcW, srcH,
        0, 0, srcW, srcH,
        dstW, outPadLeft, outPadTop, scaledW, scaledH,
        canvas.data()
    );

    const size_t planePixels = static_cast<size_t>(dstW) * dstH;
    const float invStd[3] = {
        normScale / std::max(stdRgb[0], 1e-6f),
        normScale / std::max(stdRgb[1], 1e-6f),
        normScale / std::max(stdRgb[2], 1e-6f)
    };
    const float bias[3] = {
        -meanRgb[0] / std::max(stdRgb[0], 1e-6f),
        -meanRgb[1] / std::max(stdRgb[1], 1e-6f),
        -meanRgb[2] / std::max(stdRgb[2], 1e-6f)
    };

#if defined(__aarch64__)
    if (layoutNchw) {
        float* c0 = outTensor;
        float* c1 = outTensor + planePixels;
        float* c2 = outTensor + planePixels * 2;
        size_t i = 0;
        const float32x4_t vScale0 = vdupq_n_f32(invStd[0]);
        const float32x4_t vScale1 = vdupq_n_f32(invStd[1]);
        const float32x4_t vScale2 = vdupq_n_f32(invStd[2]);
        const float32x4_t vBias0 = vdupq_n_f32(bias[0]);
        const float32x4_t vBias1 = vdupq_n_f32(bias[1]);
        const float32x4_t vBias2 = vdupq_n_f32(bias[2]);

        for (; i + 8 <= planePixels; i += 8) {
            const uint8x8x3_t rgb8 = vld3_u8(canvas.data() + i * 3);
            const uint16x8_t r16 = vmovl_u8(rgb8.val[0]);
            const uint16x8_t g16 = vmovl_u8(rgb8.val[1]);
            const uint16x8_t b16 = vmovl_u8(rgb8.val[2]);

            vst1q_f32(c0 + i, vfmaq_f32(vBias0, vcvtq_f32_u32(vmovl_u16(vget_low_u16(r16))), vScale0));
            vst1q_f32(c0 + i + 4, vfmaq_f32(vBias0, vcvtq_f32_u32(vmovl_u16(vget_high_u16(r16))), vScale0));
            vst1q_f32(c1 + i, vfmaq_f32(vBias1, vcvtq_f32_u32(vmovl_u16(vget_low_u16(g16))), vScale1));
            vst1q_f32(c1 + i + 4, vfmaq_f32(vBias1, vcvtq_f32_u32(vmovl_u16(vget_high_u16(g16))), vScale1));
            vst1q_f32(c2 + i, vfmaq_f32(vBias2, vcvtq_f32_u32(vmovl_u16(vget_low_u16(b16))), vScale2));
            vst1q_f32(c2 + i + 4, vfmaq_f32(vBias2, vcvtq_f32_u32(vmovl_u16(vget_high_u16(b16))), vScale2));
        }
        for (; i < planePixels; ++i) {
            c0[i] = canvas[i * 3] * invStd[0] + bias[0];
            c1[i] = canvas[i * 3 + 1] * invStd[1] + bias[1];
            c2[i] = canvas[i * 3 + 2] * invStd[2] + bias[2];
        }
        std::fill(canvas.begin(), canvas.end(), 0u);
        return;
    }
#endif

    for (size_t i = 0; i < planePixels; ++i) {
        const float r = canvas[i * 3] * invStd[0] + bias[0];
        const float g = canvas[i * 3 + 1] * invStd[1] + bias[1];
        const float b = canvas[i * 3 + 2] * invStd[2] + bias[2];
        if (layoutNchw) {
            outTensor[i] = r;
            outTensor[planePixels + i] = g;
            outTensor[planePixels * 2 + i] = b;
        } else {
            outTensor[i * 3] = r;
            outTensor[i * 3 + 1] = g;
            outTensor[i * 3 + 2] = b;
        }
    }
    std::fill(canvas.begin(), canvas.end(), 0u);
}

}  // namespace va_native
