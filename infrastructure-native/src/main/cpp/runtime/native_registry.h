#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <shared_mutex>
#include <string>

#include "vlm/vlm_exec_config.h"

namespace va_native {

class QnnGraphExecutor;
class OrtGraphExecutor;
class YoloDetector;
class VndBanknoteFusion;
class MoonshineStt;
class PiperTts;
class EspeakPhonemizer;

class NativeRuntimeRegistry {
public:
    enum class ActiveVlmBackend { None, GenieX, LlamaMtmd };

    struct VlmGenerateOutcome {
        std::string text;
        bool completed = false;
        bool truncated = false;
    };

    bool configureEnvironment(const std::string& skelDir, const std::string& nativeLibDir);
    std::string nativeLibDir() const;
    void setThermalLevel(int level);

    std::shared_lock<std::shared_mutex> acquireSpecialistShared() const {
        return std::shared_lock<std::shared_mutex>(specialistMu_);
    }
    std::unique_lock<std::mutex> acquireTtsLock() const {
        return std::unique_lock<std::mutex>(ttsMu_);
    }
    std::unique_lock<std::mutex> acquireSttLock() const {
        return std::unique_lock<std::mutex>(sttMu_);
    }

    bool probeGraphBridge(const std::string& nativeDir);
    bool probeRuntimeLibrary(const std::string& soName) const;
    bool probeQnnHtpReady(const std::string& htpBackendPath, const std::string& cdsprpcPath) const;

    void requestVlmAbort() { vlmAbortFlag_.store(true, std::memory_order_relaxed); }
    void clearVlmAbort() { vlmAbortFlag_.store(false, std::memory_order_relaxed); }
    void requestSpeechAbort() { speechAbortFlag_.store(true, std::memory_order_relaxed); }
    void clearSpeechAbort() { speechAbortFlag_.store(false, std::memory_order_relaxed); }
    std::atomic<bool>& speechAbortFlag() { return speechAbortFlag_; }

    void unloadPrefix(const std::string& prefix);
    void unloadAllGraphs();

    bool loadVlm(
        const std::string& bundleDir,
        const std::string& pluginId,
        const std::string& deviceId,
        int nCtx,
        int imageMaxTokens,
        const std::string& ephemeralDir
    );
    void unloadVlm();
    VlmGenerateOutcome generateVlm(
        const uint8_t* rgb512,
        bool hasImage,
        const std::string& systemPrompt,
        const std::string& userPrompt,
        int maxTokens,
        bool resetKv,
        const std::function<bool(const std::string&)>& onTokenChunk,
        const VlmExecConfig& execCfg
    );
    bool wasLastVlmTruncated() const;

    QnnGraphExecutor& qnn();
    OrtGraphExecutor& ort();
    YoloDetector& yolo();
    VndBanknoteFusion& vnd();
    MoonshineStt& stt();
    PiperTts& tts();
    EspeakPhonemizer& espeak();

private:
    mutable std::shared_mutex registryMu_;
    mutable std::mutex vlmMu_;
    mutable std::mutex ttsMu_;
    mutable std::mutex sttMu_;
    mutable std::shared_mutex specialistMu_;
    std::string nativeLibDir_;
    std::string dspSearchDir_;
    std::atomic<bool> vlmAbortFlag_{false};
    std::atomic<bool> speechAbortFlag_{false};
    std::atomic<ActiveVlmBackend> activeVlmBackend_{ActiveVlmBackend::None};
    bool lastVlmCompleted_ = false;
    bool lastVlmTruncated_ = false;
    // Only the composition unit needs the complete engine types.
    struct Engines;
    explicit NativeRuntimeRegistry(Engines& engines) : engines_(engines) {}
    friend NativeRuntimeRegistry& gRegistry();
    Engines& engines_;
};

NativeRuntimeRegistry& gRegistry();

}  // namespace va_native
