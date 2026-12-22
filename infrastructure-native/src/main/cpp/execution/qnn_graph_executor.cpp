#include "execution/qnn_graph_executor.h"

#include <android/log.h>
#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdlib>
#include <dlfcn.h>
#include <filesystem>
#include <fstream>
#include <iterator>

namespace va_native {

namespace {

/**
 * QNN HTP performance configuration constants.
 * libva_graph_c.so (`va_graph_infer`) delegates to `LibAppBuilder::ModelInference(..., "burst", ...)`,
 * which executes `boostPerformance("burst")` (DCVS off, rpc_control_latency=100 us) before graph
 * execution and `resetPerformance()` on return. If a bridge exports optional `va_qnn_set_perf_profile`,
 * ScopedPerfGuard brackets execution with burst/balanced transitions cleanly.
 */
struct QnnPerfPolicy {
    static constexpr const char* kBurstProfile = "burst";
    static constexpr const char* kSustainedProfile = "sustained_high_performance";
    static constexpr const char* kBalancedProfile = "balanced";
    static constexpr const char* kIdleProfile = kBalancedProfile;
    static constexpr const char* kSetPerfProfileSymbol = "va_qnn_set_perf_profile";

    static const char* activeProfileFor(QnnThermalLevel level) noexcept {
        switch (level) {
            case QnnThermalLevel::Severe:
                return kBalancedProfile;
            case QnnThermalLevel::Throttling:
                return kSustainedProfile;
            case QnnThermalLevel::Normal:
            default:
                return kBurstProfile;
        }
    }
};

class ScopedPerfGuard {
public:
    using SetPerfFn = int (*)(const char* profile);
    ScopedPerfGuard(SetPerfFn fn, const char* activeProfile) noexcept : fn_(fn) {
        if (fn_ && activeProfile) fn_(activeProfile);
    }
    ~ScopedPerfGuard() {
        if (fn_) fn_(QnnPerfPolicy::kIdleProfile);
    }
    ScopedPerfGuard(const ScopedPerfGuard&) = delete;
    ScopedPerfGuard& operator=(const ScopedPerfGuard&) = delete;

private:
    SetPerfFn fn_;
};

void skipJsonWs(const std::string& s, size_t& pos) {
    while (pos < s.size() && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) ++pos;
}

bool parseJsonStr(const std::string& s, size_t& pos, std::string& out) {
    out.clear();
    skipJsonWs(s, pos);
    if (pos >= s.size() || s[pos] != '"') return false;
    ++pos;
    while (pos < s.size()) {
        const char c = s[pos++];
        if (c == '"') return true;
        if (c == '\\' && pos < s.size()) {
            const char esc = s[pos++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                default: out.push_back(esc); break;
            }
        } else {
            out.push_back(c);
        }
    }
    return false;
}

bool findMatchingBrace(const std::string& s, size_t openPos, char openCh, char closeCh, size_t& closePos) {
    if (openPos >= s.size() || s[openPos] != openCh) return false;
    int depth = 0;
    bool inStr = false;
    for (size_t i = openPos; i < s.size(); ++i) {
        const char c = s[i];
        if (inStr) {
            if (c == '\\') {
                ++i;
            } else if (c == '"') {
                inStr = false;
            }
            continue;
        }
        if (c == '"') {
            inStr = true;
        } else if (c == openCh) {
            ++depth;
        } else if (c == closeCh) {
            --depth;
            if (depth == 0) {
                closePos = i;
                return true;
            }
        }
    }
    return false;
}

bool findJsonFieldStart(const std::string& obj, const std::string& fieldName, size_t& valStart) {
    const std::string needle = "\"" + fieldName + "\"";
    size_t pos = 0;
    while ((pos = obj.find(needle, pos)) != std::string::npos) {
        size_t p = pos + needle.size();
        skipJsonWs(obj, p);
        if (p < obj.size() && obj[p] == ':') {
            ++p;
            skipJsonWs(obj, p);
            valStart = p;
            return true;
        }
        pos += needle.size();
    }
    return false;
}

std::vector<std::string> parseStringArrayField(const std::string& obj, const std::string& fieldName) {
    std::vector<std::string> out;
    size_t p = 0;
    if (!findJsonFieldStart(obj, fieldName, p) || p >= obj.size() || obj[p] != '[') return out;
    size_t closeArr = 0;
    if (!findMatchingBrace(obj, p, '[', ']', closeArr)) return out;
    size_t cur = p + 1;
    while (cur < closeArr) {
        skipJsonWs(obj, cur);
        if (cur >= closeArr) break;
        if (obj[cur] == ',') { ++cur; continue; }
        std::string val;
        if (!parseJsonStr(obj, cur, val)) break;
        out.push_back(std::move(val));
    }
    return out;
}

std::vector<std::vector<size_t>> parseShapesArrayField(const std::string& obj, const std::string& fieldName) {
    std::vector<std::vector<size_t>> out;
    size_t p = 0;
    if (!findJsonFieldStart(obj, fieldName, p) || p >= obj.size() || obj[p] != '[') return out;
    size_t closeOuter = 0;
    if (!findMatchingBrace(obj, p, '[', ']', closeOuter)) return out;
    size_t cur = p + 1;
    while (cur < closeOuter) {
        skipJsonWs(obj, cur);
        if (cur >= closeOuter) break;
        if (obj[cur] == ',') { ++cur; continue; }
        if (obj[cur] != '[') break;
        size_t closeInner = 0;
        if (!findMatchingBrace(obj, cur, '[', ']', closeInner)) break;
        std::vector<size_t> shape;
        size_t inner = cur + 1;
        while (inner < closeInner) {
            skipJsonWs(obj, inner);
            if (inner >= closeInner) break;
            if (obj[inner] == ',') { ++inner; continue; }
            char* endPtr = nullptr;
            const long long dim = std::strtoll(obj.c_str() + inner, &endPtr, 10);
            if (endPtr == obj.c_str() + inner) break;
            if (dim >= 0) shape.push_back(static_cast<size_t>(dim));
            inner = static_cast<size_t>(endPtr - obj.c_str());
        }
        out.push_back(std::move(shape));
        cur = closeInner + 1;
    }
    return out;
}

bool resolveBundleComponentAndBucket(
    const std::string& key,
    const std::string& modelPath,
    std::string& component,
    std::string& bucket
) {
    if (key.rfind("stt_fe_", 0) == 0) {
        component = "frontend";
        bucket = key.substr(7);
        return true;
    }
    if (key.rfind("stt_enc_", 0) == 0) {
        component = "encoder";
        bucket = key.substr(8);
        return true;
    }
    if (key.rfind("stt_dec_", 0) == 0) {
        component = "decoder";
        bucket = key.substr(8);
        return true;
    }
    const std::string stem = std::filesystem::path(modelPath).stem().string();
    if (stem == "frontend") component = "frontend";
    else if (stem == "encoder") component = "encoder";
    else if (stem == "decoder_kv" || stem == "decoder") component = "decoder";
    else if (stem == "detector") component = "detector";
    else if (stem == "classifier") component = "classifier";
    else return false;
    bucket.clear();
    return true;
}

bool loadNearestMetadataJson(const std::string& modelPath, std::string& rawOut) {
    namespace fs = std::filesystem;
    fs::path dir = fs::path(modelPath).parent_path();
    fs::path metaPath;
    for (int depth = 0; depth < 4 && !dir.empty(); ++depth) {
        const fs::path cand = dir / "metadata.json";
        if (fs::is_regular_file(cand)) {
            metaPath = cand;
            break;
        }
        dir = dir.parent_path();
    }
    if (metaPath.empty()) return false;
    std::ifstream ifs(metaPath, std::ios::binary);
    if (!ifs) return false;
    rawOut.assign((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());
    return true;
}

std::string extractBucketScope(const std::string& raw, const std::string& bucket) {
    if (bucket.empty()) return raw;
    size_t bucketsPos = 0;
    size_t bucketsEnd = 0;
    if (!findJsonFieldStart(raw, "buckets", bucketsPos) || bucketsPos >= raw.size() || raw[bucketsPos] != '{' ||
        !findMatchingBrace(raw, bucketsPos, '{', '}', bucketsEnd)) {
        return raw;
    }
    const std::string bucketsBody = raw.substr(bucketsPos, bucketsEnd - bucketsPos + 1);
    size_t bValStart = 0;
    size_t bEnd = 0;
    if (!findJsonFieldStart(bucketsBody, bucket, bValStart) || bValStart >= bucketsBody.size() ||
        bucketsBody[bValStart] != '{' || !findMatchingBrace(bucketsBody, bValStart, '{', '}', bEnd)) {
        return raw;
    }
    return bucketsBody.substr(bValStart, bEnd - bValStart + 1);
}

bool parseMetaFromBundleJson(const std::string& key, const std::string& modelPath, QnnGraphIoMeta& out) {
    out = QnnGraphIoMeta{};
    std::string component;
    std::string bucket;
    if (!resolveBundleComponentAndBucket(key, modelPath, component, bucket)) return false;

    std::string raw;
    if (!loadNearestMetadataJson(modelPath, raw)) return false;

    const std::string scopeObj = extractBucketScope(raw, bucket);
    out.inputNames = parseStringArrayField(scopeObj, component + "_in_names");
    out.inputShapes = parseShapesArrayField(scopeObj, component + "_in_shapes");
    out.outputNames = parseStringArrayField(scopeObj, component + "_out_names");
    out.outputShapes = parseShapesArrayField(scopeObj, component + "_out_shapes");

    if (out.inputShapes.empty() && component == "decoder") {
        out.inputNames = parseStringArrayField(scopeObj, "decoder_kv_inputs");
        out.outputNames = parseStringArrayField(scopeObj, "decoder_kv_outputs");
    }

    return !out.inputShapes.empty() && !out.outputShapes.empty();
}

#if defined(__ANDROID__)
/**
 * Matches the 168-byte scratch cache fields of Qualcomm AI Engine Direct Helper's `LibAppBuilder`
 * (`0x00..0xa8` on arm64-v8a libc++). `LibAppBuilder` has no virtual methods and stores active QNN
 * engines in its process-wide `g_qnnApp` map keyed by `model_name`, using `this` strictly to cache
 * per-query vectors. Declaring the exact field types ensures clean destructor teardown with zero leaks.
 */
struct AppBuilderScratch {
    std::vector<std::vector<size_t>> inputShapesCache;
    std::vector<std::vector<size_t>> outputShapesCache;
    std::vector<std::string> inputDataTypeCache;
    std::vector<std::string> outputDataTypeCache;
    std::string graphNameCache;
    std::vector<std::string> inputNamesCache;
    std::vector<std::string> outputNamesCache;
    void* trailingPad = nullptr;
};

bool queryMetaFromLiveAppBuilder(
    const std::string& libSearchDir,
    const std::string& key,
    QnnGraphIoMeta& out
) {
    out = QnnGraphIoMeta{};
    void* h = dlopen("libappbuilder.so", RTLD_NOW | RTLD_NOLOAD);
    if (!h && !libSearchDir.empty()) {
        const std::string full = libSearchDir + "/libappbuilder.so";
        h = dlopen(full.c_str(), RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen(full.c_str(), RTLD_NOW | RTLD_LOCAL);
    }
    if (!h) h = dlopen("libappbuilder.so", RTLD_NOW | RTLD_LOCAL);
    if (!h) return false;

    using GetShapesFn = std::vector<std::vector<size_t>> (*)(AppBuilderScratch*, std::string, size_t);
    using GetNamesFn = std::vector<std::string> (*)(AppBuilderScratch*, std::string, size_t);

    constexpr const char* kSymInShapes =
        "_ZN13LibAppBuilder14getInputShapesENSt6__ndk112basic_stringIcNS0_11char_traitsIcEENS0_9allocatorIcEEEEm";
    constexpr const char* kSymInNames =
        "_ZN13LibAppBuilder12getInputNameENSt6__ndk112basic_stringIcNS0_11char_traitsIcEENS0_9allocatorIcEEEEm";
    constexpr const char* kSymOutShapes =
        "_ZN13LibAppBuilder15getOutputShapesENSt6__ndk112basic_stringIcNS0_11char_traitsIcEENS0_9allocatorIcEEEEm";
    constexpr const char* kSymOutNames =
        "_ZN13LibAppBuilder13getOutputNameENSt6__ndk112basic_stringIcNS0_11char_traitsIcEENS0_9allocatorIcEEEEm";

    const auto getInShapes = reinterpret_cast<GetShapesFn>(dlsym(h, kSymInShapes));
    const auto getInNames = reinterpret_cast<GetNamesFn>(dlsym(h, kSymInNames));
    const auto getOutShapes = reinterpret_cast<GetShapesFn>(dlsym(h, kSymOutShapes));
    const auto getOutNames = reinterpret_cast<GetNamesFn>(dlsym(h, kSymOutNames));

    bool ok = false;
    if (getInShapes && getInNames && getOutShapes && getOutNames) {
        AppBuilderScratch scratch{};
        out.inputShapes = getInShapes(&scratch, key, 0);
        out.inputNames = getInNames(&scratch, key, 0);
        out.outputShapes = getOutShapes(&scratch, key, 0);
        out.outputNames = getOutNames(&scratch, key, 0);
        ok = !out.inputShapes.empty() && !out.outputShapes.empty();
    }
    dlclose(h);
    return ok;
}
#endif

}  // namespace

bool QnnGraphExecutor::configureLibrary(const std::string& libSearchDir) {
    std::lock_guard<std::mutex> lock(mu_);
    libSearchDir_ = libSearchDir;
    if (!bridgeHandle_) {
        const std::vector<std::string> names = {
            libSearchDir.empty() ? "" : (libSearchDir + "/libva_graph_c.so"),
            "libva_graph_c.so"
        };
        for (const auto& n : names) {
            if (n.empty()) continue;
            bridgeHandle_ = dlopen(n.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (bridgeHandle_) break;
        }
        if (!bridgeHandle_) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "dlopen libva_graph_c.so failed: %s", dlerror());
            return false;
        }

        initModelFn_ = reinterpret_cast<InitModelFn>(dlsym(bridgeHandle_, "va_graph_init"));
        inferModelFn_ = reinterpret_cast<InferModelFn>(dlsym(bridgeHandle_, "va_graph_infer"));
        destroyModelFn_ = reinterpret_cast<DestroyModelFn>(dlsym(bridgeHandle_, "va_graph_destroy"));
        freeOutputsFn_ = reinterpret_cast<FreeOutputsFn>(dlsym(bridgeHandle_, "va_graph_free_outputs"));
        probeHtpFn_ = reinterpret_cast<ProbeHtpFn>(dlsym(bridgeHandle_, "va_qnn_probe_htp_ready"));
        setPerfProfileFn_ = reinterpret_cast<SetPerfProfileFn>(dlsym(bridgeHandle_, QnnPerfPolicy::kSetPerfProfileSymbol));

        if (!initModelFn_ || !inferModelFn_ || !destroyModelFn_ || !freeOutputsFn_) {
            dlclose(bridgeHandle_);
            bridgeHandle_ = nullptr;
            initModelFn_ = nullptr;
            inferModelFn_ = nullptr;
            destroyModelFn_ = nullptr;
            freeOutputsFn_ = nullptr;
            probeHtpFn_ = nullptr;
            setPerfProfileFn_ = nullptr;
            return false;
        }
    }
    return true;
}

bool QnnGraphExecutor::probeLibrary(const std::string& soName) const {
    if (soName.empty()) return false;
    std::string searchDir;
    {
        std::lock_guard<std::mutex> lock(mu_);
        searchDir = libSearchDir_;
    }
    // Try bare soname first so Android's classloader linker namespace resolves DT_NEEDED siblings.
    void* h = dlopen(soName.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!h && !searchDir.empty()) {
        const std::string fullPath = searchDir + "/" + soName;
        h = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    }
    if (!h && soName == "libgeniex_plugin_qairt.so") {
        void* core = dlopen("libgeniex.so", RTLD_NOW | RTLD_LOCAL);
        if (core) {
            h = dlopen(soName.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (!h && !searchDir.empty()) {
                h = dlopen((searchDir + "/" + soName).c_str(), RTLD_NOW | RTLD_LOCAL);
            }
            if (h) {
                dlclose(h);
                dlclose(core);
                return true;
            }
            dlclose(core);
        }
    }
    if (h) {
        dlclose(h);
        return true;
    }
    return false;
}

bool QnnGraphExecutor::probeHtpReady(const std::string& htpBackendPath, const std::string& cdsprpcPath) const {
    ProbeHtpFn probeFn = nullptr;
    {
        std::lock_guard<std::mutex> lock(mu_);
        probeFn = probeHtpFn_;
    }
    // ABI of va_qnn_probe_htp_ready in libva_graph_c.so: returns 1 on valid HTP provider, 0 on failure.
    return probeFn && probeFn(htpBackendPath.c_str(), cdsprpcPath.c_str()) != 0;
}

bool QnnGraphExecutor::ensureLoaded(
    const std::string& key,
    const std::string& modelPath,
    const std::string& backendPath,
    const std::string& systemPath
) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!initModelFn_ || !inferModelFn_ || !std::filesystem::exists(modelPath)) return false;
    const std::string signature = modelPath + "|" + backendPath + "|" + systemPath;
    auto existing = loadedGraphs_.find(key);
    if (existing != loadedGraphs_.end()) {
        if (existing->second == signature) {
            return true;
        }
        if (destroyModelFn_) {
            destroyModelFn_(key.c_str());
        }
        loadedGraphs_.erase(existing);
        loadedMetas_.erase(key);
    }
    if (initModelFn_(key.c_str(), modelPath.c_str(), backendPath.c_str(), systemPath.c_str()) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "va_graph_init failed key=%s model=%s backend=%s", key.c_str(), modelPath.c_str(), backendPath.c_str());
        return false;
    }
    loadedGraphs_.emplace(key, signature);

    QnnGraphIoMeta parsedMeta;
    if (parseMetaFromBundleJson(key, modelPath, parsedMeta)) {
        loadedMetas_[key] = std::move(parsedMeta);
    }
#if defined(__ANDROID__)
    else if (queryMetaFromLiveAppBuilder(libSearchDir_, key, parsedMeta)) {
        loadedMetas_[key] = std::move(parsedMeta);
    }
#endif
    return true;
}

bool QnnGraphExecutor::getGraphIoMeta(const std::string& key, QnnGraphIoMeta& out) const {
    out = QnnGraphIoMeta{};
    std::lock_guard<std::mutex> lock(mu_);
    auto it = loadedMetas_.find(key);
    if (it == loadedMetas_.end()) {
        return false;
    }
    out = it->second;
    return !out.inputShapes.empty() && !out.outputShapes.empty();
}

void QnnGraphExecutor::setThermalLevel(QnnThermalLevel level) {
    thermalLevel_.store(static_cast<int>(level), std::memory_order_release);
    if (level == QnnThermalLevel::Severe) {
        std::unique_lock<std::mutex> lock(mu_, std::try_to_lock);
        if (lock.owns_lock() && setPerfProfileFn_) {
            setPerfProfileFn_(QnnPerfPolicy::kBalancedProfile);
        }
    }
}

bool QnnGraphExecutor::infer(
    const std::string& key,
    const float* const* inputs,
    const size_t* inputFloats,
    size_t inputCount,
    std::vector<std::vector<float>>& outputs
) {
    outputs.clear();
    std::lock_guard<std::mutex> lock(mu_);
    if (!inferModelFn_ || !freeOutputsFn_) return false;

    const auto thermalLevel = static_cast<QnnThermalLevel>(thermalLevel_.load(std::memory_order_acquire));
    const char* activeProfile = QnnPerfPolicy::activeProfileFor(thermalLevel);

    float** outPtrs = nullptr;
    size_t* outFloats = nullptr;
    size_t outCount = 0;
    const int rc = [&]() {
        ScopedPerfGuard perfGuard(setPerfProfileFn_, activeProfile);
        return inferModelFn_(key.c_str(), inputs, inputFloats, inputCount, &outPtrs, &outFloats, &outCount);
    }();
    if (rc != 0 || outCount == 0 || !outPtrs || !outFloats) {
        if (outPtrs) freeOutputsFn_(outPtrs, outFloats, outCount);
        return false;
    }

    outputs.resize(outCount);
    for (size_t i = 0; i < outCount; ++i) {
        if (outPtrs[i] && outFloats[i] > 0) {
            outputs[i].assign(outPtrs[i], outPtrs[i] + outFloats[i]);
        }
    }
    freeOutputsFn_(outPtrs, outFloats, outCount);
    return true;
}

void QnnGraphExecutor::unloadPrefix(const std::string& prefix) {
    std::lock_guard<std::mutex> lock(mu_);
    for (auto it = loadedGraphs_.begin(); it != loadedGraphs_.end();) {
        if (it->first.rfind(prefix, 0) != 0) { ++it; continue; }
        if (destroyModelFn_) destroyModelFn_(it->first.c_str());
        loadedMetas_.erase(it->first);
        it = loadedGraphs_.erase(it);
    }
}

void QnnGraphExecutor::unloadAll() {
    std::lock_guard<std::mutex> lock(mu_);
    if (destroyModelFn_) {
        for (const auto& kv : loadedGraphs_) {
            destroyModelFn_(kv.first.c_str());
        }
    }
    loadedGraphs_.clear();
    loadedMetas_.clear();
}

QnnGraphExecutor::~QnnGraphExecutor() {
    unloadAll();
    if (bridgeHandle_) {
        dlclose(bridgeHandle_);
        bridgeHandle_ = nullptr;
    }
}

}  // namespace va_native
