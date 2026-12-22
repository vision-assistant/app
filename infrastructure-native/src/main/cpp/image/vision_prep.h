#pragma once

#include "image/vision_iqa.h"
#include "image/vision_yuv_neon.h"

#include <cstddef>
#include <cstdint>
#include <string>

namespace va_native {

enum class FrameEnhanceMode : int {
    None = 0,
    CurrencyColorBalance = 1,
    OcrContrastLift = 2,
    LowLightMild = 3,
};

void enhanceRgbForTask(
    uint8_t* rgb,
    int width,
    int height,
    FrameEnhanceMode mode
);

void enhanceRgbRegionForTask(
    uint8_t* rgb,
    int width,
    int height,
    int roiX0,
    int roiY0,
    int roiW,
    int roiH,
    FrameEnhanceMode mode
);

void releaseVisionPrepScratch();

void resizeRgbBilinear(
    const uint8_t* srcRgb, int srcW, int srcH,
    int dstW, int dstH,
    uint8_t* dstRgb
);

void resizeRgbLetterbox(
    const uint8_t* srcRgb, int srcW, int srcH,
    int dstW, int dstH,
    uint8_t* dstRgb,
    uint8_t padValue = 128u
);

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
);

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
);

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
);

// The HTP plugin needs a filename. Pixel bytes live only in an anonymous RAM-backed
// file; an optional .bmp name is a link, never a second copy in app cache.
class ScopedEphemeralBmp {
public:
    static constexpr int kSide = 512;
    static constexpr size_t kHeader = 54;
    static constexpr size_t kBytes = kHeader + kSide * kSide * 3;
    ScopedEphemeralBmp() = default;
    ScopedEphemeralBmp(const ScopedEphemeralBmp&) = delete;
    ScopedEphemeralBmp& operator=(const ScopedEphemeralBmp&) = delete;
    ~ScopedEphemeralBmp();

    static bool encode(const uint8_t* rgb, size_t inputBytes, uint8_t* output, size_t capacity);
    bool write(const uint8_t* rgb, size_t inputBytes);
    bool addName(const std::string& linkPath);
    void wipeNow();
    const std::string& path() const { return path_; }
    bool named() const { return named_; }

private:
    std::string path_;
    int memfd_ = -1;
    bool named_ = false;
};

}  // namespace va_native
