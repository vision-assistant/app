#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>

#include "geniex.h"
#include "image/vision_prep.h"
#include "vlm/vlm_exec_config.h"

namespace va_native {

/**
 * Dynamically linked GenieX executor. The active release invokes QAIRT for the HTP bundle.
 * The portable GGUF implementation has a separate LlamaMtmdVlmExecutor.
 */
class GenieVlmExecutor {
public:
    GenieVlmExecutor() = default;
    GenieVlmExecutor(const GenieVlmExecutor&) = delete;
    GenieVlmExecutor& operator=(const GenieVlmExecutor&) = delete;
    ~GenieVlmExecutor();

    bool load(
        const std::string& bundleDir,
        const std::string& libSearchDir,
        const std::string& pluginId,
        const std::string& deviceId,
        int nCtx,
        const std::string& ephemeralDir,
        const std::string& dspSearchDir = ""
    );

    void unload();
    bool isLoaded() const;
    bool wasLastTruncated() const;
    bool completed() const { return completed_.load(std::memory_order_relaxed); }
    void setThermalLevel(int level) { thermalLevel_.store(level, std::memory_order_release); }

    std::string generate(
        const uint8_t* rgb512,
        bool hasImage,
        const std::string& systemPrompt,
        const std::string& userPrompt,
        int maxTokens,
        bool resetKv,
        std::atomic<bool>& abortFlag,
        const std::function<bool(const std::string&)>& onTokenChunk,
        const VlmExecConfig& execCfg = VlmExecConfig{}
    );

private:
    using InitFn = decltype(&geniex_init);
    using DeinitFn = decltype(&geniex_deinit);
    using FreeFn = decltype(&geniex_free);
    using SetLogFn = decltype(&geniex_set_log);
    using SetLogLevelFn = decltype(&geniex_set_log_level);
    using RegisterPluginFn = decltype(&geniex_register_plugin);
    using GetErrorMessageFn = decltype(&geniex_get_error_message);
    using CreateFn = decltype(&geniex_vlm_create);
    using DestroyFn = decltype(&geniex_vlm_destroy);
    using ResetFn = decltype(&geniex_vlm_reset);
    using ChatFn = decltype(&geniex_vlm_apply_chat_template);
    using GenFn = decltype(&geniex_vlm_generate);
    using CapsFn = decltype(&geniex_vlm_get_capabilities);

    void unloadUnlocked();

    mutable std::mutex mu_;
    void* libHandle_ = nullptr;
    void* pluginHandle_ = nullptr;
    geniex_VLM* vlmHandle_ = nullptr;
    bool runtimeInited_ = false;
    bool preferNamedImage_ = false;
    std::string loadedBundleDir_;
    std::string loadedPluginId_;
    int loadedContextTokens_ = 0;
    std::string ephemeralDir_;
    std::string conversationPrefixUtf8_;
    ScopedEphemeralBmp retainedAnchorBmp_;
    bool hasRetainedAnchorBmp_ = false;
    std::atomic<bool> lastTruncated_{false};
    std::atomic<bool> completed_{false};
    std::atomic<int> thermalLevel_{0};

    InitFn initFn_ = nullptr;
    DeinitFn deinitFn_ = nullptr;
    FreeFn freeFn_ = nullptr;
    SetLogFn setLogFn_ = nullptr;
    SetLogLevelFn setLogLevelFn_ = nullptr;
    RegisterPluginFn registerPluginFn_ = nullptr;
    GetErrorMessageFn getErrorMessageFn_ = nullptr;
    CreateFn createFn_ = nullptr;
    DestroyFn destroyFn_ = nullptr;
    ResetFn resetFn_ = nullptr;
    ChatFn chatFn_ = nullptr;
    GenFn genFn_ = nullptr;
    CapsFn capsFn_ = nullptr;
};

}  // namespace va_native
