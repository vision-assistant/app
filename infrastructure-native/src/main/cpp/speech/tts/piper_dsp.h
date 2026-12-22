#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace va_native::piper_dsp {

/**
 * Voice and DSP policy constants for the pinned 22.05 kHz VAIS1000 graph
 * (#TTS-VOICE-1 prosody, RBJ high-shelf sibilance attenuation, and soft-knee limiter).
 */
struct Narration {
    static constexpr int kRate = 22050;
    static constexpr float kNoise = .58f;
    static constexpr float kDurationNoise = .48f;
    static constexpr float kPitchRatio = .96f;
    static constexpr float kLength = 1.10f;
    static constexpr float kShortClauseLength = 1.15f;
    static constexpr int kShortClauseMaxWords = 3;
    static constexpr int kShortPunctMaxWords = 4;
    static constexpr int kShortPunctMaxNonWsChars = 20;
    static constexpr float kMinLengthScale = 0.42f;
    static constexpr float kMaxLengthScale = 2.05f;
    static constexpr float kPeakCeiling = .92f;
    static constexpr float kLimiterThreshold = .84f;
    static constexpr float kTargetRms = .20f;
    static constexpr float kMaximumGain = 3.6f;
    static constexpr float kMaxUpwardBoostDb = 7.5f;
    static constexpr int kLeadingMs = 45;
    static constexpr int kAttackFadeMs = 4;
    static constexpr int kReleaseFadeMs = 16;
    static constexpr int kFinalMs = 220;
    static constexpr int kContinuingMs = 135;
    static constexpr double kWarmthFreqHz = 195.0;
    static constexpr double kWarmthGainDb = 1.2;
    static constexpr double kWarmthQ = 0.9;
    static constexpr double kNotchFreqHz = 3450.0;
    static constexpr double kNotchGainDb = -1.8;
    static constexpr double kNotchQ = 1.8;
    static constexpr double kHighShelfFreqHz = 3400.0;
    static constexpr double kHighShelfGainDb = 0.0;
    static constexpr double kHighShelfSlope = 0.85;
};

/** 2nd-order RBJ Audio EQ Cookbook Peaking Biquad (Direct Form II Transposed). */
class PeakingBiquad {
public:
    PeakingBiquad(double sampleRateHz, double freqHz, double gainDb, double q) noexcept;
    double process(double x) noexcept;
    void reset() noexcept;
private:
    double b0_ = 1.0, b1_ = 0.0, b2_ = 0.0, a1_ = 0.0, a2_ = 0.0;
    double z1_ = 0.0, z2_ = 0.0;
};

/** 2nd-order RBJ Audio EQ Cookbook High-Shelf Biquad (Direct Form II Transposed). */
class HighShelfFilter {
public:
    HighShelfFilter(double sampleRateHz, double freqHz, double gainDb, double slope) noexcept;

    double process(double x) noexcept;
    void reset() noexcept;

private:
    double b0_ = 1.0;
    double b1_ = 0.0;
    double b2_ = 0.0;
    double a1_ = 0.0;
    double a2_ = 0.0;
    double z1_ = 0.0;
    double z2_ = 0.0;
};

/**
 * Removes DC offset, applies HighShelfFilter, normalizes RMS up to kMaximumGain,
 * shapes Hann attack/release fades, applies soft-knee tanh limiting above
 * kLimiterThreshold up to kPeakCeiling, and frames leading/trailing silence into PCM-16.
 */
std::vector<int16_t> normalizeToPcm16(const float* wavF, size_t sampleCount, char boundary);

}  // namespace va_native::piper_dsp
