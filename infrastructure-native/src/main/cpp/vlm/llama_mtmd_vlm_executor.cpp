#include "vlm/llama_mtmd_vlm_executor.h"
#include "runtime/native_utils.h"
#include "runtime/utf8_sanitizer.h"
#include "vlm/vlm_text_stream.h"

#ifndef NDEBUG
#include <android/log.h>
#endif
#include <llama.h>
#include <mtmd.h>
#include <mtmd-helper.h>

#include <algorithm>
#include <array>
#include <dlfcn.h>
#include <filesystem>
#include <memory>
#include <thread>

namespace va_native {

struct LlamaMtmdVlmExecutor::Api {
    void (*backendInit)(void) = nullptr;
    llama_model_params (*modelDefaultParams)(void) = nullptr;
    llama_model* (*modelLoadFromFile)(const char*, llama_model_params) = nullptr;
    void (*modelFree)(llama_model*) = nullptr;
    const llama_vocab* (*modelGetVocab)(const llama_model*) = nullptr;
    llama_context_params (*contextDefaultParams)(void) = nullptr;
    llama_context* (*initFromModel)(llama_model*, llama_context_params) = nullptr;
    void (*llamaFree)(llama_context*) = nullptr;
    llama_memory_t (*getMemory)(const llama_context*) = nullptr;
    void (*memoryClear)(llama_memory_t, bool) = nullptr;
    llama_batch_ext* (*batchExtInit)(llama_context*) = nullptr;
    void (*batchExtFree)(llama_batch_ext*) = nullptr;
    void (*batchExtClear)(llama_batch_ext*) = nullptr;
    int32_t (*batchExtAddToken)(llama_batch_ext*, llama_seq_id, llama_token) = nullptr;
    bool (*batchExtSetPos)(llama_batch_ext*, int32_t, const llama_pos*) = nullptr;
    bool (*batchExtSetOutputLogits)(llama_batch_ext*, int32_t, bool) = nullptr;
    int32_t (*process)(llama_context*, enum llama_process_type, llama_batch_ext*) = nullptr;
    bool (*vocabIsEog)(const llama_vocab*, llama_token) = nullptr;
    int32_t (*tokenToPiece)(const llama_vocab*, llama_token, char*, int32_t, int32_t, bool) = nullptr;
    int32_t (*vocabNTokens)(const llama_vocab*) = nullptr;
    llama_sampler_chain_params (*samplerChainDefaultParams)(void) = nullptr;
    llama_sampler* (*samplerChainInit)(llama_sampler_chain_params) = nullptr;
    void (*samplerChainAdd)(llama_sampler*, llama_sampler*) = nullptr;
    llama_sampler* (*samplerInitPenalties)(int32_t, int32_t, float, float, float) = nullptr;
    llama_sampler* (*samplerInitGreedy)(void) = nullptr;
    llama_token (*samplerSample)(llama_sampler*, llama_context*, int32_t) = nullptr;
    void (*samplerAccept)(llama_sampler*, llama_token) = nullptr;
    void (*samplerFree)(llama_sampler*) = nullptr;

    mtmd_context_params (*mtmdContextParamsDefault)(void) = nullptr;
    const char* (*mtmdDefaultMarker)(void) = nullptr;
    mtmd_context* (*mtmdInitFromFile)(const char*, const llama_model*, const mtmd_context_params) = nullptr;
    void (*mtmdFree)(mtmd_context*) = nullptr;
    mtmd_bitmap* (*mtmdBitmapInit)(uint32_t, uint32_t, const unsigned char*) = nullptr;
    void (*mtmdBitmapFree)(mtmd_bitmap*) = nullptr;
    mtmd_input_chunks* (*mtmdInputChunksInit)(void) = nullptr;
    void (*mtmdInputChunksFree)(mtmd_input_chunks*) = nullptr;
    int32_t (*mtmdTokenize)(
        const mtmd_context*,
        mtmd_input_chunks*,
        const mtmd_input_text*,
        const mtmd_bitmap* const*,
        size_t
    ) = nullptr;
    int32_t (*mtmdHelperEvalChunks)(
        mtmd_context*,
        llama_context*,
        const mtmd_input_chunks*,
        llama_pos,
        llama_seq_id,
        int32_t,
        bool,
        llama_pos*
    ) = nullptr;
};

namespace {

template <typename Fn>
bool resolveSym(void* handle, const char* name, Fn& out) {
    out = reinterpret_cast<Fn>(dlsym(handle, name));
    return out != nullptr;
}

void* dlopenOrdered(const std::string& libDir, const std::string& libName) {
    namespace fs = std::filesystem;
    if (!libDir.empty()) {
        const fs::path full = fs::path(libDir) / libName;
        if (fs::exists(full)) {
            if (void* h = dlopen(full.string().c_str(), RTLD_NOW | RTLD_GLOBAL)) {
                return h;
            }
        }
    }
    return dlopen(libName.c_str(), RTLD_NOW | RTLD_GLOBAL);
}

bool findGgufPair(const std::string& bundleDir, std::string& outModelPath, std::string& outMmprojPath) {
    namespace fs = std::filesystem;
    const fs::path root(bundleDir);
    if (!fs::exists(root) || !fs::is_directory(root)) return false;

    const std::vector<fs::path> searchDirs = {root, root / "gguf-q4km"};
    for (const auto& dir : searchDirs) {
        if (!fs::exists(dir) || !fs::is_directory(dir)) continue;
        std::string modelCand;
        std::string mmprojCand;
        for (const auto& e : fs::directory_iterator(dir)) {
            if (!e.is_regular_file()) continue;
            const std::string name = e.path().filename().string();
            const std::string low = toLowerAscii(name);
            if (low.size() < 5 || low.compare(low.size() - 5, 5, ".gguf") != 0) continue;
            if (low.find("mmproj") != std::string::npos) {
                if (mmprojCand.empty()) mmprojCand = e.path().string();
            } else {
                if (modelCand.empty()) modelCand = e.path().string();
            }
        }
        if (!modelCand.empty() && !mmprojCand.empty()) {
            outModelPath = std::move(modelCand);
            outMmprojPath = std::move(mmprojCand);
            return true;
        }
    }
    return false;
}

std::string buildQwenChatPrompt(
    const std::string& systemPrompt,
    const std::string& userPrompt,
    bool hasImage,
    const char* mediaMarker,
    bool continuationTurn
) {
    std::string out;
    if (continuationTurn) {
        out += "<|im_end|>\n<|im_start|>user\n";
    } else {
        if (!systemPrompt.empty()) {
            out += "<|im_start|>system\n";
            out += systemPrompt;
            out += "<|im_end|>\n";
        }
        out += "<|im_start|>user\n";
    }
    if (hasImage && mediaMarker != nullptr) {
        out += mediaMarker;
    }
    out += userPrompt;
    out += "<|im_end|>\n<|im_start|>assistant\n";
    return out;
}

}  // namespace

LlamaMtmdVlmExecutor::~LlamaMtmdVlmExecutor() {
    unload();
}

bool LlamaMtmdVlmExecutor::ensureRuntimeLoadedUnlocked(const std::string& libSearchDir) {
    if (api_ != nullptr) return true;

    const std::array<const char*, 5> orderedLibs = {
        "libggml-base.so",
        "libggml-cpu.so",
        "libggml.so",
        "libllama.so",
        "libmtmd.so",
    };
    std::vector<void*> handles;
    handles.reserve(orderedLibs.size());
    for (const char* name : orderedLibs) {
        void* h = dlopenOrdered(libSearchDir, name);
        if (!h) {
            for (auto it = handles.rbegin(); it != handles.rend(); ++it) dlclose(*it);
            return false;
        }
        handles.push_back(h);
    }

    void* llamaH = handles[3];
    void* mtmdH = handles[4];
    auto api = std::make_unique<Api>();
    const bool ok =
        resolveSym(llamaH, "llama_backend_init", api->backendInit) &&
        resolveSym(llamaH, "llama_model_default_params", api->modelDefaultParams) &&
        resolveSym(llamaH, "llama_model_load_from_file", api->modelLoadFromFile) &&
        resolveSym(llamaH, "llama_model_free", api->modelFree) &&
        resolveSym(llamaH, "llama_model_get_vocab", api->modelGetVocab) &&
        resolveSym(llamaH, "llama_context_default_params", api->contextDefaultParams) &&
        resolveSym(llamaH, "llama_init_from_model", api->initFromModel) &&
        resolveSym(llamaH, "llama_free", api->llamaFree) &&
        resolveSym(llamaH, "llama_get_memory", api->getMemory) &&
        resolveSym(llamaH, "llama_memory_clear", api->memoryClear) &&
        resolveSym(llamaH, "llama_batch_ext_init", api->batchExtInit) &&
        resolveSym(llamaH, "llama_batch_ext_free", api->batchExtFree) &&
        resolveSym(llamaH, "llama_batch_ext_clear", api->batchExtClear) &&
        resolveSym(llamaH, "llama_batch_ext_add_token", api->batchExtAddToken) &&
        resolveSym(llamaH, "llama_batch_ext_set_pos", api->batchExtSetPos) &&
        resolveSym(llamaH, "llama_batch_ext_set_output_logits", api->batchExtSetOutputLogits) &&
        resolveSym(llamaH, "llama_process", api->process) &&
        resolveSym(llamaH, "llama_vocab_is_eog", api->vocabIsEog) &&
        resolveSym(llamaH, "llama_token_to_piece", api->tokenToPiece) &&
        resolveSym(llamaH, "llama_sampler_chain_default_params", api->samplerChainDefaultParams) &&
        resolveSym(llamaH, "llama_sampler_chain_init", api->samplerChainInit) &&
        resolveSym(llamaH, "llama_sampler_chain_add", api->samplerChainAdd) &&
        resolveSym(llamaH, "llama_sampler_init_greedy", api->samplerInitGreedy) &&
        resolveSym(llamaH, "llama_sampler_sample", api->samplerSample) &&
        resolveSym(llamaH, "llama_sampler_accept", api->samplerAccept) &&
        resolveSym(llamaH, "llama_sampler_free", api->samplerFree) &&
        resolveSym(mtmdH, "mtmd_context_params_default", api->mtmdContextParamsDefault) &&
        resolveSym(mtmdH, "mtmd_default_marker", api->mtmdDefaultMarker) &&
        resolveSym(mtmdH, "mtmd_init_from_file", api->mtmdInitFromFile) &&
        resolveSym(mtmdH, "mtmd_free", api->mtmdFree) &&
        resolveSym(mtmdH, "mtmd_bitmap_init", api->mtmdBitmapInit) &&
        resolveSym(mtmdH, "mtmd_bitmap_free", api->mtmdBitmapFree) &&
        resolveSym(mtmdH, "mtmd_input_chunks_init", api->mtmdInputChunksInit) &&
        resolveSym(mtmdH, "mtmd_input_chunks_free", api->mtmdInputChunksFree) &&
        resolveSym(mtmdH, "mtmd_tokenize", api->mtmdTokenize) &&
        resolveSym(mtmdH, "mtmd_helper_eval_chunks", api->mtmdHelperEvalChunks);

    if (!ok) {
        for (auto it = handles.rbegin(); it != handles.rend(); ++it) dlclose(*it);
        return false;
    }

    dlHandles_ = std::move(handles);
    // Optional penalty symbols: graceful fallback if absent in older libllama.so builds.
    resolveSym(llamaH, "llama_vocab_n_tokens", api->vocabNTokens);
    resolveSym(llamaH, "llama_sampler_init_penalties", api->samplerInitPenalties);
    api_ = api.release();
    if (!backendInited_) {
        api_->backendInit();
        backendInited_ = true;
    }
    return true;
}

void LlamaMtmdVlmExecutor::unloadModelUnlocked() {
    if (api_) {
        if (mtmdCtx_) {
            api_->mtmdFree(mtmdCtx_);
            mtmdCtx_ = nullptr;
        }
        if (ctx_) {
            api_->llamaFree(ctx_);
            ctx_ = nullptr;
        }
        if (model_) {
            api_->modelFree(model_);
            model_ = nullptr;
        }
    }
    vocab_ = nullptr;
    nPast_ = 0;
    loadedBundleDir_.clear();
}

void LlamaMtmdVlmExecutor::closeHandlesUnlocked() {
    delete api_;
    api_ = nullptr;
    for (auto it = dlHandles_.rbegin(); it != dlHandles_.rend(); ++it) {
        if (*it) dlclose(*it);
    }
    dlHandles_.clear();
}

bool LlamaMtmdVlmExecutor::load(
    const std::string& bundleDir,
    const std::string& libSearchDir,
    int nCtx,
    int imageMaxTokens
) {
    std::lock_guard<std::mutex> lock(mu_);
    const int32_t clampedNCtx = VlmExecConfig::contextTokens(nCtx);
    const int32_t clampedImgTokens = std::clamp(
        imageMaxTokens > 0 ? imageMaxTokens : VlmExecConfig::kDefaultImageMaxTokens,
        VlmExecConfig::kMinImageMaxTokens,
        VlmExecConfig::kMaxImageMaxTokens
    );
    if (model_ && ctx_ && mtmdCtx_ && loadedBundleDir_ == bundleDir &&
        nCtx_ == clampedNCtx && imageMaxTokens_ == clampedImgTokens) {
        return true;
    }
    unloadModelUnlocked();
    if (!ensureRuntimeLoadedUnlocked(libSearchDir)) {
        return false;
    }

    std::string modelPath;
    std::string mmprojPath;
    if (!findGgufPair(bundleDir, modelPath, mmprojPath)) {
        return false;
    }

    const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
    nThreads_ = std::clamp(hwThreads > 0 ? (hwThreads / 2) : 4, 2, 6);
    nCtx_ = clampedNCtx;
    nBatch_ = std::min(VlmExecConfig::kMaxBatchTokens, nCtx_);
    imageMaxTokens_ = clampedImgTokens;

    llama_model_params mparams = api_->modelDefaultParams();
    mparams.n_gpu_layers = 0;
    model_ = api_->modelLoadFromFile(modelPath.c_str(), mparams);
    if (!model_) {
        unloadModelUnlocked();
        return false;
    }
    vocab_ = api_->modelGetVocab(model_);

    llama_context_params cparams = api_->contextDefaultParams();
    cparams.n_ctx = static_cast<uint32_t>(nCtx_);
    cparams.n_batch = static_cast<uint32_t>(nBatch_);
    cparams.n_ubatch = static_cast<uint32_t>(nBatch_);
    cparams.n_threads = nThreads_;
    cparams.n_threads_batch = nThreads_;
    ctx_ = api_->initFromModel(model_, cparams);
    if (!ctx_ || !vocab_) {
        unloadModelUnlocked();
        return false;
    }

    mtmd_context_params mcParams = api_->mtmdContextParamsDefault();
    mcParams.use_gpu = false;
    mcParams.n_threads = nThreads_;
    mcParams.warmup = false;
    mcParams.image_max_tokens = imageMaxTokens_;
    mtmdCtx_ = api_->mtmdInitFromFile(mmprojPath.c_str(), model_, mcParams);
    if (!mtmdCtx_) {
        unloadModelUnlocked();
        return false;
    }

    nPast_ = 0;
    loadedBundleDir_ = bundleDir;
#ifndef NDEBUG
    __android_log_print(ANDROID_LOG_INFO, "VaVlm",
        "load backend=llamacpp_mtmd device=CPU context=%d status=ok", nCtx_);
#endif
    return true;
}

void LlamaMtmdVlmExecutor::unload() {
    std::lock_guard<std::mutex> lock(mu_);
    unloadModelUnlocked();
    closeHandlesUnlocked();
}

bool LlamaMtmdVlmExecutor::isLoaded() const {
    std::lock_guard<std::mutex> lock(mu_);
    return model_ != nullptr && ctx_ != nullptr && mtmdCtx_ != nullptr;
}

bool LlamaMtmdVlmExecutor::wasLastTruncated() const {
    return lastTruncated_.load(std::memory_order_relaxed);
}

std::string LlamaMtmdVlmExecutor::generate(
    const uint8_t* rgb512,
    bool hasImage,
    const std::string& systemPrompt,
    const std::string& userPrompt,
    int maxTokens,
    bool resetKv,
    std::atomic<bool>& abortFlag,
    const std::function<bool(const std::string&)>& onTokenChunk,
    const VlmExecConfig& execCfg
) {
    std::lock_guard<std::mutex> lock(mu_);
    lastTruncated_.store(false, std::memory_order_relaxed);
    completed_.store(false, std::memory_order_relaxed);
    if (!api_ || !model_ || !ctx_ || !mtmdCtx_ || !vocab_) return "";
    if (abortFlag.load(std::memory_order_relaxed)) return "";

    if (resetKv) {
        llama_memory_t mem = api_->getMemory(ctx_);
        if (!mem) return "";
        api_->memoryClear(mem, true);
        nPast_ = 0;
    }

    const bool useImage = hasImage && (rgb512 != nullptr);
    const std::string prompt = buildQwenChatPrompt(
        systemPrompt,
        userPrompt,
        useImage,
        api_->mtmdDefaultMarker(),
        !resetKv && nPast_ > 0
    );

    mtmd_bitmap* bitmap = useImage ? api_->mtmdBitmapInit(512u, 512u, rgb512) : nullptr;
    if (useImage && !bitmap) return "";

    mtmd_input_chunks* chunks = api_->mtmdInputChunksInit();
    if (!chunks) {
        if (bitmap) api_->mtmdBitmapFree(bitmap);
        return "";
    }

    mtmd_input_text inputText{
        prompt.c_str(),
        prompt.size(),
        !resetKv ? false : true,
        true,
    };
    const mtmd_bitmap* bitmaps[1] = {bitmap};
    const int32_t tokRc = api_->mtmdTokenize(
        mtmdCtx_,
        chunks,
        &inputText,
        useImage ? bitmaps : nullptr,
        useImage ? 1u : 0u
    );
    if (bitmap) api_->mtmdBitmapFree(bitmap);
    if (tokRc != 0) {
        api_->mtmdInputChunksFree(chunks);
        return "";
    }

    llama_pos newNPast = nPast_;
    const int32_t evalRc = api_->mtmdHelperEvalChunks(
        mtmdCtx_,
        ctx_,
        chunks,
        nPast_,
        0,
        nBatch_,
        true,
        &newNPast
    );
    api_->mtmdInputChunksFree(chunks);
    if (evalRc != 0) {
        return "";
    }
    nPast_ = newNPast;

    llama_sampler_chain_params sparams = api_->samplerChainDefaultParams();
    llama_sampler* sampler = api_->samplerChainInit(sparams);
    if (!sampler) return "";
    if (execCfg.repetitionPenalty > 0.0f && execCfg.repetitionPenalty != 1.0f &&
        api_->samplerInitPenalties && api_->vocabNTokens && vocab_) {
        const int32_t nVocab = api_->vocabNTokens(vocab_);
        if (nVocab > 0) {
            if (llama_sampler* penalties = api_->samplerInitPenalties(nVocab, 64, execCfg.repetitionPenalty, 0.0f, 0.0f)) {
                api_->samplerChainAdd(sampler, penalties);
            }
        }
    }
    llama_sampler* greedy = api_->samplerInitGreedy();
    if (!greedy) {
        api_->samplerFree(sampler);
        return "";
    }
    api_->samplerChainAdd(sampler, greedy);

    llama_batch_ext* batch = api_->batchExtInit(ctx_);
    if (!batch) {
        api_->samplerFree(sampler);
        return "";
    }

    VlmTextStream stream;
    const int limit = std::clamp(maxTokens > 0 ? maxTokens : VlmExecConfig::kDefaultMaxPredictTokens, 1, 1024);
#ifndef NDEBUG
    __android_log_print(ANDROID_LOG_INFO, "VaVlm",
        "generate backend=llamacpp_mtmd context=%d sampler=greedy temperature=%.3f top_k=%d "
        "top_p=%.3f repetition_penalty=%.3f seed=%u max_tokens=%d image_count=%d",
        nCtx_, execCfg.temperature, execCfg.topK, execCfg.topP, execCfg.repetitionPenalty,
        execCfg.seed, limit, useImage ? 1 : 0);
#endif
    int generated = 0;
    bool failed = false;

    while (generated < limit) {
        if (abortFlag.load(std::memory_order_relaxed)) break;
        if (nPast_ >= nCtx_ - 2) {
            lastTruncated_.store(true, std::memory_order_relaxed);
            break;
        }

        const llama_token nextTok = api_->samplerSample(sampler, ctx_, -1);
        api_->samplerAccept(sampler, nextTok);
        if (api_->vocabIsEog(vocab_, nextTok)) {
            break;
        }

        std::array<char, 256> pieceBuf{};
        int32_t pieceLen = api_->tokenToPiece(vocab_, nextTok, pieceBuf.data(), static_cast<int32_t>(pieceBuf.size()), 0, false);
        std::string piece;
        if (pieceLen > 0) {
            if (pieceLen <= static_cast<int32_t>(pieceBuf.size())) {
                piece.assign(pieceBuf.data(), static_cast<size_t>(pieceLen));
            } else {
                std::vector<char> dyn(static_cast<size_t>(pieceLen));
                const int32_t n2 = api_->tokenToPiece(vocab_, nextTok, dyn.data(), pieceLen, 0, false);
                if (n2 > 0) piece.assign(dyn.data(), static_cast<size_t>(n2));
            }
        } else if (pieceLen < 0) {
            const int32_t need = -pieceLen;
            std::vector<char> dyn(static_cast<size_t>(need));
            const int32_t n2 = api_->tokenToPiece(vocab_, nextTok, dyn.data(), need, 0, false);
            if (n2 > 0) piece.assign(dyn.data(), static_cast<size_t>(n2));
        }

        if (!piece.empty() && !stream.append(piece, onTokenChunk)) {
            abortFlag.store(true, std::memory_order_relaxed);
            break;
        }
        ++generated;

        api_->batchExtClear(batch);
        const int32_t idx = api_->batchExtAddToken(batch, 0, nextTok);
        if (idx < 0) { failed = true; break; }
        const llama_pos pos[4] = {nPast_, nPast_, nPast_, 0};
        api_->batchExtSetPos(batch, idx, pos);
        api_->batchExtSetOutputLogits(batch, idx, true);
        if (api_->process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            failed = true;
            break;
        }
        ++nPast_;
    }

    if (generated >= limit) {
        lastTruncated_.store(true, std::memory_order_relaxed);
    }
    if (!failed && !abortFlag.load(std::memory_order_relaxed)) {
        if (!stream.finish(nullptr, lastTruncated_.load(std::memory_order_relaxed), onTokenChunk)) {
            abortFlag.store(true, std::memory_order_relaxed);
        }
        if (stream.suppressed()) lastTruncated_.store(true, std::memory_order_relaxed);
    }

    api_->batchExtFree(batch);
    api_->samplerFree(sampler);
    if (failed || abortFlag.load(std::memory_order_relaxed)) return "";
    completed_.store(true, std::memory_order_relaxed);
    return stream.text();
}

}  // namespace va_native
