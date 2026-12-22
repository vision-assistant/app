#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include "vlm/vlm_exec_config.h"

struct llama_model;
struct llama_context;
struct llama_vocab;
struct llama_sampler;
struct llama_batch_ext;
struct mtmd_context;

namespace va_native {

/**
 * Dynamic llama.cpp + libmtmd VLM executor for Qwen3-VL (2B / 4B GGUF Tier 3 fallback).
 * Loads libggml-base.so -> libggml-cpu.so -> libggml.so -> libllama.so -> libmtmd.so via dlopen.
 */
class LlamaMtmdVlmExecutor {
public:
    LlamaMtmdVlmExecutor() = default;
    LlamaMtmdVlmExecutor(const LlamaMtmdVlmExecutor&) = delete;
    LlamaMtmdVlmExecutor& operator=(const LlamaMtmdVlmExecutor&) = delete;
    ~LlamaMtmdVlmExecutor();

    bool load(
        const std::string& bundleDir,
        const std::string& libSearchDir,
        int nCtx,
        int imageMaxTokens = VlmExecConfig::kDefaultImageMaxTokens
    );
    void unload();
    bool isLoaded() const;
    bool wasLastTruncated() const;
    bool completed() const { return completed_.load(std::memory_order_relaxed); }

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
    struct Api;

    bool ensureRuntimeLoadedUnlocked(const std::string& libSearchDir);
    void unloadModelUnlocked();
    void closeHandlesUnlocked();

    mutable std::mutex mu_;
    std::vector<void*> dlHandles_;
    Api* api_ = nullptr;
    bool backendInited_ = false;
    llama_model* model_ = nullptr;
    llama_context* ctx_ = nullptr;
    mtmd_context* mtmdCtx_ = nullptr;
    const llama_vocab* vocab_ = nullptr;
    int32_t nPast_ = 0;
    int32_t nCtx_ = VlmExecConfig::kDefaultContextTokens;
    int32_t nBatch_ = VlmExecConfig::kMaxBatchTokens;
    int32_t nThreads_ = 4;
    int32_t imageMaxTokens_ = VlmExecConfig::kDefaultImageMaxTokens;
    std::string loadedBundleDir_;
    std::atomic<bool> lastTruncated_{false};
    std::atomic<bool> completed_{false};
};

}  // namespace va_native
