#include "image/note_tensor.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <limits>

namespace va_native {
namespace {

// As in the training transform, a near-square crop is not rotated.
constexpr float kPortraitThreshold = 1.05f;

struct Blend {
    int first;
    int second;
    float weight;
};

inline Blend blend(int position, int length, float scale) {
    // Evaluate locally, before applying the camera offset. A global offset changes float rounding.
    const float value = (static_cast<float>(position) + 0.5f) * scale - 0.5f;
    const int left = std::clamp(static_cast<int>(std::floor(value)), 0, length - 1);
    return {left, std::min(left + 1, length - 1), std::clamp(value - left, 0.0f, 1.0f)};
}

using Normalized = std::array<std::array<float, 256>, 3>;

const Normalized& normalizedPixels() {
    static const Normalized values = [] {
        constexpr float mean[] = {0.485f, 0.456f, 0.406f};
        constexpr float stddev[] = {0.229f, 0.224f, 0.225f};
        Normalized result{};
        for (size_t c = 0; c < result.size(); ++c) {
            for (size_t i = 0; i < result[c].size(); ++i) {
                result[c][i] = (static_cast<float>(i) / 255.0f - mean[c]) / stddev[c];
            }
        }
        return result;
    }();
    return values;
}

template<bool Planar>
void sample(const uint8_t* origin, int cols, int rows, std::ptrdiff_t stepX,
            std::ptrdiff_t stepY, float* out) {
    const Normalized& lut = normalizedPixels();
    const float scaleX = static_cast<float>(cols) / kNoteSide;
    const float scaleY = static_cast<float>(rows) / kNoteSide;
    std::array<Blend, kNoteSide> columns;
    for (int dx = 0; dx < kNoteSide; ++dx) columns[dx] = blend(dx, cols, scaleX);

    for (int dy = 0; dy < kNoteSide; ++dy) {
        const Blend y = blend(dy, rows, scaleY);
        const auto* first = origin + y.first * stepY;
        const auto* second = origin + y.second * stepY;
        for (int dx = 0; dx < kNoteSide; ++dx) {
            const auto& x = columns[dx];
            const auto left = x.first * stepX;
            const auto right = x.second * stepX;
            const size_t index = static_cast<size_t>(dy) * kNoteSide + dx;
            for (int c = 0; c < 3; ++c) {
                const float top = first[left+c] + x.weight * (first[right+c] - first[left+c]);
                const float bot = second[left+c] + x.weight * (second[right+c] - second[left+c]);
                const int pixel = static_cast<int>(std::nearbyint(top + y.weight * (bot - top)));
                const size_t pos = Planar ? index + c * kNotePlane : 3 * index + c;
                out[pos] = lut[c][std::clamp(pixel, 0, 255)];
            }
        }
    }
}

}  // namespace

bool packNoteTensor(
    const uint8_t* rgb, int width, int height,
    int x, int y, int cropWidth, int cropHeight,
    bool nchw, float* output, size_t elements
) {
    if (!rgb || !output || elements != kNoteElements || width <= 0 || height <= 0 ||
        x < 0 || y < 0 || cropWidth <= 0 || cropHeight <= 0 ||
        x > width - cropWidth || y > height - cropHeight ||
        static_cast<size_t>(width) > static_cast<size_t>(std::numeric_limits<std::ptrdiff_t>::max()) /
            3 / static_cast<size_t>(height)) return false;
    const auto row = static_cast<std::ptrdiff_t>(width) * 3;
    const bool portrait = cropHeight > kPortraitThreshold * cropWidth;
    // The old rotated bitmap at (u, v) read (x + cropWidth - 1 - v, y + u).
    const auto* origin = rgb + y * row + (static_cast<std::ptrdiff_t>(x) + (portrait ? cropWidth - 1 : 0)) * 3;
    const int cols = portrait ? cropHeight : cropWidth;
    const int rows = portrait ? cropWidth : cropHeight;
    const auto stepX = portrait ? row : 3;
    const auto stepY = portrait ? -3 : row;
    if (nchw) sample<true>(origin, cols, rows, stepX, stepY, output);
    else sample<false>(origin, cols, rows, stepX, stepY, output);
    return true;
}

}  // namespace va_native
