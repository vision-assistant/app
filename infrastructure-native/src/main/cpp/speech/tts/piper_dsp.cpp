#include "speech/tts/piper_dsp.h"

#include <algorithm>
#include <cmath>

namespace va_native::piper_dsp {

HighShelfFilter::HighShelfFilter(double sampleRateHz, double freqHz, double gainDb, double slope) noexcept {
    constexpr double kPiD = 3.14159265358979323846;
    const double a = std::pow(10.0, gainDb / 40.0);
    const double w0 = 2.0 * kPiD * freqHz / sampleRateHz;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double alpha = (sinW0 * 0.5) * std::sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0);
    const double beta = 2.0 * std::sqrt(a) * alpha;
    const double a0 = (a + 1.0) - (a - 1.0) * cosW0 + beta;
    b0_ = (a * ((a + 1.0) + (a - 1.0) * cosW0 + beta)) / a0;
    b1_ = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0;
    b2_ = (a * ((a + 1.0) + (a - 1.0) * cosW0 - beta)) / a0;
    a1_ = (2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0;
    a2_ = ((a + 1.0) - (a - 1.0) * cosW0 - beta) / a0;
}

double HighShelfFilter::process(double x) noexcept {
    const double y = b0_ * x + z1_;
    z1_ = b1_ * x - a1_ * y + z2_;
    z2_ = b2_ * x - a2_ * y;
    return y;
}

void HighShelfFilter::reset() noexcept {
    z1_ = 0.0;
    z2_ = 0.0;
}

PeakingBiquad::PeakingBiquad(double sampleRateHz, double freqHz, double gainDb, double q) noexcept {
    constexpr double kPiD = 3.14159265358979323846;
    const double a = std::pow(10.0, gainDb / 40.0);
    const double w0 = 2.0 * kPiD * freqHz / sampleRateHz;
    const double cosW0 = std::cos(w0);
    const double alpha = std::sin(w0) / (2.0 * q);
    const double a0 = 1.0 + alpha / a;
    b0_ = (1.0 + alpha * a) / a0;
    b1_ = (-2.0 * cosW0) / a0;
    b2_ = (1.0 - alpha * a) / a0;
    a1_ = (-2.0 * cosW0) / a0;
    a2_ = (1.0 - alpha / a) / a0;
}

double PeakingBiquad::process(double x) noexcept {
    const double y = b0_ * x + z1_;
    z1_ = b1_ * x - a1_ * y + z2_;
    z2_ = b2_ * x - a2_ * y;
    return y;
}

void PeakingBiquad::reset() noexcept {
    z1_ = 0.0;
    z2_ = 0.0;
}

namespace {
void syllableEnvelopeLevelerV4(std::vector<float>& y, int sr, float maxBoostDb) {
    const size_t n = y.size();
    if (n < static_cast<size_t>(sr / 12)) return;

    const size_t win = static_cast<size_t>((sr * 45) / 1000);
    const size_t winLoc = static_cast<size_t>((sr * 12) / 1000);
    const size_t look = static_cast<size_t>((sr * 15) / 1000);
    const size_t hop = static_cast<size_t>(sr / 400);

    std::vector<double> prefixSq(n + 1, 0.0);
    for (size_t i = 0; i < n; ++i) {
        const double v = y[i];
        prefixSq[i + 1] = prefixSq[i] + v * v;
    }

    const size_t nh = (n + hop - 1) / hop;
    std::vector<float> env(nh), envLoc(nh);
    float maxEnv = 0.0f;
    for (size_t h = 0; h < nh; ++h) {
        const long c = static_cast<long>(h * hop);
        const size_t wSt = static_cast<size_t>(std::clamp<long>(c - static_cast<long>(win / 2) + static_cast<long>(look), 0, static_cast<long>(n - 1)));
        const size_t wEn = std::min(n, std::max(wSt + 1, wSt + win));
        env[h] = static_cast<float>(std::sqrt((prefixSq[wEn] - prefixSq[wSt]) / static_cast<double>(wEn - wSt) + 1e-12));
        maxEnv = std::max(maxEnv, env[h]);

        const size_t lSt = static_cast<size_t>(std::clamp<long>(c - static_cast<long>(winLoc / 2), 0, static_cast<long>(n - 1)));
        const size_t lEn = std::min(n, std::max(lSt + 1, lSt + winLoc));
        envLoc[h] = static_cast<float>(std::sqrt((prefixSq[lEn] - prefixSq[lSt]) / static_cast<double>(lEn - lSt) + 1e-12));
    }
    if (maxEnv < 1e-5f) return;

    std::vector<float> voiced;
    voiced.reserve(nh);
    for (float e : env) if (e > 0.08f * maxEnv) voiced.push_back(e);
    float refRms = maxEnv;
    if (voiced.size() > 4) {
        const size_t idx78 = (voiced.size() * 78) / 100;
        std::nth_element(voiced.begin(), voiced.begin() + static_cast<std::ptrdiff_t>(idx78), voiced.end());
        refRms = voiced[idx78];
    }

    const float targetFloor = 0.85f * refRms;
    const float gateLo = refRms * std::pow(10.0f, -33.0f / 20.0f);
    const float gateHi = refRms * std::pow(10.0f, -22.0f / 20.0f);
    const float dt = static_cast<float>(hop) / static_cast<float>(sr);
    const float aAtk = 1.0f - std::exp(-dt / 0.008f);
    const float aRel = 1.0f - std::exp(-dt / 0.095f);

    std::vector<float> gainHop(nh);
    float curDb = 0.0f;
    for (size_t h = 0; h < nh; ++h) {
        float gw = std::clamp((envLoc[h] - gateLo) / std::max(gateHi - gateLo, 1e-9f), 0.0f, 1.0f);
        gw = gw * gw * (3.0f - 2.0f * gw);
        const float rawDb = (env[h] < targetFloor)
            ? (20.0f * std::log10(targetFloor / std::max(env[h], 1e-7f)))
            : 0.0f;
        const float wantDb = gw * std::min(maxBoostDb, std::max(0.0f, rawDb));
        if (h == 0) curDb = wantDb;
        else curDb += ((wantDb > curDb) ? aAtk : aRel) * (wantDb - curDb);
        gainHop[h] = std::pow(10.0f, curDb / 20.0f);
    }

    for (size_t i = 0; i < n; ++i) {
        const size_t h0 = std::min(nh - 1, i / hop);
        const size_t h1 = std::min(nh - 1, h0 + 1);
        const float frac = static_cast<float>(i - h0 * hop) / static_cast<float>(hop);
        y[i] *= gainHop[h0] + frac * (gainHop[h1] - gainHop[h0]);
    }
}
}  // namespace

std::vector<int16_t> normalizeToPcm16(const float* wavF, size_t sampleCount, char boundary) {
    if (!wavF || sampleCount == 0) return {};

    double dcSum = 0.0;
    size_t finiteCount = 0;
    for (size_t i = 0; i < sampleCount; ++i) {
        if (std::isfinite(wavF[i])) {
            dcSum += static_cast<double>(wavF[i]);
            ++finiteCount;
        }
    }
    if (finiteCount != sampleCount) return {};
    const float dcMean = static_cast<float>(dcSum / static_cast<double>(sampleCount));

    PeakingBiquad warmth(
        static_cast<double>(Narration::kRate),
        Narration::kWarmthFreqHz,
        Narration::kWarmthGainDb,
        Narration::kWarmthQ
    );
    PeakingBiquad notch(
        static_cast<double>(Narration::kRate),
        Narration::kNotchFreqHz,
        Narration::kNotchGainDb,
        Narration::kNotchQ
    );

    std::vector<float> shaped(sampleCount);
    for (size_t i = 0; i < sampleCount; ++i) {
        const double y = notch.process(warmth.process(static_cast<double>(wavF[i] - dcMean)));
        const float yf = static_cast<float>(y);
        if (!std::isfinite(yf)) return {};
        shaped[i] = yf;
    }
    syllableEnvelopeLevelerV4(shaped, Narration::kRate, Narration::kMaxUpwardBoostDb);
    float peak = 0.0f;
    double energy = 0.0;
    for (size_t i = 0; i < sampleCount; ++i) {
        const float yf = shaped[i];
        energy += static_cast<double>(yf) * static_cast<double>(yf);
        peak = std::max(peak, std::abs(yf));
    }
    const float rms = static_cast<float>(std::sqrt(energy / static_cast<double>(sampleCount)));
    if (!std::isfinite(rms) || rms < 1e-5f || peak < 1e-4f) return {};
    const float gain = std::min(Narration::kMaximumGain, Narration::kTargetRms / rms);

    constexpr int kSampleRate = Narration::kRate;
    constexpr size_t kAttackFadeSamples = (kSampleRate * Narration::kAttackFadeMs) / 1000;
    constexpr size_t kReleaseFadeSamples = (kSampleRate * Narration::kReleaseFadeMs) / 1000;
    constexpr size_t lead = kSampleRate * Narration::kLeadingMs / 1000;
    const bool sentence = boundary == '.' || boundary == '?' || boundary == '!';
    const size_t tail = kSampleRate * (sentence ? Narration::kFinalMs : Narration::kContinuingMs) / 1000;
    constexpr float kPi = 3.14159265358979323846f;
    const size_t attackLen = std::min(kAttackFadeSamples, sampleCount / 2);
    const size_t releaseLen = std::min(kReleaseFadeSamples, sampleCount / 2);
    const float attackDenom = static_cast<float>(std::max<size_t>(1, attackLen - 1));
    const float releaseDenom = static_cast<float>(std::max<size_t>(1, releaseLen - 1));
    constexpr float kLimiterRange = Narration::kPeakCeiling - Narration::kLimiterThreshold;

    std::vector<int16_t> pcm16(lead + sampleCount + tail, 0);
    for (size_t i = 0; i < sampleCount; ++i) {
        float s = shaped[i] * gain;
        if (sampleCount < 2) {
            s = 0.0f;
        } else {
            if (attackLen >= 2 && i < attackLen) {
                const float w = 0.5f * (1.0f - std::cos(kPi * static_cast<float>(i) / attackDenom));
                s *= w;
            }
            if (releaseLen >= 2 && i >= sampleCount - releaseLen) {
                const size_t rem = sampleCount - 1 - i;
                const float w = 0.5f * (1.0f - std::cos(kPi * static_cast<float>(rem) / releaseDenom));
                s *= w;
            }
            if ((attackLen < 2 && i == 0) || (releaseLen < 2 && i + 1 == sampleCount)) {
                s = 0.0f;
            }
        }
        const float absS = std::abs(s);
        if (absS > Narration::kLimiterThreshold && kLimiterRange > 0.0f) {
            const float compressed = Narration::kLimiterThreshold +
                kLimiterRange * std::tanh((absS - Narration::kLimiterThreshold) / kLimiterRange);
            s = (s >= 0.0f) ? compressed : -compressed;
        }
        const float scaled = std::round(std::clamp(s, -Narration::kPeakCeiling, Narration::kPeakCeiling) * 32767.0f);
        pcm16[lead + i] = static_cast<int16_t>(std::clamp(scaled, -32767.0f, 32767.0f));
    }
    return pcm16;
}

}  // namespace va_native::piper_dsp
