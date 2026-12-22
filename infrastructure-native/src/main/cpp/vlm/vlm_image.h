#pragma once

#include <cstddef>
#include <cstdint>

namespace va_native {

inline constexpr int kVlmImageSide = 512;
inline constexpr std::size_t kVlmRgbBytes = kVlmImageSide * kVlmImageSide * 3;

// Input is already upright, tightly packed RGB8. Output never aliases input.
bool stretchVlmRgb512(const uint8_t* source, std::size_t sourceBytes, int width, int height,
                      uint8_t* target, std::size_t targetBytes);

}  // namespace va_native
