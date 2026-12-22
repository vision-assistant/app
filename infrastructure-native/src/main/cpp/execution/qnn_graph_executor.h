#pragma once

#include <atomic>
#include <cstddef>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace va_native {

enum class QnnThermalLevel : int {
    Normal = 0,
    Throttling = 1,
    Severe = 2,
};

/**
 * Input and output tensor metadata queried from an initialized QNN graph.
 */
struct QnnGraphIoMeta {
    std::vector<std::string> inputNames;
    std::vector<std::vector<size_t>> inputShapes;
    std::vector<std::string> outputNames;
    std::vector<std::vector<size_t>> outputShapes;
};

/**
 * RAII wrapper around QAIRT C graph runner shim (libva_graph_c.so).
 * Encapsulates its own mutex and automatically frees raw C output buffers.
 */
class QnnGraphExecutor {
public:
    QnnGraphExecutor() = default;
    QnnGraphExecutor(const QnnGraphExecutor&) = delete;
    QnnGraphExecutor& operator=(const QnnGraphExecutor&) = delete;
    ~QnnGraphExecutor();

    bool configureLibrary(const std::string& libSearchDir);
    bool probeLibrary(const std::string& soName) const;
    bool probeHtpReady(const std::string& htpBackendPath, const std::string& cdsprpcPath) const;
    bool ensureLoaded(
        const std::string& key,
        const std::string& modelPath,
        const std::string& backendPath,
        const std::string& systemPath
    );
    bool getGraphIoMeta(const std::string& key, QnnGraphIoMeta& out) const;
    bool infer(
        const std::string& key,
        const float* const* inputs,
        const size_t* inputFloats,
        size_t inputCount,
        std::vector<std::vector<float>>& outputs
    );
    void setThermalLevel(QnnThermalLevel level);
    void unloadPrefix(const std::string& prefix);
    void unloadAll();

private:
    using InitModelFn = int (*)(const char* key, const char* modelPath, const char* backendPath, const char* systemPath);
    using InferModelFn = int (*)(
        const char* key,
        const float* const* inputs,
        const size_t* inputFloats,
        size_t inputCount,
        float*** outputs,
        size_t** outputFloats,
        size_t* outputCount
    );
    using DestroyModelFn = void (*)(const char* key);
    using FreeOutputsFn = void (*)(float** outputs, size_t* outputFloats, size_t outputCount);
    using ProbeHtpFn = int (*)(const char* htpBackendPath, const char* cdsprpcPath);
    using SetPerfProfileFn = int (*)(const char* profile);

    mutable std::mutex mu_;
    std::string libSearchDir_;
    void* bridgeHandle_ = nullptr;
    InitModelFn initModelFn_ = nullptr;
    InferModelFn inferModelFn_ = nullptr;
    DestroyModelFn destroyModelFn_ = nullptr;
    FreeOutputsFn freeOutputsFn_ = nullptr;
    ProbeHtpFn probeHtpFn_ = nullptr;
    SetPerfProfileFn setPerfProfileFn_ = nullptr;
    std::atomic<int> thermalLevel_{static_cast<int>(QnnThermalLevel::Normal)};
    std::unordered_map<std::string, std::string> loadedGraphs_;
    std::unordered_map<std::string, QnnGraphIoMeta> loadedMetas_;
};

}  // namespace va_native
