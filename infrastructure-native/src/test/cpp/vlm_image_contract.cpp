#include "vlm/vlm_image.h"

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

namespace {

constexpr int side = 512;
static_assert(va_native::kVlmImageSide == side);
static_assert(va_native::kVlmRgbBytes == side * side * 3);

std::vector<uint8_t> makeImage(int width, int height) {
    std::vector<uint8_t> rgb(width * height * 3);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            auto* p = rgb.data() + 3 * (y * width + x);
            p[0] = static_cast<uint8_t>((x * 43) ^ (y * 13));
            p[1] = (x + y) % 2 ? 255 : 0;
            p[2] = static_cast<uint8_t>(y * 199 / height + 11);
        }
    }
    return rgb;
}

// Independent direct 2D triangle integral over pixel centres. No coefficient
// quantization, intermediate rounding or line reuse from the production code.
void compareReference(int width, int height) {
    const auto source = makeImage(width, height);
    std::vector<uint8_t> actual(va_native::kVlmRgbBytes + 1, 0xca);
    assert(va_native::stretchVlmRgb512(source.data(), source.size(), width, height,
                                      actual.data(), actual.size()));
    assert(actual.back() == 0xca);
    const double dx = static_cast<double>(width) / side;
    const double dy = static_cast<double>(height) / side;
    const double rx = std::max(1.0, dx), ry = std::max(1.0, dy);
    int maxError = 0;
    for (int y = 0; y < side; ++y) {
        const double cy = (y + 0.5) * dy - 0.5;
        for (int x = 0; x < side; ++x) {
            const double cx = (x + 0.5) * dx - 0.5;
            double sum = 0, rgb[3]{};
            for (int j = std::max(0, int(std::ceil(cy - ry))); j < height && j <= cy + ry; ++j) {
                for (int i = std::max(0, int(std::ceil(cx - rx))); i < width && i <= cx + rx; ++i) {
                    const double weight = (rx - std::abs(i - cx)) * (ry - std::abs(j - cy));
                    const auto* p = source.data() + 3 * (j * width + i);
                    for (int c = 0; c < 3; ++c) rgb[c] += p[c] * weight;
                    sum += weight;
                }
            }
            assert(sum > 0);
            for (int c = 0; c < 3; ++c) {
                const int expected = static_cast<int>(std::lround(rgb[c] / sum));
                const int error = std::abs(expected - actual[3 * (y * side + x) + c]);
                maxError = std::max(maxError, error);
                assert(error <= 1);
            }
        }
    }
    // Blue ramp must reach both edges. A gray pad would read 128.
    assert(actual[2] < 16 && actual[va_native::kVlmRgbBytes - 1] > 200);
    std::printf("%dx%d -> %dx%d max channel error %d\n", width, height, side, side, maxError);
}

}  // namespace

int main() {
    compareReference(640, 360);
    compareReference(359, 641);
    compareReference(1600, 1200);
    compareReference(1, 513);
    const auto input = makeImage(side, side);
    std::vector<uint8_t> out(input.size());
    using va_native::stretchVlmRgb512;
    assert(stretchVlmRgb512(input.data(), input.size(), side, side, out.data(), out.size()));
    assert(out == input);
    assert(!stretchVlmRgb512(input.data(), input.size() - 1, side, side, out.data(), out.size()));
    assert(!stretchVlmRgb512(input.data(), input.size(), side, side, out.data(), out.size() - 1));
    assert(!stretchVlmRgb512(input.data(), input.size(), 0, side, out.data(), out.size()));
    assert(!stretchVlmRgb512(nullptr, input.size(), side, side, out.data(), out.size()));
}
