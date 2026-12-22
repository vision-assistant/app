#include "speech/tts/piper_tts.h"
#include "runtime/native_utils.h"
#include "speech/tts/piper_split.h"
#include "speech/tts/piper_dsp.h"
#include "speech/tts/piper_text_vi.h"
#include "speech/tts/espeak_phonemizer.h"
#include "execution/ort_graph_executor.h"

#include <algorithm>
#include <cmath>
#include <filesystem>

namespace va_native {

namespace {

std::string resolveOrtBackend(const std::string& gpuBackend, const std::string& cpuBackend) {
    if (isOnnxBackend(cpuBackend)) return cpuBackend;
    if (isOnnxBackend(gpuBackend)) return gpuBackend;
    namespace fs = std::filesystem;
    for (const auto& hint : {cpuBackend, gpuBackend}) {
        if (hint.empty()) continue;
        const fs::path ortSibling = fs::path(hint).parent_path() / "libonnxruntime.so";
        if (fs::exists(ortSibling)) return ortSibling.string();
    }
    return "libonnxruntime.so";
}

using piper_dsp::Narration;

std::filesystem::path findPreferredMonoOnnx(const std::filesystem::path& piperDir) {
    namespace fs = std::filesystem;
    const std::vector<fs::path> searchDirs = {
        piperDir,
        piperDir / "ort",
        piperDir / "ort-onnx",
        piperDir / "tier3_ort",
    };
    const std::vector<std::string> preferredNames = {
        "piper_onnx_native_fp16.onnx",
        "piper_onnx_native.onnx",
    };
    for (const auto& name : preferredNames) {
        for (const auto& d : searchDirs) {
            const fs::path cand = d / name;
            if (fs::exists(cand) && fs::file_size(cand) > 0) return cand;
        }
    }
    for (const auto& d : searchDirs) {
        if (!fs::exists(d) || !fs::is_directory(d)) continue;
        for (const auto& e : fs::directory_iterator(d)) {
            if (!e.is_regular_file() || e.path().extension() != ".onnx") continue;
            if (toLowerAscii(e.path().filename().string()).find("fp16") != std::string::npos) return e.path();
        }
    }
    for (const auto& d : searchDirs) {
        if (!fs::exists(d) || !fs::is_directory(d)) continue;
        for (const auto& e : fs::directory_iterator(d)) {
            if (e.is_regular_file() && e.path().extension() == ".onnx") return e.path();
        }
    }
    return {};
}

int punctuateShortClause(std::string& normalizedClause) {
    int wordCount = 0;
    int nonWsChars = 0;
    bool inWord = false;
    for (size_t pos = 0; pos < normalizedClause.size();) {
        const uint32_t cp = decodeUtf8Codepoint(normalizedClause, pos);
        const bool isWs = (cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r' || cp == 0x00A0u);
        if (isWs) {
            inWord = false;
        } else {
            ++nonWsChars;
            if (!inWord) {
                ++wordCount;
                inWord = true;
            }
        }
    }
    if ((wordCount <= Narration::kShortPunctMaxWords || nonWsChars < Narration::kShortPunctMaxNonWsChars) &&
        !normalizedClause.empty()) {
        const char back = normalizedClause.back();
        if (back != '.' && back != '?' && back != '!' && back != ':' && back != ';') {
            if (back == ',') normalizedClause.back() = '.';
            else normalizedClause.push_back('.');
        }
    }
    return wordCount;
}

piper::SynthesisScales scalesFor(int words, float requestedLength) {
    const float base = words <= Narration::kShortClauseMaxWords ? Narration::kShortClauseLength : Narration::kLength;
    const float length = std::isfinite(requestedLength) && requestedLength > 0.f ? requestedLength : 1.f;
    return {{Narration::kNoise, std::clamp(base * length, Narration::kMinLengthScale, Narration::kMaxLengthScale),
             Narration::kDurationNoise}};
}

std::vector<int16_t> runMonoOnnx(OrtGraphExecutor& ort, const std::filesystem::path& path, const std::string& backend,
                                 const std::vector<int64_t>& ids, const piper::SynthesisScales& scales,
                                 char punctuation) {
    constexpr auto key = "piper_mono";
    if (path.empty() || !std::filesystem::exists(path) || !ort.ensureLoaded(key, path.string(), backend)) return {};
    const std::vector<float> input(ids.begin(), ids.end());
    const float length = static_cast<float>(input.size());
    std::vector<OrtTensorOutput> outputs;
    if (!ort.infer(key, {
            {"input", input.data(), input.size(), {1, static_cast<int64_t>(input.size())}},
            {"input_lengths", &length, 1, {1}},
            {"scales", scales.values.data(), scales.values.size(), {3}}
        }, outputs) || outputs.empty() || outputs[0].data.empty()) return {};
    const auto& samples = outputs[0].data;
    return piper_dsp::normalizeToPcm16(samples.data(), samples.size(), punctuation);
}

}  // namespace

std::vector<int16_t> PiperTts::synthesizeClause(
    QnnGraphExecutor& qnn,
    OrtGraphExecutor& ort,
    EspeakPhonemizer& espeak,
    const std::string& bundleDir,
    const std::string& gpuBackendPath,
    const std::string& cpuBackendPath,
    const std::string& systemPath,
    const std::string& clauseVi,
    float lengthScale
) {
    std::lock_guard<std::mutex> lock(mu_);
    std::string normalizedClause = normalizeVietnameseText(clauseVi);
    if (!hasSpeakableText(normalizedClause)) return {};

    const int wordCount = punctuateShortClause(normalizedClause);
    const std::string ipa = espeak.phonemizeVi(normalizedClause);
    if (ipa.empty()) return {};

    namespace fs = std::filesystem;
    const fs::path piperDir = fs::path(bundleDir) / "piper-vie";
    if (!phonemes_.load(piperDir.string())) return {};

    const std::vector<int64_t> phonemeIds = phonemes_.encode(ipa);
    if (phonemeIds.empty()) return {};

    const bool preferOnnx = isOnnxBackend(gpuBackendPath) || isOnnxBackend(cpuBackendPath);
    const auto scales = scalesFor(wordCount, lengthScale);
    const char punctuation = normalizedClause.empty() ? '.' : normalizedClause.back();
    const auto mono = findPreferredMonoOnnx(piperDir);
    const auto renderMono = [&] {
        return runMonoOnnx(ort, mono, resolveOrtBackend(gpuBackendPath, cpuBackendPath),
                           phonemeIds, scales, punctuation);
    };

    if (preferOnnx) return renderMono();
    if (toLowerAscii(mono.filename().string()).find("fp16") != std::string::npos) {
        auto pcm = renderMono();
        if (!pcm.empty()) return pcm;
    }

    const piper::SplitRuntime runtime{qnn, ort, gpuBackendPath, cpuBackendPath, systemPath};
    auto pcm = piper::synthesizeSplit(runtime, piperDir, phonemeIds, scales, punctuation);
    if (pcm.empty()) return renderMono();
    return pcm;
}

}  // namespace va_native
