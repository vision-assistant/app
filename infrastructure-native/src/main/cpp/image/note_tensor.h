#pragma once

#include <cstddef>
#include <cstdint>

namespace va_native {

// Both supported classifiers expect the same 224 px ImageNet transform.
constexpr int kNoteSide = 224;
constexpr size_t kNotePlane = static_cast<size_t>(kNoteSide) * kNoteSide;
constexpr size_t kNoteElements = 3u * kNotePlane;

// (x, y) denotes the top-left corner in the unrotated RGB image.
// Writes a complete float tensor or returns false without modifying the destination.
bool packNoteTensor(
    const uint8_t* rgb, int width, int height,
    int x, int y, int cropWidth, int cropHeight,
    bool nchw, float* output, size_t elements
);

}  // namespace va_native
