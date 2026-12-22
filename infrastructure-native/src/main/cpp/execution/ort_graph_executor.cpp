#include "execution/ort_graph_executor.h"

#include <android/log.h>
#include <cmath>
#include <dlfcn.h>
#include <filesystem>

#define ORT_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VaOrt", __VA_ARGS__)
#include "execution/ort_c_api_stub.h"

namespace va_native {

namespace {

bool checkStatus(const OrtApi* api, OrtStatus* st, const char* context) {
    if (!st) return true;
    const char* msg = (api && api->GetErrorMessage) ? api->GetErrorMessage(st) : "unknown";
    ORT_LOGE("%s: %s", context, msg ? msg : "unknown");
    if (api && api->ReleaseStatus) api->ReleaseStatus(st);
    return false;
}

OrtDataType mapDtype(ONNXTensorElementDataType t) {
    switch (t) {
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT: return OrtDataType::Float;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64: return OrtDataType::Int64;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32: return OrtDataType::Int32;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL: return OrtDataType::Bool;
        case ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16: return OrtDataType::Float16;
        default: return OrtDataType::Unknown;
    }
}

float fp16ToFp32(uint16_t h) {
    const uint32_t s = static_cast<uint32_t>(h & 0x8000u) << 16;
    const uint32_t e = (h >> 10) & 0x1Fu;
    const uint32_t m = h & 0x3FFu;
    uint32_t f = 0;
    if (e == 0) {
        if (m != 0) {
            uint32_t mant = m;
            uint32_t exp = 127 - 15 + 1;
            while ((mant & 0x400u) == 0) { mant <<= 1; --exp; }
            f = s | (exp << 23) | ((mant & 0x3FFu) << 13);
        } else {
            f = s;
        }
    } else if (e == 31) {
        f = s | 0x7F800000u | (m << 13);
    } else {
        f = s | ((e + (127 - 15)) << 23) | (m << 13);
    }
    float out = 0.0f;
    std::memcpy(&out, &f, sizeof(float));
    return out;
}

uint16_t fp32ToFp16(float value) {
    uint32_t f = 0;
    std::memcpy(&f, &value, sizeof(float));
    const uint32_t sign = (f >> 16) & 0x8000u;
    const uint32_t mant = f & 0x007FFFFFu;
    const int32_t exp = static_cast<int32_t>((f >> 23) & 0xFFu) - 127 + 15;
    if (exp <= 0) {
        if (exp < -10) return static_cast<uint16_t>(sign);
        const uint32_t m = mant | 0x00800000u;
        const uint32_t shift = static_cast<uint32_t>(14 - exp);
        return static_cast<uint16_t>(sign | (m >> shift));
    }
    if (exp >= 31) {
        return static_cast<uint16_t>(sign | 0x7C00u | (mant ? 0x0200u : 0u));
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

struct InputScratch {
    std::vector<float> f32;
    std::vector<int64_t> i64;
    std::vector<int32_t> i32;
    std::vector<uint8_t> u8;
    std::vector<uint16_t> f16;
};

struct OrtxPolicy {
    static constexpr uint32_t kMinConfigEntryApiVersion = 10u;
    static constexpr uint32_t kMinXnnpackApiVersion = 14u;
    static constexpr int kXnnOrtIntraThreads = 1;
    static constexpr int kXnnOrtInterThreads = 1;
    static constexpr int kCpuIntraThreads = 4;
    static constexpr int kCpuInterThreads = 1;
    static constexpr const char* kCfgDenormalKey = "session.set_denormal_as_zero";
    static constexpr const char* kCfgSpinningKey = "session.intra_op.allow_spinning";
    static constexpr const char* kCfgArenaShrinkageKey = "session.memory.enable_memory_arena_shrinkage";
    static constexpr const char* kCfgArenaShrinkageValue = "cpu:0";
    static constexpr const char* kCfgEnabled = "1";
    static constexpr const char* kCfgDisabled = "0";
    static constexpr const char* kXnnProviderName = "XNNPACK";
    static constexpr const char* kXnnIntraThreadsKey = "intra_op_num_threads";
    static constexpr const char* kXnnIntraThreadsVal = "4";
};

bool resolveOrtInputShape(
    const OrtTensorMeta& meta,
    const OrtTensorInput& matched,
    std::vector<int64_t>& concreteShape
) {
    if (!matched.shape.empty()) {
        size_t explicitProd = 1;
        for (int64_t d : matched.shape) {
            if (d <= 0) return false;
            explicitProd *= static_cast<size_t>(d);
        }
        if (explicitProd != matched.numFloats) return false;
        concreteShape = matched.shape;
        return true;
    }
    concreteShape = meta.shape;
    if (concreteShape.empty()) {
        concreteShape.push_back(static_cast<int64_t>(matched.numFloats));
        return true;
    }
    int dynCount = 0;
    for (int64_t d : concreteShape) {
        if (d <= 0) ++dynCount;
    }
    if (dynCount >= 2 && concreteShape[0] <= 0) {
        concreteShape[0] = 1;
    }
    int dynIdx = -1;
    size_t knownProd = 1;
    for (size_t d = 0; d < concreteShape.size(); ++d) {
        if (concreteShape[d] <= 0) {
            if (dynIdx >= 0) return false;
            dynIdx = static_cast<int>(d);
        } else {
            knownProd *= static_cast<size_t>(concreteShape[d]);
        }
    }
    if (dynIdx >= 0) {
        if (knownProd == 0 || (matched.numFloats % knownProd) != 0) return false;
        concreteShape[dynIdx] = static_cast<int64_t>(matched.numFloats / knownProd);
        return true;
    }
    return knownProd == matched.numFloats;
}

bool createOrtInputTensor(
    const OrtApi* api,
    const OrtMemoryInfo* cpuMemInfo,
    const OrtTensorMeta& meta,
    const OrtTensorInput& matched,
    const std::vector<int64_t>& concreteShape,
    InputScratch& scratch,
    OrtValue*& outVal
) {
    OrtStatus* st = nullptr;
    if (meta.dtype == OrtDataType::Int64) {
        scratch.i64.resize(matched.numFloats);
        for (size_t k = 0; k < matched.numFloats; ++k) scratch.i64[k] = static_cast<int64_t>(std::llround(matched.data[k]));
        st = api->CreateTensorWithDataAsOrtValue(cpuMemInfo, scratch.i64.data(), scratch.i64.size() * sizeof(int64_t),
                                                  concreteShape.data(), concreteShape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &outVal);
    } else if (meta.dtype == OrtDataType::Int32) {
        scratch.i32.resize(matched.numFloats);
        for (size_t k = 0; k < matched.numFloats; ++k) scratch.i32[k] = static_cast<int32_t>(std::llround(matched.data[k]));
        st = api->CreateTensorWithDataAsOrtValue(cpuMemInfo, scratch.i32.data(), scratch.i32.size() * sizeof(int32_t),
                                                  concreteShape.data(), concreteShape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32, &outVal);
    } else if (meta.dtype == OrtDataType::Bool) {
        scratch.u8.resize(matched.numFloats);
        for (size_t k = 0; k < matched.numFloats; ++k) scratch.u8[k] = (matched.data[k] != 0.0f) ? 1u : 0u;
        st = api->CreateTensorWithDataAsOrtValue(cpuMemInfo, scratch.u8.data(), scratch.u8.size(),
                                                  concreteShape.data(), concreteShape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL, &outVal);
    } else if (meta.dtype == OrtDataType::Float16) {
        scratch.f16.resize(matched.numFloats);
        for (size_t k = 0; k < matched.numFloats; ++k) scratch.f16[k] = fp32ToFp16(matched.data[k]);
        st = api->CreateTensorWithDataAsOrtValue(cpuMemInfo, scratch.f16.data(), scratch.f16.size() * sizeof(uint16_t),
                                                  concreteShape.data(), concreteShape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &outVal);
    } else {
        scratch.f32.assign(matched.data, matched.data + matched.numFloats);
        st = api->CreateTensorWithDataAsOrtValue(cpuMemInfo, scratch.f32.data(), scratch.f32.size() * sizeof(float),
                                                  concreteShape.data(), concreteShape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &outVal);
    }
    return checkStatus(api, st, "CreateInputTensor") && outVal != nullptr;
}

void collectOrtOutputValues(
    const OrtApi* api,
    const std::vector<OrtTensorMeta>& outMetas,
    const std::vector<OrtValue*>& outValues,
    std::vector<OrtTensorOutput>& outputs
) {
    outputs.resize(outValues.size());
    for (size_t i = 0; i < outValues.size(); ++i) {
        outputs[i].name = outMetas[i].name;
        OrtValue* ov = outValues[i];
        if (!ov) continue;
        OrtTensorTypeAndShapeInfo* info = nullptr;
        void* rawData = nullptr;
        if (checkStatus(api, api->GetTensorTypeAndShape(ov, &info), "GetOutShape") && info) {
            ONNXTensorElementDataType elemType = ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
            size_t dimsCount = 0;
            size_t elemCount = 0;
            checkStatus(api, api->GetTensorElementType(info, &elemType), "GetOutElemType");
            if (checkStatus(api, api->GetDimensionsCount(info, &dimsCount), "GetOutDimsCount") && dimsCount > 0) {
                outputs[i].shape.resize(dimsCount);
                checkStatus(api, api->GetDimensions(info, outputs[i].shape.data(), dimsCount), "GetOutDims");
            }
            checkStatus(api, api->GetTensorShapeElementCount(info, &elemCount), "GetOutElemCount");
            api->ReleaseTensorTypeAndShapeInfo(info);

            if (elemCount > 0 && checkStatus(api, api->GetTensorMutableData(ov, &rawData), "GetOutData") && rawData) {
                outputs[i].data.resize(elemCount);
                if (elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
                    std::memcpy(outputs[i].data.data(), rawData, elemCount * sizeof(float));
                } else if (elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64) {
                    const auto* p = static_cast<const int64_t*>(rawData);
                    for (size_t k = 0; k < elemCount; ++k) outputs[i].data[k] = static_cast<float>(p[k]);
                } else if (elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32) {
                    const auto* p = static_cast<const int32_t*>(rawData);
                    for (size_t k = 0; k < elemCount; ++k) outputs[i].data[k] = static_cast<float>(p[k]);
                } else if (elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL || elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8) {
                    const auto* p = static_cast<const uint8_t*>(rawData);
                    for (size_t k = 0; k < elemCount; ++k) outputs[i].data[k] = static_cast<float>(p[k]);
                } else if (elemType == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16) {
                    const auto* p = static_cast<const uint16_t*>(rawData);
                    for (size_t k = 0; k < elemCount; ++k) outputs[i].data[k] = fp16ToFp32(p[k]);
                }
            }
        }
        api->ReleaseValue(ov);
    }
}

}  // namespace

bool OrtGraphExecutor::configureLibrary(const std::string& libSearchDir) {
    std::lock_guard<std::mutex> lock(mu_);
    libSearchDir_ = libSearchDir;
    return true;
}

bool OrtGraphExecutor::ensureApiInitializedUnlocked(const std::string& /*hintPath*/) {
    if (api_ && env_ && cpuMemInfo_ && defaultAlloc_) return true;

    namespace fs = std::filesystem;
    std::vector<std::string> candidates;
    if (!libSearchDir_.empty()) {
        candidates.push_back((fs::path(libSearchDir_) / "libonnxruntime.so").string());
    }
    candidates.push_back("libonnxruntime.so");

    if (!libHandle_) {
        for (const auto& c : candidates) {
            if (c.empty()) continue;
            libHandle_ = dlopen(c.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (libHandle_) break;
        }
    }
    if (!libHandle_) return false;

    auto getBase = reinterpret_cast<OrtGetApiBaseFn>(dlsym(libHandle_, "OrtGetApiBase"));
    if (!getBase) return false;
    const OrtApiBase* base = getBase();
    if (!base || !base->GetApi) return false;

    const char* ortVerStr = base->GetVersionString ? base->GetVersionString() : "unknown";
    apiVersion_ = 0;
    for (uint32_t ver : {22u, 20u, 19u, 18u, 17u, 14u, 1u}) {
        api_ = base->GetApi(ver);
        if (api_) {
            apiVersion_ = ver;
            break;
        }
    }
    if (!api_) return false;
    __android_log_print(ANDROID_LOG_INFO, "VaOrt", "Initialized ONNX Runtime version=%s api=%u",
                        ortVerStr ? ortVerStr : "unknown", apiVersion_);

    if (!env_ && !checkStatus(api_, api_->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "VaOrt", &env_), "CreateEnv")) {
        return false;
    }
    if (!cpuMemInfo_ && !checkStatus(api_, api_->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &cpuMemInfo_), "CreateCpuMemoryInfo")) {
        return false;
    }
    if (!defaultAlloc_ && !checkStatus(api_, api_->GetAllocatorWithDefaultOptions(&defaultAlloc_), "GetAllocatorWithDefaultOptions")) {
        return false;
    }
    return true;
}

OrtTensorMeta OrtGraphExecutor::inspectTypeInfoUnlocked(void* rawTypeInfo, const std::string& name) const {
    OrtTensorMeta meta;
    meta.name = name;
    auto* typeInfo = static_cast<OrtTypeInfo*>(rawTypeInfo);
    if (!typeInfo || !api_) return meta;

    const OrtTensorTypeAndShapeInfo* tensorInfo = nullptr;
    if (checkStatus(api_, api_->CastTypeInfoToTensorInfo(typeInfo, &tensorInfo), "CastTypeInfo") && tensorInfo) {
        ONNXTensorElementDataType elemType = ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
        if (checkStatus(api_, api_->GetTensorElementType(tensorInfo, &elemType), "GetTensorElementType")) {
            meta.dtype = mapDtype(elemType);
        }
        size_t dimsCount = 0;
        if (checkStatus(api_, api_->GetDimensionsCount(tensorInfo, &dimsCount), "GetDimensionsCount") && dimsCount > 0) {
            meta.shape.resize(dimsCount, -1);
            checkStatus(api_, api_->GetDimensions(tensorInfo, meta.shape.data(), dimsCount), "GetDimensions");
        }
    }
    return meta;
}

bool OrtGraphExecutor::ensureLoaded(const std::string& key, const std::string& modelPath, const std::string& backendPathHint) {
    std::lock_guard<std::mutex> lock(mu_);
    auto existing = sessions_.find(key);
    if (existing != sessions_.end() && existing->second.modelPath == modelPath) return true;
    if (!std::filesystem::exists(modelPath)) return false;
    if (!ensureApiInitializedUnlocked(backendPathHint.empty() ? modelPath : backendPathHint)) return false;

    if (existing != sessions_.end()) {
        if (existing->second.session) api_->ReleaseSession(existing->second.session);
        sessions_.erase(existing);
    }

    // A registered provider is a request. Only per-op profiling can establish actual partition coverage.
    bool registeredXnn = false;
    auto buildOpts = [&](bool tryXnn) -> OrtSessionOptions* {
        OrtSessionOptions* opts = nullptr;
        if (!checkStatus(api_, api_->CreateSessionOptions(&opts), "CreateSessionOptions") || !opts) return nullptr;
        checkStatus(api_, api_->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL), "SetOptLevel");
        if (apiVersion_ >= OrtxPolicy::kMinConfigEntryApiVersion && api_->AddSessionConfigEntry) {
            checkStatus(api_, api_->AddSessionConfigEntry(opts, OrtxPolicy::kCfgDenormalKey, OrtxPolicy::kCfgEnabled), "AddCfgDenormal");
            checkStatus(api_, api_->AddSessionConfigEntry(opts, OrtxPolicy::kCfgSpinningKey, OrtxPolicy::kCfgDisabled), "AddCfgSpinning");
            checkStatus(api_, api_->AddSessionConfigEntry(opts, OrtxPolicy::kCfgArenaShrinkageKey, OrtxPolicy::kCfgArenaShrinkageValue), "AddCfgArenaShrinkage");
        }
        if (tryXnn && apiVersion_ >= OrtxPolicy::kMinXnnpackApiVersion && api_->SessionOptionsAppendExecutionProvider) {
            const char* xnnKeys[1] = {OrtxPolicy::kXnnIntraThreadsKey};
            const char* xnnVals[1] = {OrtxPolicy::kXnnIntraThreadsVal};
            OrtStatus* xnnSt = api_->SessionOptionsAppendExecutionProvider(opts, OrtxPolicy::kXnnProviderName, xnnKeys, xnnVals, 1);
            registeredXnn = (xnnSt == nullptr);
            if (xnnSt) {
                const char* msg = api_->GetErrorMessage ? api_->GetErrorMessage(xnnSt) : "unavailable";
                __android_log_print(ANDROID_LOG_WARN, "VaOrt", "XNNPACK EP fallback to CPU: %s", msg ? msg : "");
                if (api_->ReleaseStatus) api_->ReleaseStatus(xnnSt);
            }
        }
        const bool usingXnn = tryXnn && registeredXnn;
        checkStatus(api_, api_->SetIntraOpNumThreads(opts, usingXnn ? OrtxPolicy::kXnnOrtIntraThreads : OrtxPolicy::kCpuIntraThreads), "SetIntraOpNumThreads");
        checkStatus(api_, api_->SetInterOpNumThreads(opts, usingXnn ? OrtxPolicy::kXnnOrtInterThreads : OrtxPolicy::kCpuInterThreads), "SetInterOpNumThreads");
        return opts;
    };

    // Keep optimized graphs in memory. The previous export path never read its .ort output.
    OrtSessionOptions* opts = buildOpts(true);
    if (!opts) return false;
    OrtSession* session = nullptr;
#ifdef _WIN32
    const std::filesystem::path nativePath(modelPath);
#else
    const auto& nativePath = modelPath;
#endif
    bool created = checkStatus(api_, api_->CreateSession(env_, nativePath.c_str(), opts, &session), "CreateSession");
    api_->ReleaseSessionOptions(opts);
    if ((!created || !session) && registeredXnn) {
        if (session != nullptr) { api_->ReleaseSession(session); session = nullptr; }
        registeredXnn = false;
        OrtSessionOptions* cpu = buildOpts(false);
        if (cpu) {
            created = checkStatus(api_, api_->CreateSession(env_, nativePath.c_str(), cpu, &session), "CreateSessionCpu");
            api_->ReleaseSessionOptions(cpu);
        }
    }
    __android_log_print(ANDROID_LOG_INFO, "VaOrt", "key=%s opened=%d xnn_registered=%d",
        key.c_str(), static_cast<int>(created && session), static_cast<int>(registeredXnn));
    if (!created || !session) return false;

    LoadedSession entry;
    entry.session = session;
    entry.modelPath = modelPath;

    size_t inCount = 0;
    size_t outCount = 0;
    if (!checkStatus(api_, api_->SessionGetInputCount(session, &inCount), "GetInputCount") ||
        !checkStatus(api_, api_->SessionGetOutputCount(session, &outCount), "GetOutputCount")) {
        api_->ReleaseSession(session);
        return false;
    }

    for (size_t i = 0; i < inCount; ++i) {
        char* namePtr = nullptr;
        std::string name;
        if (checkStatus(api_, api_->SessionGetInputName(session, i, defaultAlloc_, &namePtr), "GetInputName") && namePtr) {
            name = namePtr;
            api_->AllocatorFree(defaultAlloc_, namePtr);
        }
        OrtTypeInfo* ti = nullptr;
        if (checkStatus(api_, api_->SessionGetInputTypeInfo(session, i, &ti), "GetInputTypeInfo") && ti) {
            entry.inputs.push_back(inspectTypeInfoUnlocked(ti, name));
            api_->ReleaseTypeInfo(ti);
        } else {
            entry.inputs.push_back(OrtTensorMeta{name, {}, OrtDataType::Float});
        }
    }

    for (size_t i = 0; i < outCount; ++i) {
        char* namePtr = nullptr;
        std::string name;
        if (checkStatus(api_, api_->SessionGetOutputName(session, i, defaultAlloc_, &namePtr), "GetOutputName") && namePtr) {
            name = namePtr;
            api_->AllocatorFree(defaultAlloc_, namePtr);
        }
        OrtTypeInfo* ti = nullptr;
        if (checkStatus(api_, api_->SessionGetOutputTypeInfo(session, i, &ti), "GetOutputTypeInfo") && ti) {
            entry.outputs.push_back(inspectTypeInfoUnlocked(ti, name));
            api_->ReleaseTypeInfo(ti);
        } else {
            entry.outputs.push_back(OrtTensorMeta{name, {}, OrtDataType::Float});
        }
    }

    sessions_.emplace(key, std::move(entry));
    return true;
}

bool OrtGraphExecutor::getInputMetas(const std::string& key, std::vector<OrtTensorMeta>& out) const {
    std::lock_guard<std::mutex> lock(mu_);
    auto it = sessions_.find(key);
    if (it == sessions_.end()) return false;
    out = it->second.inputs;
    return true;
}

bool OrtGraphExecutor::getOutputMetas(const std::string& key, std::vector<OrtTensorMeta>& out) const {
    std::lock_guard<std::mutex> lock(mu_);
    auto it = sessions_.find(key);
    if (it == sessions_.end()) return false;
    out = it->second.outputs;
    return true;
}

bool OrtGraphExecutor::infer(const std::string& key, const std::vector<OrtTensorInput>& inputs, std::vector<OrtTensorOutput>& outputs) {
    outputs.clear();
    std::lock_guard<std::mutex> lock(mu_);
    auto it = sessions_.find(key);
    if (it == sessions_.end() || !api_ || !cpuMemInfo_) return false;
    LoadedSession& sess = it->second;
    if (inputs.size() != sess.inputs.size()) return false;

    std::vector<InputScratch> scratches(sess.inputs.size());
    std::vector<const char*> inNames(sess.inputs.size(), nullptr);
    std::vector<OrtValue*> inValues(sess.inputs.size(), nullptr);
    auto releaseInputs = [&]() {
        for (OrtValue* v : inValues) {
            if (v) api_->ReleaseValue(v);
        }
    };

    for (size_t i = 0; i < sess.inputs.size(); ++i) {
        const OrtTensorMeta& meta = sess.inputs[i];
        inNames[i] = meta.name.c_str();
        const OrtTensorInput* matched = nullptr;
        for (const auto& cand : inputs) {
            if (!cand.name.empty() && cand.name == meta.name) {
                matched = &cand;
                break;
            }
        }
        if (!matched) matched = &inputs[i];
        if (!matched->data && matched->numFloats > 0) { releaseInputs(); return false; }

        std::vector<int64_t> concreteShape;
        if (!resolveOrtInputShape(meta, *matched, concreteShape) ||
            !createOrtInputTensor(api_, cpuMemInfo_, meta, *matched, concreteShape, scratches[i], inValues[i])) {
            releaseInputs();
            return false;
        }
    }

    std::vector<const char*> outNames(sess.outputs.size(), nullptr);
    for (size_t i = 0; i < sess.outputs.size(); ++i) outNames[i] = sess.outputs[i].name.c_str();
    std::vector<OrtValue*> outValues(sess.outputs.size(), nullptr);
    const bool runOk = checkStatus(
        api_,
        api_->Run(sess.session, nullptr, inNames.data(), inValues.data(), inValues.size(), outNames.data(), outNames.size(), outValues.data()),
        "Run"
    );
    releaseInputs();
    if (!runOk) {
        for (OrtValue* v : outValues) if (v) api_->ReleaseValue(v);
        return false;
    }

    collectOrtOutputValues(api_, sess.outputs, outValues, outputs);
    return true;
}

void OrtGraphExecutor::unloadPrefix(const std::string& prefix) {
    std::lock_guard<std::mutex> lock(mu_);
    for (auto it = sessions_.begin(); it != sessions_.end();) {
        if (it->first.rfind(prefix, 0) != 0) { ++it; continue; }
        if (api_ && it->second.session) api_->ReleaseSession(it->second.session);
        it = sessions_.erase(it);
    }
}

void OrtGraphExecutor::unloadAll() {
    std::lock_guard<std::mutex> lock(mu_);
    unloadAllUnlocked();
}

void OrtGraphExecutor::unloadAllUnlocked() {
    if (api_) {
        for (auto& kv : sessions_) {
            if (kv.second.session) api_->ReleaseSession(kv.second.session);
        }
    }
    sessions_.clear();
}

OrtGraphExecutor::~OrtGraphExecutor() {
    std::lock_guard<std::mutex> lock(mu_);
    unloadAllUnlocked();
    if (api_) {
        if (cpuMemInfo_) { api_->ReleaseMemoryInfo(cpuMemInfo_); cpuMemInfo_ = nullptr; }
        if (env_) { api_->ReleaseEnv(env_); env_ = nullptr; }
    }
    defaultAlloc_ = nullptr;
    api_ = nullptr;
    if (libHandle_) {
        dlclose(libHandle_);
        libHandle_ = nullptr;
    }
}

}  // namespace va_native
