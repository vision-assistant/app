#pragma once

#include <algorithm>
#include <cctype>
#include <string>

namespace va_native {

inline std::string toLowerAscii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

inline bool isOnnxBackend(const std::string& path) {
    const std::string low = toLowerAscii(path);
    return low.find("onnxruntime") != std::string::npos ||
           (low.size() >= 5 && low.compare(low.size() - 5, 5, ".onnx") == 0);
}

inline bool isOnnxModelOrBackend(const std::string& modelPath, const std::string& backendPath) {
    const std::string mLow = toLowerAscii(modelPath);
    if (mLow.size() >= 5 && mLow.compare(mLow.size() - 5, 5, ".onnx") == 0) return true;
    return toLowerAscii(backendPath).find("onnxruntime") != std::string::npos;
}

inline float rectIou(
    float ax1, float ay1, float ax2, float ay2,
    float bx1, float by1, float bx2, float by2
) {
    const float ix1 = std::max(ax1, bx1);
    const float iy1 = std::max(ay1, by1);
    const float ix2 = std::min(ax2, bx2);
    const float iy2 = std::min(ay2, by2);
    const float iw = std::max(0.0f, ix2 - ix1);
    const float ih = std::max(0.0f, iy2 - iy1);
    const float inter = iw * ih;
    const float areaA = std::max(0.0f, ax2 - ax1) * std::max(0.0f, ay2 - ay1);
    const float areaB = std::max(0.0f, bx2 - bx1) * std::max(0.0f, by2 - by1);
    return inter / std::max(areaA + areaB - inter, 1e-9f);
}

}  // namespace va_native
