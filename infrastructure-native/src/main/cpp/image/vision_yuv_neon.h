#pragma once

#include <cstdint>

namespace va_native {

void convertYuv420ToUprightRgb(
    const uint8_t* yPlane, int yRowStride,
    const uint8_t* uPlane, int uvRowStride, int uvPixelStride,
    const uint8_t* vPlane,
    int srcWidth, int srcHeight,
    int rotationDeg,
    uint8_t* dstRgb,
    int& outWidth, int& outHeight
);

}  // namespace va_native
