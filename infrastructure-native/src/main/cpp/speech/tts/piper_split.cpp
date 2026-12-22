#include "speech/tts/piper_split.h"
#include "speech/tts/piper_buckets.h"
#include "speech/tts/piper_dsp.h"
#include "runtime/native_utils.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"

#include <algorithm>
#include <cmath>
#include <initializer_list>
#include <random>
#include <utility>

namespace va_native::piper {
namespace {

std::string resolveBucketArtifact(const std::filesystem::path& dir, const std::string& stem) {
    namespace fs = std::filesystem;
    const std::vector<std::string> exts = {".bin", ".dlc", ".onnx"};
    const fs::path searchDirs[] = {dir, dir / "qnn-dlc", dir / "ort-onnx"};
    for (const auto& ext : exts) {
        for (const auto& d : searchDirs) {
            const fs::path p = d / (stem + ext);
            if (fs::exists(p) && fs::file_size(p) > 0) return p.string();
        }
    }
    return "";
}

bool isBinFile(const std::string& path) {
    const std::string low = toLowerAscii(path);
    return low.size() >= 4 && low.compare(low.size() - 4, 4, ".bin") == 0;
}

std::string resolveQnnBackend(const std::string& artifactPath, const std::string& preferredBackend, const std::string& fallbackCpu) {
    if (isBinFile(artifactPath)) {
        if (!preferredBackend.empty() && toLowerAscii(preferredBackend).find("qnnhtp") != std::string::npos) {
            return preferredBackend;
        }
        namespace fs = std::filesystem;
        for (const auto& hint : {preferredBackend, fallbackCpu}) {
            if (hint.empty()) continue;
            const fs::path htpSibling = fs::path(hint).parent_path() / "libQnnHtp.so";
            if (fs::exists(htpSibling)) return htpSibling.string();
        }
    }
    return preferredBackend;
}

struct Graph {
    std::string key;
    bool ort;
    bool loaded;
};

Graph load(const SplitRuntime& runtime, const std::filesystem::path& dir,
           const std::string& stage, const std::string& alias, int bucket, const std::string& backend) {
    const auto key = "piper_" + alias + "_" + std::to_string(bucket);
    const auto path = resolveBucketArtifact(dir, stage + "_" + std::to_string(bucket));
    const bool ort = isOnnxBackend(path) || isOnnxBackend(backend);
    const bool ready = ort ? runtime.ort.ensureLoaded(key, path, backend)
                           : runtime.qnn.ensureLoaded(key, path, resolveQnnBackend(path, backend, runtime.cpu), runtime.system);
    return {key, ort, ready};
}

std::vector<int> capacities(const std::filesystem::path& dir, const std::string& first, const std::string& second,
                            std::initializer_list<int> buckets) {
    std::vector<int> available;
    for (const int size : buckets) {
        const auto suffix = "_" + std::to_string(size);
        if (!resolveBucketArtifact(dir, first + suffix).empty() &&
            !resolveBucketArtifact(dir, second + suffix).empty()) available.push_back(size);
    }
    return available;
}

using Tensor = std::vector<float>;

struct Acoustic {
    Tensor encoded;
    Tensor mean;
    Tensor logs;
    Tensor mask;

    bool valid(int capacity) const {
        const size_t plane = static_cast<size_t>(kLatentChannels) * capacity;
        return finiteTensor(encoded, plane) && finiteTensor(mean, plane) &&
               finiteTensor(logs, plane) && finiteTensor(mask, capacity);
    }
};

Acoustic acoustic(const SplitRuntime& runtime, const Graph& model, int capacity, const std::vector<int64_t>& ids) {
    Tensor input(capacity);
    std::copy(ids.begin(), ids.end(), input.begin());
    const float count = static_cast<float>(ids.size());
    if (!model.ort) {
        const float* data[] = {input.data(), &count};
        const size_t sizes[] = {input.size(), 1};
        std::vector<Tensor> outputs;
        if (!runtime.qnn.infer(model.key, data, sizes, 2, outputs) || outputs.size() < 4) return {};
        return {std::move(outputs[0]), std::move(outputs[1]), std::move(outputs[2]), std::move(outputs[3])};
    }
    std::vector<OrtTensorOutput> outputs;
    if (!runtime.ort.infer(model.key, {
            {"input", input.data(), input.size(), {1, capacity}},
            {"input_lengths", &count, 1, {1}}
        }, outputs) || outputs.size() < 4) return {};
    // Named exports may be reordered. Never reinterpret a partial named result as positional.
    const auto take = [&](const char* role, const char* alias) -> Tensor {
        for (auto& slot : outputs) if (slot.name == role || slot.name == alias) return std::move(slot.data);
        return {};
    };
    return {take("encoded", "output_0"), take("mean", "output_1"),
            take("logs", "output_2"), take("text_mask", "output_3")};
}

Tensor duration(const SplitRuntime& runtime, const Graph& model, const Acoustic& text,
                const SynthesisScales& scales, const Tensor& noise) {
    if (model.ort) {
        std::vector<OrtTensorOutput> outputs;
        if (!runtime.ort.infer(model.key, {
                {"encoded", text.encoded.data(), text.encoded.size()},
                {"text_mask", text.mask.data(), text.mask.size()},
                {"duration_noise", noise.data(), noise.size()},
                {"scales", scales.values.data(), scales.values.size(), {3}}
            }, outputs) || outputs.empty()) return {};
        return std::move(outputs[0].data);
    }
    // QNN exports put scales before noise. ORT uses names.
    const float* data[] = {text.encoded.data(), text.mask.data(), scales.values.data(), noise.data()};
    const size_t sizes[] = {text.encoded.size(), text.mask.size(), scales.values.size(), noise.size()};
    std::vector<Tensor> outputs;
    if (!runtime.qnn.infer(model.key, data, sizes, 4, outputs) || outputs.empty()) return {};
    return std::move(outputs[0]);
}

struct NoiseSource {
    // Keep duration and latent draws on one stream, in export order.
    std::mt19937 generator{42u};
    std::normal_distribution<float> normal{0.f, 1.f};
    float next() { return normal(generator); }
};

Tensor sampleLatent(const Acoustic& text, int textCapacity, const Alignment& plan, float noise, NoiseSource& rng) {
    Tensor latent(static_cast<size_t>(kLatentChannels) * plan.capacity);
    int cursor = 0;
    for (size_t t = 0; t < plan.frames.size(); ++t) {
        float sigma[kLatentChannels];
        for (int c = 0; c < kLatentChannels; ++c) {
            sigma[c] = std::exp(text.logs[c * textCapacity + t]) * noise;
            if (!std::isfinite(sigma[c])) return {};
        }
        for (int rep = 0; rep < plan.frames[t]; ++rep, ++cursor) {
            for (int c = 0; c < kLatentChannels; ++c) {
                const float value = text.mean[c * textCapacity + t] + rng.next() * sigma[c];
                if (!std::isfinite(value)) return {};
                latent[c * plan.capacity + cursor] = value;
            }
        }
    }
    return latent;
}

Tensor flowDecode(const SplitRuntime& runtime, const Graph& flow, const Tensor& latent, const Alignment& plan) {
    Tensor mask(plan.capacity);
    std::fill_n(mask.begin(), plan.length, 1.f);
    if (flow.ort) {
        std::vector<OrtTensorOutput> outputs;
        if (!runtime.ort.infer(flow.key, {
                {"latent", latent.data(), latent.size()},
                {"mask", mask.data(), mask.size()}
            }, outputs) || outputs.empty()) return {};
        return std::move(outputs[0].data);
    }
    const float* data[] = {latent.data(), mask.data()};
    const size_t sizes[] = {latent.size(), mask.size()};
    std::vector<Tensor> outputs;
    if (!runtime.qnn.infer(flow.key, data, sizes, 2, outputs) || outputs.empty()) return {};
    return std::move(outputs[0]);
}

Tensor vocode(const SplitRuntime& runtime, const Graph& vocoder, const Tensor& decoded) {
    if (vocoder.ort) {
        std::vector<OrtTensorOutput> outputs;
        if (!runtime.ort.infer(vocoder.key, {{"decoded", decoded.data(), decoded.size()}}, outputs) ||
            outputs.empty()) return {};
        return std::move(outputs[0].data);
    }
    const float* data[] = {decoded.data()};
    const size_t sizes[] = {decoded.size()};
    std::vector<Tensor> outputs;
    if (!runtime.qnn.infer(vocoder.key, data, sizes, 1, outputs) || outputs.empty()) return {};
    return std::move(outputs[0]);
}

}  // namespace

std::vector<int16_t> synthesizeSplit(const SplitRuntime& runtime, const std::filesystem::path& directory,
                                     const std::vector<int64_t>& ids, const SynthesisScales& scales,
                                     char punctuation) {
    const auto textSizes = capacities(directory, "acoustic", "duration", {128, 256, 512});
    const int capacity = fitBucket(ids.size(), textSizes);
    if (!capacity) return {};
    const auto frameSizes = capacities(directory, "flow", "vocoder", {256, 512, 1024, 1536});
    if (frameSizes.empty()) return {};
    const int length = static_cast<int>(ids.size());
    const auto encoder = load(runtime, directory, "acoustic", "ac", capacity, runtime.cpu);
    if (!encoder.loaded) return {};
    const auto predictor = load(runtime, directory, "duration", "dur", capacity, runtime.cpu);
    if (!predictor.loaded) return {};

    Alignment plan;
    Tensor latent;
    {
        const auto features = acoustic(runtime, encoder, capacity, ids);
        if (!features.valid(capacity)) return {};
        NoiseSource rng;
        const auto noise = durationNoise(length, capacity, [&] { return rng.next(); });
        const auto timing = duration(runtime, predictor, features, scales, noise);
        plan = alignFrames(length, capacity, timing, features.mask, scales.length(), frameSizes);
        if (!plan.capacity) return {};
        latent = sampleLatent(features, capacity, plan, scales.noise(), rng);
        if (latent.empty()) return {};
    }  // Release acoustic tensors before allocating decoder outputs.

    const auto flow = load(runtime, directory, "flow", "flow", plan.capacity, runtime.gpu);
    if (!flow.loaded) return {};
    const auto vocoder = load(runtime, directory, "vocoder", "voc", plan.capacity, runtime.cpu);
    if (!vocoder.loaded) return {};
    const auto decoded = flowDecode(runtime, flow, latent, plan);
    if (!finiteTensor(decoded, latent.size())) return {};
    const auto wave = vocode(runtime, vocoder, decoded);
    const auto count = pcmLength(plan.length, plan.capacity, wave.size());
    if (!count) return {};
    return piper_dsp::normalizeToPcm16(wave.data(), count, punctuation);
}

}  // namespace va_native::piper
