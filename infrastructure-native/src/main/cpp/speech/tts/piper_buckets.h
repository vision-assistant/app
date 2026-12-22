#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <limits>
#include <vector>

// Split Piper uses [batch, channels, padded_sequence]. The monolithic ORT path
// remains the release default. A shape mismatch must retry the complete sentence.
namespace va_native::piper {
constexpr int kLatentChannels = 192;
constexpr int kDurationChannels = 2;
constexpr int kSamplesPerFrame = 256;

inline int fitBucket(size_t needed, const std::vector<int>& choices) {
    if (needed == 0) return 0;
    int best = 0;
    for (int size : choices) {
        if (size > 0 && static_cast<size_t>(size) >= needed && (!best || size < best)) best = size;
    }
    return best;
}

template <class Next>
std::vector<float> durationNoise(int valid, int capacity, Next next) {
    if (valid <= 0 || capacity < valid) return {};
    std::vector<float> data(static_cast<size_t>(capacity) * kDurationChannels);
    for (int channel = 0; channel < kDurationChannels; ++channel) {
        const size_t offset = static_cast<size_t>(channel) * capacity;
        for (int t = 0; t < valid; ++t) data[offset + t] = next();
    }
    return data;
}

inline bool finiteTensor(const std::vector<float>& tensor, size_t size) {
    return size > 0 && tensor.size() == size &&
           std::all_of(tensor.begin(), tensor.end(), [](float v) { return std::isfinite(v); });
}

struct Alignment {
    std::vector<int> frames;
    int length = 0;
    int capacity = 0;
};

inline Alignment alignFrames(int valid, int capacity, const std::vector<float>& logDuration,
                             const std::vector<float>& mask, float lengthScale,
                             const std::vector<int>& choices) {
    if (valid <= 0 || capacity < valid || choices.empty() || lengthScale <= 0 ||
        !std::isfinite(lengthScale) || !finiteTensor(logDuration, capacity) ||
        !finiteTensor(mask, capacity)) return {};
    const int ceiling = *std::max_element(choices.begin(), choices.end());
    Alignment out;
    out.frames.reserve(valid);
    for (int t = 0; t < valid; ++t) {
        // Check before conversion to integer. Overflow, missing tokens or silent
        // truncation are more harmful than switching to the portable graph.
        if (mask[t] <= 0.f) return {};
        const double steps = std::ceil(std::exp(static_cast<double>(logDuration[t])) * mask[t] * lengthScale);
        if (!std::isfinite(steps) || steps < 1.0 || steps > ceiling - out.length) return {};
        out.frames.push_back(static_cast<int>(steps));
        out.length += out.frames.back();
    }
    out.capacity = fitBucket(out.length, choices);
    return out;
}

inline size_t pcmLength(int validFrames, int capacity, size_t actualSamples) {
    if (validFrames <= 0 || capacity < validFrames ||
        static_cast<size_t>(capacity) > std::numeric_limits<size_t>::max() / kSamplesPerFrame ||
        actualSamples != static_cast<size_t>(capacity) * kSamplesPerFrame) return 0;
    return static_cast<size_t>(validFrames) * kSamplesPerFrame;
}
}  // namespace va_native::piper
