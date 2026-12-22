#pragma once

#include <cstddef>
#include <utility>
#include <vector>

namespace va_native {

std::vector<std::pair<size_t, size_t>> splitAudioSilenceWindows(
    const float* samples,
    size_t totalSamples,
    int sampleRate,
    size_t maxBucketSamples,
    size_t trailPadSamples
);

void applyCosineFadeOut(std::vector<float>& buf, size_t chunkLen, size_t fadeSamples);

bool passesSpeechNoiseGate(const float* samples, size_t numSamples, int sampleRate);

}  // namespace va_native
