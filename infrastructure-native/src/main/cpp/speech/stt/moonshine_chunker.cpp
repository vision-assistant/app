#include "speech/stt/moonshine_chunker.h"

#include <algorithm>
#include <cmath>

namespace va_native {

namespace {

double linearPercentile(std::vector<double> sortedVals, double pct) {
    if (sortedVals.empty()) return 0.0;
    std::sort(sortedVals.begin(), sortedVals.end());
    const double pos = (pct / 100.0) * static_cast<double>(sortedVals.size() - 1);
    const size_t lo = static_cast<size_t>(std::floor(pos));
    const size_t hi = std::min(sortedVals.size() - 1, lo + 1);
    const double frac = pos - static_cast<double>(lo);
    return sortedVals[lo] * (1.0 - frac) + sortedVals[hi] * frac;
}

double populationStd(const std::vector<double>& vals, double meanVal) {
    if (vals.empty()) return 0.0;
    double ss = 0.0;
    for (double v : vals) {
        const double d = v - meanVal;
        ss += d * d;
    }
    return std::sqrt(ss / static_cast<double>(vals.size()));
}

}  // namespace

std::vector<std::pair<size_t, size_t>> splitAudioSilenceWindows(
    const float* samples, size_t totalSamples, int sampleRate, size_t maxBucketSamples, size_t trailPadSamples
) {
    std::vector<std::pair<size_t, size_t>> chunks;
    if (!samples || totalSamples == 0) return chunks;
    if (totalSamples <= maxBucketSamples) {
        chunks.emplace_back(0, totalSamples);
        return chunks;
    }
    const size_t safeCap = (maxBucketSamples > trailPadSamples) ? (maxBucketSamples - trailPadSamples) : maxBucketSamples;
    const size_t minCut = std::min(safeCap, static_cast<size_t>(5.0 * sampleRate));
    const size_t maxCut = std::min(safeCap, static_cast<size_t>(9.5 * sampleRate));
    const size_t minTailSamples = static_cast<size_t>(std::floor(0.6 * sampleRate));
    // 400 ms search window centered at split => >= 200 ms low-energy padding on both sides of cut
    const size_t rmsWin = std::max<size_t>(1, static_cast<size_t>(sampleRate * 2 / 5));
    const size_t rmsStep = std::max<size_t>(1, static_cast<size_t>(sampleRate / 50));

    size_t offset = 0;
    while (offset < totalSamples) {
        const size_t rem = totalSamples - offset;
        if (rem <= maxBucketSamples) {
            chunks.emplace_back(offset, totalSamples);
            break;
        }
        const size_t lo = offset + std::min(minCut, rem);
        size_t maxCutSafe = maxCut;
        if (rem > minCut + minTailSamples && rem <= maxCut + minTailSamples) {
            maxCutSafe = std::max(minCut, rem - minTailSamples);
        }
        const size_t hi = offset + std::min(maxCutSafe, rem);
        size_t bestSplit = hi;
        if (hi > lo + rmsWin) {
            double bestEnergy = 1e300;
            for (size_t pos = lo; pos + rmsWin <= hi; pos += rmsStep) {
                double e = 0.0;
                for (size_t k = 0; k < rmsWin; ++k) {
                    const double v = static_cast<double>(samples[pos + k]);
                    e += v * v;
                }
                if (e < bestEnergy) {
                    bestEnergy = e;
                    bestSplit = pos + rmsWin / 2;
                }
            }
        }
        if (bestSplit <= offset) bestSplit = offset + maxCut;
        chunks.emplace_back(offset, bestSplit);
        offset = bestSplit;
    }
    if (chunks.size() > 1) {
        const auto& tail = chunks.back();
        const size_t tailLen = tail.second - tail.first;
        double sumSq = 0.0;
        double tailPeak = 0.0;
        for (size_t i = tail.first; i < tail.second; ++i) {
            const double v = static_cast<double>(samples[i]);
            sumSq += v * v;
            tailPeak = std::max(tailPeak, std::abs(v));
        }
        const double tailRms = (tailLen > 0) ? std::sqrt(sumSq / static_cast<double>(tailLen)) : 0.0;
        if (tailLen < minTailSamples || (tailRms < 0.0008 && tailPeak < 0.005)) {
            chunks.pop_back();
        }
    }
    return chunks;
}

void applyCosineFadeOut(std::vector<float>& buf, size_t chunkLen, size_t fadeSamples) {
    if (chunkLen == 0 || fadeSamples == 0) return;
    const size_t n = std::min(chunkLen, fadeSamples);
    const size_t start = chunkLen - n;
    constexpr double kPi = 3.14159265358979323846;
    for (size_t i = 0; i < n; ++i) {
        const double w = 0.5 * (1.0 + std::cos(kPi * static_cast<double>(i + 1) / static_cast<double>(n)));
        buf[start + i] *= static_cast<float>(w);
    }
}

bool passesSpeechNoiseGate(const float* samples, size_t numSamples, int sampleRate) {
    if (!samples || sampleRate <= 0) return false;
    const size_t win = std::max<size_t>(1, static_cast<size_t>(std::llround(0.020 * sampleRate)));
    const size_t hop = std::max<size_t>(1, static_cast<size_t>(std::llround(0.010 * sampleRate)));
    if (numSamples < win) return false;

    std::vector<double> cumSq(numSamples + 1, 0.0);
    for (size_t i = 0; i < numSamples; ++i) {
        const double s = static_cast<double>(samples[i]);
        cumSq[i + 1] = cumSq[i] + s * s;
    }
    const double rms = std::sqrt(cumSq[numSamples] / static_cast<double>(numSamples));
    if (rms < 0.0005) return false;

    std::vector<double> frmRms;
    frmRms.reserve((numSamples - win) / hop + 1);
    double frmSum = 0.0;
    for (size_t start = 0; start + win <= numSamples; start += hop) {
        const double meanSq = (cumSq[start + win] - cumSq[start]) / static_cast<double>(win);
        const double r = std::sqrt(std::max(0.0, meanSq) + 1e-12);
        frmRms.push_back(r);
        frmSum += r;
    }
    if (frmRms.empty()) return false;

    const double frmMean = frmSum / static_cast<double>(frmRms.size());
    const double frmStd = populationStd(frmRms, frmMean);
    const double cv = frmStd / (frmMean + 1e-9);
    const double p10 = linearPercentile(frmRms, 10.0);
    const double p95 = linearPercentile(frmRms, 95.0);
    const double dynDb = 20.0 * std::log10((p95 + 1e-6) / (p10 + 1e-6));

    if (cv < 0.25 || dynDb < 6.0) return false;

    const double actThresh = 0.20 * std::max(p95, 1e-5);
    std::vector<double> actRms;
    actRms.reserve(frmRms.size());
    double actSum = 0.0;
    for (double r : frmRms) {
        if (r >= actThresh) {
            actRms.push_back(r);
            actSum += r;
        }
    }
    const std::vector<double>& actRef = (actRms.size() >= 5) ? actRms : frmRms;
    const double actMean = (actRms.size() >= 5) ? (actSum / static_cast<double>(actRms.size())) : frmMean;
    const double actCv = populationStd(actRef, actMean) / (actMean + 1e-9);
    const double ap10 = linearPercentile(actRef, 10.0);
    const double ap95 = linearPercentile(actRef, 95.0);
    const double actDyn = 20.0 * std::log10((ap95 + 1e-6) / (ap10 + 1e-6));

    const size_t M = frmRms.size();
    std::vector<double> env(M, 0.0);
    double envSqSum = 0.0;
    double envSum = 0.0;
    double altSum = 0.0;
    for (size_t t = 0; t < M; ++t) {
        const double e = frmRms[t] / (frmMean + 1e-9) - 1.0;
        env[t] = e;
        envSqSum += e * e;
        envSum += e;
        altSum += ((t & 1u) == 0u) ? e : -e;
    }
    const double totalSpec = 0.5 * (
        static_cast<double>(M) * envSqSum +
        envSum * envSum +
        ((M % 2u == 0u) ? (altSum * altSum) : 0.0)
    );
    const double dt = static_cast<double>(hop) / static_cast<double>(sampleRate);
    double bandSpec = 0.0;
    constexpr double kTwoPi = 6.28318530717958647692;
    const size_t maxBin = M / 2;
    for (size_t k = 1; k <= maxBin; ++k) {
        const double freq = static_cast<double>(k) / (static_cast<double>(M) * dt);
        if (freq < 1.5) continue;
        if (freq > 10.0) break;
        const double w = kTwoPi * static_cast<double>(k) / static_cast<double>(M);
        double re = 0.0;
        double im = 0.0;
        for (size_t t = 0; t < M; ++t) {
            const double ang = w * static_cast<double>(t);
            re += env[t] * std::cos(ang);
            im -= env[t] * std::sin(ang);
        }
        bandSpec += re * re + im * im;
    }
    const double mod = bandSpec / (totalSpec + 1e-9);

    if ((cv < 0.31 || dynDb < 7.0) && mod < 0.20) return false;
    if (actCv < 0.23 && actDyn < 5.65 && mod < 0.14) return false;
    if (actCv < 0.33 && mod < 0.12) return false;
    return true;
}

}  // namespace va_native
