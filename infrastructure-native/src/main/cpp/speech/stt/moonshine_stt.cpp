#include "speech/stt/moonshine_stt.h"
#include "speech/stt/moonshine_chunker.h"
#include "speech/stt/moonshine_graph.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "runtime/native_utils.h"

#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <filesystem>

namespace va_native {
namespace {

using moonshine::SttBucketSpec;
constexpr int kSampleRate = 16000;
constexpr size_t kMinSamples = kSampleRate / 10;
constexpr size_t kTrailPad = kSampleRate * 300 / 1000;
constexpr size_t kFadeSamples = kSampleRate * 20 / 1000;
constexpr double kMinChunkRms = 0.0005;
constexpr double kMinMeanLogProb = -1.85;
constexpr float kRopeTheta = 10000.0f;

std::string resolveGraphPathInDirs(
    const std::vector<std::filesystem::path>& searchDirs,
    const std::string& stem,
    bool preferOnnx
) {
    namespace fs = std::filesystem;
    const std::vector<std::string> exts = preferOnnx
        ? std::vector<std::string>{".onnx"}
        : std::vector<std::string>{".bin", ".dlc"};
    for (const auto& ext : exts) {
        for (const auto& d : searchDirs) {
            const fs::path p = d / (stem + ext);
            if (fs::exists(p) && fs::file_size(p) > 0) return p.string();
        }
    }
    return "";
}

std::vector<SttBucketSpec> resolveSttBuckets(const std::filesystem::path& sttDir, bool preferOnnx) {
    namespace fs = std::filesystem;
    constexpr struct {
        const char* key;
        size_t fixedSamples;
        size_t encFrames;
        size_t maxSeqLen;
        bool allowRootFallback;
    } kDefs[] = {
        {"4.0s", 64000, 165, 64, false},
        {"10.14s", 162240, 421, 133, true},
    };
    std::vector<SttBucketSpec> out;
    for (const auto& def : kDefs) {
        std::vector<fs::path> dirs = {
            sttDir / "buckets" / def.key,
            sttDir / def.key,
            sttDir / "buckets" / def.key / "tier2_dlc",
            sttDir / "buckets" / def.key / "tier3_ort",
        };
        if (def.allowRootFallback) {
            dirs.push_back(sttDir);
            dirs.push_back(sttDir / "tier2_dlc");
            dirs.push_back(sttDir / "qnn-dlc");
            dirs.push_back(sttDir / "tier3_ort");
            dirs.push_back(sttDir / "ort");
            dirs.push_back(sttDir / "ort-onnx");
        }
        const std::string fe = resolveGraphPathInDirs(dirs, "frontend", preferOnnx);
        const std::string enc = resolveGraphPathInDirs(dirs, "encoder", preferOnnx);
        std::string dec = resolveGraphPathInDirs(dirs, "decoder_kv", preferOnnx);
        const bool isKv = !dec.empty();
        if (dec.empty()) {
            dec = resolveGraphPathInDirs(dirs, "decoder", preferOnnx);
        }
        if (!fe.empty() && !enc.empty() && !dec.empty()) {
            out.push_back({def.key, def.fixedSamples, def.encFrames, def.maxSeqLen, fe, enc, dec, isKv});
        }
    }
    return out;
}

bool supportsDynamicOrtVirtualBucket(
    OrtGraphExecutor& ort,
    const SttBucketSpec& base,
    const std::string& cpuBackendPath
) {
    const auto isOnnx = [](const std::string& p) {
        const std::string low = toLowerAscii(p);
        return low.size() >= 5 && low.compare(low.size() - 5, 5, ".onnx") == 0;
    };
    if (!isOnnx(base.feModel) || !isOnnx(base.encModel) || !isOnnx(base.decModel)) return false;

    const std::string feKey = "stt_fe_" + base.key;
    const std::string encKey = "stt_enc_" + base.key;
    const std::string decKey = "stt_dec_" + base.key;
    if (!ort.ensureLoaded(feKey, base.feModel, cpuBackendPath) ||
        !ort.ensureLoaded(encKey, base.encModel, cpuBackendPath) ||
        !ort.ensureLoaded(decKey, base.decModel, cpuBackendPath)) {
        return false;
    }

    const auto hasDynamicAxis = [](const OrtTensorMeta& m) {
        return std::any_of(m.shape.begin(), m.shape.end(), [](int64_t d) { return d <= 0; });
    };
    std::vector<OrtTensorMeta> feMetas, encMetas, decMetas;
    if (!ort.getInputMetas(feKey, feMetas) || feMetas.empty()) return false;
    if (!ort.getInputMetas(encKey, encMetas) || encMetas.empty()) return false;
    if (!ort.getInputMetas(decKey, decMetas) || decMetas.empty()) return false;

    if (!std::all_of(feMetas.begin(), feMetas.end(), [&](const OrtTensorMeta& m) {
            return m.numel() == 1 || hasDynamicAxis(m);
        })) {
        return false;
    }
    if (!std::all_of(encMetas.begin(), encMetas.end(), hasDynamicAxis)) {
        return false;
    }
    return std::any_of(decMetas.begin(), decMetas.end(), hasDynamicAxis);
}

bool isBinFile(const std::string& path) {
    const std::string low = toLowerAscii(path);
    return low.size() >= 4 && low.compare(low.size() - 4, 4, ".bin") == 0;
}

std::string resolveQnnBackendForArtifact(const std::string& artifactPath, const std::string& htpOrGpuPath, const std::string& cpuPath) {
    if (isBinFile(artifactPath)) {
        if (!htpOrGpuPath.empty() && toLowerAscii(htpOrGpuPath).find("qnnhtp") != std::string::npos) {
            return htpOrGpuPath;
        }
        namespace fs = std::filesystem;
        if (!htpOrGpuPath.empty()) {
            const fs::path htpSibling = fs::path(htpOrGpuPath).parent_path() / "libQnnHtp.so";
            if (fs::exists(htpSibling)) return htpSibling.string();
        }
        return htpOrGpuPath;
    }
    return cpuPath;
}

// The masked frontend uses three valid convolutions. The unmasked graph slices
// attention_mask[:, 0::384]. Clamp both to the selected bucket, including short tails.
size_t encodedFrames(size_t samples, bool masked, size_t limit) {
    constexpr size_t stride = 384;
    if (!masked) return std::clamp<size_t>((samples + stride - 1) / stride, 1, limit);
    const auto frames = [](size_t length, size_t kernel, size_t step) {
        return length >= kernel ? (length - kernel) / step + 1 : size_t{1};
    };
    const auto first = frames(samples, 127, 64);
    const auto second = frames(first, 7, 3);
    return std::clamp<size_t>(frames(second, 3, 2), 1, limit);
}

size_t tokenBudget(size_t samples, size_t sequenceLength) {
    constexpr double tokensPerSecond = 13.0;
    constexpr size_t minimum = 6;
    const double seconds = static_cast<double>(samples) / kSampleRate;
    return std::min(sequenceLength - 1, std::max(minimum, static_cast<size_t>(std::ceil(seconds * tokensPerSecond))));
}

bool audible(const float* pcm, size_t length) {
    if (length == 0) return false;
    double sum = 0.0;
    for (size_t i = 0; i < length; ++i) {
        const double sample = static_cast<double>(pcm[i]);
        sum += sample * sample;
    }
    return std::sqrt(sum / static_cast<double>(length)) >= kMinChunkRms;
}

const SttBucketSpec& chooseBucket(const std::vector<SttBucketSpec>& buckets, size_t samples) {
    for (const auto& bucket : buckets) {
        if (bucket.fixedSamples >= samples) return bucket;
    }
    return buckets.back();
}

// Preserve the order and status codes in the three stage records returned to the JNI adapter.
enum class Stage : size_t { Frontend = 0, Encoder = 1, Decoder = 2 };
enum class Status : int64_t { Started = 1, Loaded = 2, Executed = 3 };

class StageClock {
    using Clock = std::chrono::steady_clock;
    SttTrace& trace_;
    Clock::time_point mark_{};
public:
    explicit StageClock(SttTrace& trace) : trace_(trace) {}

    void begin(Stage stage) {
        trace_.state[static_cast<size_t>(stage)] = static_cast<int64_t>(Status::Started);
        mark_ = Clock::now();
    }

    void finish(Stage stage, Status status) {
        const auto id = static_cast<size_t>(stage);
        trace_.micros[id] += std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - mark_).count();
        trace_.state[id] = static_cast<int64_t>(status);
    }
};

struct InferenceBackend {
    QnnGraphExecutor& qnn;
    OrtGraphExecutor& ort;
    const std::string& primary;
    const std::string& cpu;
    const std::string& system;
};

struct BucketGraphs {
    const SttBucketSpec& bucket;
    const InferenceBackend& engine;
    const bool feOrt = isOnnxBackend(bucket.feModel) || isOnnxBackend(engine.cpu);
    const bool encOrt = isOnnxBackend(bucket.encModel) || isOnnxBackend(engine.primary);
    const bool decOrt = isOnnxBackend(bucket.decModel) || isOnnxBackend(engine.primary);
    const std::string feKey = "stt_fe_" + bucket.key;
    const std::string encKey = "stt_enc_" + bucket.key;
    const std::string decKey = "stt_dec_" + bucket.key;

    bool load(StageClock& timer) const {
        const auto frontend = resolveQnnBackendForArtifact(bucket.feModel, engine.primary, engine.cpu);
        return loadGraph(timer, Stage::Frontend, "frontend", feKey, bucket.feModel, feOrt, feOrt ? engine.cpu : frontend) &&
               loadGraph(timer, Stage::Encoder, "encoder", encKey, bucket.encModel, encOrt, engine.primary) &&
               loadGraph(timer, Stage::Decoder, "decoder", decKey, bucket.decModel, decOrt, engine.primary);
    }

    bool encode(StageClock& timer, const float* pcm, size_t length, bool fade, size_t valid,
                std::vector<float>& encoded, bool& masked) const {
        const auto count = std::min(length, bucket.fixedSamples);
        std::vector<float> audio(bucket.fixedSamples, 0.0f);
        std::memcpy(audio.data(), pcm, count * sizeof(float));
        if (fade) applyCosineFadeOut(audio, count, kFadeSamples);
        std::vector<float> attention(bucket.fixedSamples, 0.0f);
        std::fill_n(attention.begin(), valid, 1.0f);

        timer.begin(Stage::Frontend);
        std::vector<float> features;
        if (!moonshine::runMoonshineFrontend(engine.ort, engine.qnn, feKey, feOrt, audio, attention,
                                              valid, bucket.encFrames, features, masked)) return false;
        timer.finish(Stage::Frontend, Status::Executed);
        timer.begin(Stage::Encoder);
        if (!moonshine::runMoonshineEncoder(engine.ort, engine.qnn, encKey, encOrt, features, attention,
                                             bucket.encFrames, encoded)) return false;
        timer.finish(Stage::Encoder, Status::Executed);
        return true;
    }

private:
    bool loadGraph(StageClock& timer, Stage stage, const char* name, const std::string& key,
                   const std::string& model, bool useOrt, const std::string& backend) const {
        timer.begin(stage);
        const bool ok = useOrt ? engine.ort.ensureLoaded(key, model, backend)
                               : engine.qnn.ensureLoaded(key, model, backend, engine.system);
        if (!ok) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "MoonshineStt failed loading %s=%s backend=%s",
                                name, model.c_str(), backend.c_str());
            return false;
        }
        timer.finish(stage, Status::Loaded);
        return true;
    }
};

}  // namespace

void MoonshineStt::ensureRopeTablesUnlocked(size_t maxSeqLen, size_t rotaryDim, float theta) {
    if (ropeCos_.size() == maxSeqLen * rotaryDim) return;
    ropeCos_.assign(maxSeqLen * rotaryDim, 0.0f);
    ropeSin_.assign(maxSeqLen * rotaryDim, 0.0f);
    for (size_t pos = 0; pos < maxSeqLen; ++pos) {
        for (size_t i = 0; i < rotaryDim / 2; ++i) {
            const float freq = 1.0f / std::pow(theta, static_cast<float>(2 * i) / static_cast<float>(rotaryDim));
            const float angle = static_cast<float>(pos) * freq;
            const float c = std::cos(angle);
            const float s = std::sin(angle);
            ropeCos_[pos * rotaryDim + i] = c;
            ropeCos_[pos * rotaryDim + i + rotaryDim / 2] = c;
            ropeSin_[pos * rotaryDim + i] = s;
            ropeSin_[pos * rotaryDim + i + rotaryDim / 2] = s;
        }
    }
}

std::string MoonshineStt::transcribe(
    QnnGraphExecutor& qnn,
    OrtGraphExecutor& ort,
    const std::string& bundleDir,
    const std::string& gpuBackendPath,
    const std::string& cpuBackendPath,
    const std::string& systemPath,
    const float* pcm16k,
    size_t numSamples,
    std::atomic<bool>& abortFlag,
    bool* inferSucceeded,
    SttTrace& trace
) {
    trace = {};
    StageClock timer(trace);
    if (inferSucceeded) *inferSucceeded = false;
    std::lock_guard<std::mutex> lock(mu_);
    if (!pcm16k || numSamples < kMinSamples) {
        if (inferSucceeded) *inferSucceeded = true;
        return "";
    }

    namespace fs = std::filesystem;
    const fs::path sttDir = fs::path(bundleDir) / "moonshine-tiny-vi";
    const bool preferOnnx = isOnnxBackend(gpuBackendPath) || isOnnxBackend(cpuBackendPath);
    std::vector<SttBucketSpec> buckets = resolveSttBuckets(sttDir, preferOnnx);
    if (buckets.empty()) return "";
    if (preferOnnx && buckets.size() == 1 && buckets[0].key == "10.14s" &&
        supportsDynamicOrtVirtualBucket(ort, buckets[0], cpuBackendPath)) {
        SttBucketSpec fast = buckets[0];
        fast.key = "4.0s";
        fast.fixedSamples = 64000;
        fast.encFrames = 165;
        fast.maxSeqLen = 64;
        buckets.insert(buckets.begin(), std::move(fast));
    }

    tokenizer_.load(sttDir.string());
    if (tokenizer_.empty()) return "";
    if (!passesSpeechNoiseGate(pcm16k, numSamples, kSampleRate)) {
        if (inferSucceeded) *inferSucceeded = true;
        return "";
    }
    const InferenceBackend backend{qnn, ort, gpuBackendPath, cpuBackendPath, systemPath};
    const size_t maxBucketSamples = buckets.back().fixedSamples;
    const auto chunks = splitAudioSilenceWindows(pcm16k, numSamples, kSampleRate, maxBucketSamples, kTrailPad);
    std::string combined;
    size_t totalTokens = 0;

    for (const auto& ch : chunks) {
        if (abortFlag.load(std::memory_order_relaxed)) return "";
        const size_t chunkLen = ch.second - ch.first;
        const float* pcm = pcm16k + ch.first;
        if (!audible(pcm, chunkLen)) continue;

        const SttBucketSpec* activeBucket = &chooseBucket(buckets, chunkLen + kTrailPad);
        trace.kv = activeBucket->isKvCache;
        BucketGraphs graphs{*activeBucket, backend};
        if (!graphs.load(timer)) return "";
        ensureRopeTablesUnlocked(activeBucket->maxSeqLen, moonshine::kRotaryDim, kRopeTheta);

        auto valid = std::min(activeBucket->fixedSamples, chunkLen + kTrailPad);
        std::vector<float> encoded;
        bool masked = false;
        if (!graphs.encode(timer, pcm, chunkLen, ch.second < numSamples, valid, encoded, masked)) {
            if (activeBucket->fixedSamples < buckets.back().fixedSamples) {
                activeBucket = &buckets.back();
                trace.kv = activeBucket->isKvCache;
                BucketGraphs fallback{*activeBucket, backend};
                if (!fallback.load(timer)) return "";
                ensureRopeTablesUnlocked(activeBucket->maxSeqLen, moonshine::kRotaryDim, kRopeTheta);
                valid = std::min(activeBucket->fixedSamples, chunkLen + kTrailPad);
                encoded.clear();
                masked = false;
                if (!fallback.encode(timer, pcm, chunkLen, ch.second < numSamples, valid, encoded, masked)) return "";
                const moonshine::DecoderInput fallbackInput{
                    ort, qnn, fallback.decKey, fallback.decOrt, *activeBucket,
                    encodedFrames(valid, masked, activeBucket->encFrames), tokenBudget(valid, activeBucket->maxSeqLen),
                    ropeCos_, ropeSin_, encoded, tokenizer_.domainBiasTokens(), abortFlag
                };
                timer.begin(Stage::Decoder);
                moonshine::DecodedTokens tokens;
                if (!moonshine::decode(fallbackInput, tokens) || abortFlag.load(std::memory_order_relaxed)) return "";
                timer.finish(Stage::Decoder, Status::Executed);
                totalTokens += tokens.ids.size();
                if (tokens.meanLogProb() < kMinMeanLogProb) continue;
                const auto seg = tokenizer_.detokenize(tokens.ids, moonshine::kBosId, moonshine::kEosId);
                if (!seg.empty()) {
                    if (!combined.empty()) combined.push_back(' ');
                    combined.append(seg);
                }
                continue;
            }
            return "";
        }

        timer.begin(Stage::Decoder);
        const moonshine::DecoderInput input{
            ort, qnn, graphs.decKey, graphs.decOrt, *activeBucket,
            encodedFrames(valid, masked, activeBucket->encFrames), tokenBudget(valid, activeBucket->maxSeqLen),
            ropeCos_, ropeSin_, encoded, tokenizer_.domainBiasTokens(), abortFlag
        };
        moonshine::DecodedTokens tokens;
        if (!moonshine::decode(input, tokens) || abortFlag.load(std::memory_order_relaxed)) return "";
        timer.finish(Stage::Decoder, Status::Executed);
        totalTokens += tokens.ids.size();
        if (tokens.meanLogProb() < kMinMeanLogProb) continue;
        const auto seg = tokenizer_.detokenize(tokens.ids, moonshine::kBosId, moonshine::kEosId);
        if (!seg.empty()) {
            if (!combined.empty()) combined.push_back(' ');
            combined += seg;
        }
    }
    __android_log_print(
        ANDROID_LOG_INFO, "VaNative",
        "MoonshineStt complete chunks=%zu tokens=%zu chars=%zu",
        chunks.size(), totalTokens, combined.size()
    );
    if (inferSucceeded) *inferSucceeded = true;
    return combined;
}

}  // namespace va_native
