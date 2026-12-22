#include "runtime/native_registry.h"

#include <algorithm>
#include <cctype>
#include <cstdlib>

#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "image/vision_prep.h"
#include "speech/stt/moonshine_stt.h"
#include "speech/tts/espeak_phonemizer.h"
#include "speech/tts/piper_tts.h"
#include "vision/vnd_banknote_fusion.h"
#include "vision/yolo_detector.h"
#include "vlm/genie_vlm_executor.h"
#include "vlm/llama_mtmd_vlm_executor.h"

namespace va_native {

struct NativeRuntimeRegistry::Engines {
    GenieVlmExecutor vlm;
    LlamaMtmdVlmExecutor llamaVlm;
    QnnGraphExecutor qnn;
    OrtGraphExecutor ort;
    YoloDetector yolo;
    VndBanknoteFusion vnd;
    MoonshineStt stt;
    PiperTts tts;
    EspeakPhonemizer espeak;
};

QnnGraphExecutor& NativeRuntimeRegistry::qnn() { return engines_.qnn; }
OrtGraphExecutor& NativeRuntimeRegistry::ort() { return engines_.ort; }
YoloDetector& NativeRuntimeRegistry::yolo() { return engines_.yolo; }
VndBanknoteFusion& NativeRuntimeRegistry::vnd() { return engines_.vnd; }
MoonshineStt& NativeRuntimeRegistry::stt() { return engines_.stt; }
PiperTts& NativeRuntimeRegistry::tts() { return engines_.tts; }
EspeakPhonemizer& NativeRuntimeRegistry::espeak() { return engines_.espeak; }

bool NativeRuntimeRegistry::configureEnvironment(const std::string& skelDir, const std::string& nativeLibDir) {
    std::unique_lock<std::shared_mutex> regLock(registryMu_);
    if (!nativeLibDir.empty() && nativeLibDir_ == nativeLibDir && dspSearchDir_ == skelDir) return true;
    dspSearchDir_ = skelDir;
    if (!skelDir.empty()) {
        setenv("ADSP_LIBRARY_PATH", (skelDir + ";" + nativeLibDir + ";/vendor/lib/rfsa/adsp").c_str(), 1);
    }
    if (!nativeLibDir.empty()) {
        setenv("GENIEX_PLUGIN_PATH", nativeLibDir.c_str(), 1);
    }
    nativeLibDir_ = nativeLibDir;
    regLock.unlock();

    std::unique_lock<std::shared_mutex> specLock(specialistMu_);
    engines_.qnn.configureLibrary(nativeLibDir);
    engines_.ort.configureLibrary(nativeLibDir);
    return true;
}

std::string NativeRuntimeRegistry::nativeLibDir() const {
    std::shared_lock<std::shared_mutex> lock(registryMu_);
    return nativeLibDir_;
}

void NativeRuntimeRegistry::setThermalLevel(int level) {
    constexpr int kNormal = 0;
    constexpr int kThrottling = 1;
    constexpr int kSevere = 2;
    const int clamped = std::clamp(level, kNormal, kSevere);
    const QnnThermalLevel qnnLevel =
        (clamped >= kSevere) ? QnnThermalLevel::Severe
        : (clamped >= kThrottling) ? QnnThermalLevel::Throttling
                                   : QnnThermalLevel::Normal;
    engines_.qnn.setThermalLevel(qnnLevel);
    engines_.vlm.setThermalLevel(clamped);
}

bool NativeRuntimeRegistry::probeGraphBridge(const std::string& nativeDir) {
    std::unique_lock<std::shared_mutex> lock(specialistMu_);
    // Bind the public graph API before probing. Do not reset an installed DSP search path.
    return engines_.qnn.configureLibrary(nativeDir);
}

bool NativeRuntimeRegistry::probeRuntimeLibrary(const std::string& soName) const {
    std::shared_lock<std::shared_mutex> lock(specialistMu_);
    return engines_.qnn.probeLibrary(soName);
}

bool NativeRuntimeRegistry::probeQnnHtpReady(const std::string& htpBackendPath, const std::string& cdsprpcPath) const {
    std::shared_lock<std::shared_mutex> lock(specialistMu_);
    return engines_.qnn.probeHtpReady(htpBackendPath, cdsprpcPath);
}

void NativeRuntimeRegistry::unloadPrefix(const std::string& prefix) {
    if (prefix.empty()) return;
    std::unique_lock<std::shared_mutex> lock(specialistMu_);
    engines_.qnn.unloadPrefix(prefix);
    engines_.ort.unloadPrefix(prefix);
    engines_.yolo.clearScratch();
    releaseVisionPrepScratch();
}

void NativeRuntimeRegistry::unloadAllGraphs() {
    std::unique_lock<std::shared_mutex> lock(specialistMu_);
    engines_.qnn.unloadAll();
    engines_.ort.unloadAll();
    engines_.yolo.clearScratch();
    releaseVisionPrepScratch();
}

bool NativeRuntimeRegistry::loadVlm(
    const std::string& bundleDir,
    const std::string& pluginId,
    const std::string& deviceId,
    int nCtx,
    int imageMaxTokens,
    const std::string& ephemeralDir
) {
    std::string libDir;
    std::string dspDir;
    {
        std::shared_lock<std::shared_mutex> regLock(registryMu_);
        libDir = nativeLibDir_;
        dspDir = dspSearchDir_;
    }
    std::lock_guard<std::mutex> lock(vlmMu_);
    lastVlmCompleted_ = false;
    lastVlmTruncated_ = false;
    std::string lowerPlugin = pluginId;
    std::transform(lowerPlugin.begin(), lowerPlugin.end(), lowerPlugin.begin(),
        [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    if (lowerPlugin.find("llama") != std::string::npos || lowerPlugin.find("mtmd") != std::string::npos) {
        engines_.vlm.unload();
        if (engines_.llamaVlm.load(bundleDir, libDir, nCtx, imageMaxTokens)) {
            activeVlmBackend_.store(ActiveVlmBackend::LlamaMtmd, std::memory_order_release);
            return true;
        }
        activeVlmBackend_.store(ActiveVlmBackend::None, std::memory_order_release);
        return false;
    }
    engines_.llamaVlm.unload();
    if (engines_.vlm.load(bundleDir, libDir, pluginId, deviceId, nCtx, ephemeralDir, dspDir)) {
        activeVlmBackend_.store(ActiveVlmBackend::GenieX, std::memory_order_release);
        return true;
    }
    activeVlmBackend_.store(ActiveVlmBackend::None, std::memory_order_release);
    return false;
}

void NativeRuntimeRegistry::unloadVlm() {
    std::lock_guard<std::mutex> lock(vlmMu_);
    lastVlmCompleted_ = false;
    lastVlmTruncated_ = false;
    engines_.vlm.unload();
    engines_.llamaVlm.unload();
    activeVlmBackend_.store(ActiveVlmBackend::None, std::memory_order_release);
}

NativeRuntimeRegistry::VlmGenerateOutcome NativeRuntimeRegistry::generateVlm(
    const uint8_t* rgb512,
    bool hasImage,
    const std::string& systemPrompt,
    const std::string& userPrompt,
    int maxTokens,
    bool resetKv,
    const std::function<bool(const std::string&)>& onTokenChunk,
    const VlmExecConfig& execCfg
) {
    std::lock_guard<std::mutex> lock(vlmMu_);
    VlmGenerateOutcome out{};
    const ActiveVlmBackend backend = activeVlmBackend_.load(std::memory_order_acquire);
    if (backend == ActiveVlmBackend::LlamaMtmd) {
        out.text = engines_.llamaVlm.generate(
            rgb512, hasImage, systemPrompt, userPrompt, maxTokens, resetKv, vlmAbortFlag_, onTokenChunk, execCfg
        );
        out.completed = engines_.llamaVlm.completed();
        out.truncated = engines_.llamaVlm.wasLastTruncated();
    } else if (backend == ActiveVlmBackend::GenieX) {
        out.text = engines_.vlm.generate(
            rgb512, hasImage, systemPrompt, userPrompt, maxTokens, resetKv, vlmAbortFlag_, onTokenChunk, execCfg
        );
        out.completed = engines_.vlm.completed();
        out.truncated = engines_.vlm.wasLastTruncated();
    }
    lastVlmCompleted_ = out.completed;
    lastVlmTruncated_ = out.truncated;
    return out;
}

bool NativeRuntimeRegistry::wasLastVlmTruncated() const {
    std::lock_guard<std::mutex> lock(vlmMu_);
    return lastVlmTruncated_;
}

NativeRuntimeRegistry& gRegistry() {
    static NativeRuntimeRegistry::Engines engines;
    static NativeRuntimeRegistry instance(engines);
    return instance;
}

}  // namespace va_native
