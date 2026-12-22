#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

struct OrtApi;
struct OrtEnv;
struct OrtMemoryInfo;
struct OrtSession;
struct OrtAllocator;

namespace va_native {

enum class OrtDataType {
    Unknown,
    Float,
    Int64,
    Int32,
    Bool,
    Float16
};

struct OrtTensorMeta {
    std::string name;
    std::vector<int64_t> shape;
    OrtDataType dtype = OrtDataType::Float;

    size_t numel() const {
        if (shape.empty()) return 0;
        size_t n = 1;
        for (int64_t d : shape) {
            if (d <= 0) return 0;
            n *= static_cast<size_t>(d);
        }
        return n;
    }
};

struct OrtTensorInput {
    std::string name;
    const float* data = nullptr;
    size_t numFloats = 0;
    std::vector<int64_t> shape = {};
};

struct OrtTensorOutput {
    std::string name;
    std::vector<float> data;
    std::vector<int64_t> shape;
};

/**
 * ONNX Runtime C API (OrtApi) executor loaded dynamically via dlopen("libonnxruntime.so").
 * Resolves tensors by name, handles dynamic dimensions, and auto-casts FLOAT/INT64/INT32/BOOL.
 */
class OrtGraphExecutor {
public:
    OrtGraphExecutor() = default;
    OrtGraphExecutor(const OrtGraphExecutor&) = delete;
    OrtGraphExecutor& operator=(const OrtGraphExecutor&) = delete;
    ~OrtGraphExecutor();

    bool configureLibrary(const std::string& libSearchDir);

    bool ensureLoaded(
        const std::string& key,
        const std::string& modelPath,
        const std::string& backendPathHint = ""
    );

    bool getInputMetas(const std::string& key, std::vector<OrtTensorMeta>& out) const;
    bool getOutputMetas(const std::string& key, std::vector<OrtTensorMeta>& out) const;

    bool infer(
        const std::string& key,
        const std::vector<OrtTensorInput>& inputs,
        std::vector<OrtTensorOutput>& outputs
    );

    void unloadPrefix(const std::string& prefix);
    void unloadAll();

private:
    struct LoadedSession {
        OrtSession* session = nullptr;
        std::string modelPath;
        std::vector<OrtTensorMeta> inputs;
        std::vector<OrtTensorMeta> outputs;
    };

    bool ensureApiInitializedUnlocked(const std::string& hintPath);
    OrtTensorMeta inspectTypeInfoUnlocked(void* typeInfo, const std::string& name) const;
    void unloadAllUnlocked();

    mutable std::mutex mu_;
    std::string libSearchDir_;
    void* libHandle_ = nullptr;
    const OrtApi* api_ = nullptr;
    uint32_t apiVersion_ = 0;
    OrtEnv* env_ = nullptr;
    OrtMemoryInfo* cpuMemInfo_ = nullptr;
    OrtAllocator* defaultAlloc_ = nullptr;
    std::unordered_map<std::string, LoadedSession> sessions_;
};

}  // namespace va_native
