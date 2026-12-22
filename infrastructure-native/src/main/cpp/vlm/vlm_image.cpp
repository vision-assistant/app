#include "vlm/vlm_image.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <vector>

namespace va_native {
namespace {

constexpr int kChannels = 3;
constexpr int kStride = kVlmImageSide * kChannels;
// Pillow RGB8 rounds after each pass, using 22 fractional bits per coefficient.
constexpr int kWeightBits = 22;
constexpr uint32_t kUnit = 1u << kWeightBits;

struct Window {
    int first;
    int count;
    size_t offset;
};

struct Axis {
    std::array<Window, kVlmImageSide> windows{};
    std::vector<uint32_t> weights;
    int maxCount = 0;

    explicit Axis(int extent) {
        const double scale = static_cast<double>(extent) / kVlmImageSide;
        // Downscaling widens the triangle. A two-tap bilinear filter aliases fine print.
        const double radius = std::max(1.0, scale);
        const double inverse = 1.0 / radius;
        weights.reserve(kVlmImageSide * static_cast<size_t>(std::ceil(2 * radius)));
        for (int out = 0; out < kVlmImageSide; ++out) {
            const double center = (out + 0.5) * scale;
            const int start = std::max(0, static_cast<int>(center - radius + 0.5));
            const int end = std::min(extent, static_cast<int>(center + radius + 0.5));
            windows[out] = {start, end - start, weights.size()};
            maxCount = std::max(maxCount, end - start);
            const auto weight = [=](int i) {
                return std::max(0.0, 1.0 - std::abs((i + 0.5 - center) * inverse));
            };
            double sum = 0;
            for (int i = start; i < end; ++i) sum += weight(i);
            for (int i = start; i < end; ++i) {
                weights.push_back(static_cast<uint32_t>((weight(i) / sum) * kUnit + 0.5));
            }
        }
    }
};

uint8_t fromFixed(uint32_t value) {
    return static_cast<uint8_t>(std::min(255u, (value + kUnit / 2) >> kWeightBits));
}

void filterRow(const uint8_t* input, const Axis& horizontal, uint8_t* output) {
    for (const auto& window : horizontal.windows) {
        const auto* pixel = input + static_cast<size_t>(window.first) * kChannels;
        const auto* weights = horizontal.weights.data() + window.offset;
        uint32_t r = 0, g = 0, b = 0;
        for (int k = 0; k < window.count; ++k, pixel += kChannels) {
            r += weights[k] * pixel[0];
            g += weights[k] * pixel[1];
            b += weights[k] * pixel[2];
        }
        *output++ = fromFixed(r);
        *output++ = fromFixed(g);
        *output++ = fromFixed(b);
    }
}

}  // namespace

bool stretchVlmRgb512(const uint8_t* source, size_t sourceBytes, int width, int height,
                      uint8_t* target, size_t targetBytes) {
    if (!source || !target || source == target || width <= 0 || height <= 0 ||
        targetBytes < kVlmRgbBytes || sourceBytes / kChannels / width < static_cast<size_t>(height)) {
        return false;
    }
    if (width == kVlmImageSide && height == kVlmImageSide) {
        std::memcpy(target, source, kVlmRgbBytes);
        return true;
    }

    const Axis horizontal(width), vertical(height);
    // Keep only overlapping scanlines, never a second full-resolution image.
    std::vector<uint8_t> rows(static_cast<size_t>(vertical.maxCount) * kStride);
    std::array<uint32_t, kStride> sums{};
    int nextRow = 0;
    for (const auto& window : vertical.windows) {
        sums.fill(0);
        for (int k = 0; k < window.count; ++k) {
            const int y = window.first + k;
            auto* row = rows.data() + static_cast<size_t>(y % vertical.maxCount) * kStride;
            if (y >= nextRow) {
                filterRow(source + static_cast<size_t>(y) * width * kChannels, horizontal, row);
                nextRow = y + 1;
            }
            const uint32_t weight = vertical.weights[window.offset + k];
            for (int i = 0; i < kStride; ++i) sums[i] += weight * row[i];
        }
        for (uint32_t value : sums) *target++ = fromFixed(value);
    }
    std::fill(rows.begin(), rows.end(), 0);
    sums.fill(0);
    return true;
}

}  // namespace va_native
