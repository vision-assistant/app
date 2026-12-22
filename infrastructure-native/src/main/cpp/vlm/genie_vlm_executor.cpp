#include "vlm/genie_vlm_executor.h"
#include "runtime/utf8_sanitizer.h"
#include "image/vision_prep.h"
#include "vlm/vlm_exec_config.h"
#include "vlm/vlm_text_stream.h"

#include <android/log.h>
#include <algorithm>
#include <cctype>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <system_error>
#include <unistd.h>
#include <vector>

namespace va_native {

#if defined(__ANDROID__) && defined(__aarch64__)
static_assert(sizeof(geniex_PowerMode) == 4, "Unexpected geniex_PowerMode enum size on arm64");
static_assert(sizeof(geniex_ModelConfig) == 80, "geniex_ModelConfig ABI size mismatch on arm64");
static_assert(offsetof(geniex_ModelConfig, power_mode) == 76, "geniex_ModelConfig.power_mode offset mismatch");
static_assert(sizeof(geniex_VlmCreateInput) == 128, "geniex_VlmCreateInput ABI size mismatch on arm64");
static_assert(offsetof(geniex_VlmCreateInput, tokenizer_path) == 120, "geniex_VlmCreateInput.tokenizer_path offset mismatch");
#endif

namespace {

void genieLogCallback(geniex_LogLevel level, const char* msg) {
    // Vendor message bodies may include model output. Keep the severity only.
    if (level < GENIEX_LOG_LEVEL_WARN || !msg) return;
    __android_log_print(ANDROID_LOG_WARN, "VaNative", "GenieX event level=%d", static_cast<int>(level));
}

#if defined(__ANDROID__)
std::string extractHexagonArchTag(const std::filesystem::path& dspDir) {
    for (auto it = dspDir.end(); it != dspDir.begin();) {
        --it;
        const std::string seg = it->string();
        if (seg.size() >= 3 && (seg[0] == 'v' || seg[0] == 'V') &&
            std::all_of(seg.begin() + 1, seg.end(), [](unsigned char c) { return std::isdigit(c) != 0; })) {
            std::string lower = seg;
            lower[0] = 'v';
            return lower;
        }
    }
    return "";
}

std::string stageQairtSdkRoot(
    const std::string& ephemeralDir,
    const std::string& libSearchDir,
    const std::string& dspSearchDir
) {
    namespace fs = std::filesystem;
    if (ephemeralDir.empty() || libSearchDir.empty()) return "";
    std::error_code ec;
    const fs::path hostLibDir(libSearchDir);
    if (!fs::is_directory(hostLibDir, ec) || !fs::exists(hostLibDir / "libQnnHtp.so", ec)) {
        return "";
    }
    const fs::path sdkRoot = fs::path(ephemeralDir) / "qairt_sdk_root";
    const fs::path armDir = sdkRoot / "lib" / "aarch64-android";
    fs::create_directories(armDir, ec);
    if (ec) return "";

    for (const auto& entry : fs::directory_iterator(hostLibDir, ec)) {
        if (ec) break;
        const fs::path src = entry.path();
        if (src.extension() != ".so") continue;
        const fs::path dst = armDir / src.filename();
        fs::remove(dst, ec);
        ec.clear();
        fs::create_symlink(src, dst, ec);
        ec.clear();
    }

    const auto linkDspSegment = [&](const std::string& rawSeg) {
        if (rawSeg.empty()) return;
        const fs::path dspPath(rawSeg);
        if (!fs::is_directory(dspPath, ec)) return;
        const std::string arch = extractHexagonArchTag(dspPath);
        if (arch.empty()) return;
        const fs::path hexParent = sdkRoot / "lib" / ("hexagon-" + arch);
        fs::create_directories(hexParent, ec);
        if (ec) return;
        const fs::path unsignedLink = hexParent / "unsigned";
        if (fs::is_symlink(unsignedLink, ec)) {
            fs::remove(unsignedLink, ec);
        } else if (fs::exists(unsignedLink, ec)) {
            fs::remove_all(unsignedLink, ec);
        }
        ec.clear();
        fs::create_directory_symlink(dspPath, unsignedLink, ec);
        ec.clear();
    };

    const std::string adspSource = !dspSearchDir.empty()
        ? dspSearchDir
        : (std::getenv("ADSP_LIBRARY_PATH") ? std::string(std::getenv("ADSP_LIBRARY_PATH")) : std::string());
    size_t start = 0;
    while (start <= adspSource.size()) {
        const size_t sep = adspSource.find(';', start);
        const std::string seg = (sep == std::string::npos)
            ? adspSource.substr(start)
            : adspSource.substr(start, sep - start);
        linkDspSegment(seg);
        if (sep == std::string::npos) break;
        start = sep + 1;
    }
    return sdkRoot.string();
}

void ensureAdspContainsDspDirs(const std::string& dspSearchDir, const std::string& libSearchDir) {
    if (dspSearchDir.empty()) return;
    std::string desired = dspSearchDir;
    if (!libSearchDir.empty()) desired += ";" + libSearchDir;
    desired += ";/vendor/lib/rfsa/adsp";
    const char* cur = std::getenv("ADSP_LIBRARY_PATH");
    if (!cur || std::string(cur).find(dspSearchDir) == std::string::npos) {
        setenv("ADSP_LIBRARY_PATH", desired.c_str(), 1);
    }
}
#endif

}  // namespace

bool GenieVlmExecutor::load(
    const std::string& bundleDir,
    const std::string& libSearchDir,
    const std::string& pluginId,
    const std::string& deviceId,
    int nCtx,
    const std::string& ephemeralDir,
    const std::string& dspSearchDir
) {
    std::lock_guard<std::mutex> lock(mu_);
    const int contextTokens = VlmExecConfig::contextTokens(nCtx);
    if (vlmHandle_ && loadedBundleDir_ == bundleDir && loadedPluginId_ == pluginId &&
        loadedContextTokens_ == contextTokens) {
        ephemeralDir_ = ephemeralDir;
        return true;
    }
    unloadUnlocked();

    namespace fs = std::filesystem;
    const fs::path root(bundleDir);
    if (!fs::exists(root)) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "GenieVlmExecutor::load missing bundleDir=%s", bundleDir.c_str());
        return false;
    }

    const std::vector<std::string> candidateLibs = {
        libSearchDir.empty() ? "" : (fs::path(libSearchDir) / "libgeniex.so").string(),
        "libgeniex.so"
    };
    const char* lastDlErr = nullptr;
    for (const auto& p : candidateLibs) {
        if (p.empty()) continue;
        libHandle_ = dlopen(p.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (libHandle_) break;
        lastDlErr = dlerror();
    }
    if (!libHandle_) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "dlopen libgeniex.so failed: %s", lastDlErr ? lastDlErr : "unknown");
        return false;
    }

    initFn_ = reinterpret_cast<InitFn>(dlsym(libHandle_, "geniex_init"));
    deinitFn_ = reinterpret_cast<DeinitFn>(dlsym(libHandle_, "geniex_deinit"));
    freeFn_ = reinterpret_cast<FreeFn>(dlsym(libHandle_, "geniex_free"));
    setLogFn_ = reinterpret_cast<SetLogFn>(dlsym(libHandle_, "geniex_set_log"));
    setLogLevelFn_ = reinterpret_cast<SetLogLevelFn>(dlsym(libHandle_, "geniex_set_log_level"));
    registerPluginFn_ = reinterpret_cast<RegisterPluginFn>(dlsym(libHandle_, "geniex_register_plugin"));
    getErrorMessageFn_ = reinterpret_cast<GetErrorMessageFn>(dlsym(libHandle_, "geniex_get_error_message"));
    createFn_ = reinterpret_cast<CreateFn>(dlsym(libHandle_, "geniex_vlm_create"));
    destroyFn_ = reinterpret_cast<DestroyFn>(dlsym(libHandle_, "geniex_vlm_destroy"));
    resetFn_ = reinterpret_cast<ResetFn>(dlsym(libHandle_, "geniex_vlm_reset"));
    chatFn_ = reinterpret_cast<ChatFn>(dlsym(libHandle_, "geniex_vlm_apply_chat_template"));
    genFn_ = reinterpret_cast<GenFn>(dlsym(libHandle_, "geniex_vlm_generate"));
    capsFn_ = reinterpret_cast<CapsFn>(dlsym(libHandle_, "geniex_vlm_get_capabilities"));

    if (!initFn_ || !deinitFn_ || !freeFn_ || !createFn_ || !destroyFn_ || !resetFn_ || !chatFn_ || !genFn_) {
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "libgeniex.so missing required C API symbols");
        unloadUnlocked();
        return false;
    }

    const bool isQairt = (pluginId.find("qairt") != std::string::npos);
    if (setLogLevelFn_) setLogLevelFn_(GENIEX_LOG_LEVEL_WARN);
    if (setLogFn_) setLogFn_(genieLogCallback);
    if (isQairt) {
#if defined(__ANDROID__)
        const std::string stagedRoot = stageQairtSdkRoot(ephemeralDir, libSearchDir, dspSearchDir);
        if (!stagedRoot.empty()) {
            const char* curRoot = std::getenv("GENIEX_QAIRT_LIB");
            if (!curRoot || std::strcmp(curRoot, stagedRoot.c_str()) != 0) {
                setenv("GENIEX_QAIRT_LIB", stagedRoot.c_str(), 1);
            }
        }
#endif
    }

    const int32_t initRc = initFn_();
    if (initRc != 0) {
        const char* errMsg = getErrorMessageFn_ ? getErrorMessageFn_(static_cast<geniex_ErrorCode>(initRc)) : "";
        __android_log_print(ANDROID_LOG_ERROR, "VaNative", "geniex_init failed rc=%d (%s)", initRc, errMsg ? errMsg : "");
        unloadUnlocked();
        return false;
    }
    runtimeInited_ = true;

    if (isQairt && registerPluginFn_) {
        const std::vector<std::string> candidatePlugins = {
            libSearchDir.empty() ? "" : (fs::path(libSearchDir) / "libgeniex_plugin_qairt.so").string(),
            "libgeniex_plugin_qairt.so"
        };
        const char* pluginErr = nullptr;
        for (const auto& pp : candidatePlugins) {
            if (pp.empty()) continue;
            pluginHandle_ = dlopen(pp.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (pluginHandle_) break;
            pluginErr = dlerror();
        }
        if (pluginHandle_) {
            auto pluginIdFn = reinterpret_cast<geniex_plugin_id_func>(dlsym(pluginHandle_, "plugin_id"));
            auto createPluginFn = reinterpret_cast<geniex_create_plugin_func>(dlsym(pluginHandle_, "create_plugin"));
            if (pluginIdFn && createPluginFn) {
                const int32_t regRc = registerPluginFn_(pluginIdFn, createPluginFn);
                __android_log_print(ANDROID_LOG_INFO, "VaNative", "geniex_register_plugin(qairt) -> %d", regRc);
            } else {
                __android_log_print(ANDROID_LOG_ERROR, "VaNative", "libgeniex_plugin_qairt.so missing plugin_id/create_plugin");
            }
        } else {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "dlopen libgeniex_plugin_qairt.so failed: %s", pluginErr ? pluginErr : "unknown");
        }
    }

    const fs::path ladeConfig = root / "genie_config_lade.json";
    std::string modelPath = (isQairt && fs::is_regular_file(ladeConfig) && fs::file_size(ladeConfig) > 0)
        ? ladeConfig.string()
        : (root / "genie_config.json").string();
    // Use the SoC-specific, verified release directly. Installed model files are immutable.
    std::string tokPath = (root / "tokenizer.json").string();
    std::string visPath = (root / "vision_encoder.bin").string();

    if (!isQairt) {
        for (const auto& entry : fs::directory_iterator(root)) {
            if (!entry.is_regular_file()) continue;
            const std::string fn = entry.path().filename().string();
            if (fn.find("mmproj") != std::string::npos && entry.path().extension() == ".gguf") {
                visPath = entry.path().string();
            } else if (entry.path().extension() == ".gguf") {
                modelPath = entry.path().string();
            }
        }
    }
    if (!fs::exists(modelPath) || !fs::exists(visPath)) {
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "GenieVlmExecutor::load missing files: modelPath=%s (exists=%d) visPath=%s (exists=%d)",
            modelPath.c_str(), fs::exists(modelPath) ? 1 : 0, visPath.c_str(), fs::exists(visPath) ? 1 : 0
        );
        unloadUnlocked();
        return false;
    }

    geniex_VlmCreateInput createIn{};
    createIn.model_path = modelPath.c_str();
    createIn.mmproj_path = visPath.c_str();
    createIn.tokenizer_path = fs::exists(tokPath) ? tokPath.c_str() : nullptr;
    createIn.plugin_id = isQairt ? "qairt" : "llama_cpp";
    createIn.device_id = isQairt ? "NPU" : (deviceId.empty() ? "GPU" : deviceId.c_str());
    createIn.vit_device_id = nullptr;
    // QairtVlm::create rejects non-zero n_ctx / n_gpu_layers with GENIEX_ERR_NOT_SUPPORTED (-100016);
    // context length on HTP is baked into the compiled context binaries and genie_config.json.
    createIn.config.n_ctx = isQairt ? 0 : contextTokens;
    createIn.config.n_gpu_layers = isQairt ? 0 : -1;
    const int thermalLevel = thermalLevel_.load(std::memory_order_acquire);
    constexpr int kThermalThrottling = 1;
    constexpr int kThermalSevere = 2;
    createIn.config.power_mode =
        (thermalLevel >= kThermalSevere) ? GENIEX_POWER_MODE_BALANCED
        : (thermalLevel >= kThermalThrottling) ? GENIEX_POWER_MODE_SUSTAINED_HIGH_PERFORMANCE
                                               : GENIEX_POWER_MODE_BURST;

    const int32_t createRc = createFn_(&createIn, &vlmHandle_);
#if defined(__ANDROID__)
    if (isQairt) {
        // Restore full DSP search path in case libgeniex_plugin_qairt.so rewrote ADSP_LIBRARY_PATH.
        ensureAdspContainsDspDirs(dspSearchDir, libSearchDir);
    }
#endif
    if (createRc != GENIEX_SUCCESS || !vlmHandle_) {
        const char* errMsg = getErrorMessageFn_ ? getErrorMessageFn_(static_cast<geniex_ErrorCode>(createRc)) : "";
        __android_log_print(
            ANDROID_LOG_ERROR, "VaNative",
            "geniex_vlm_create failed rc=%d (%s) model=%s vis=%s plugin=%s",
            createRc, errMsg ? errMsg : "", modelPath.c_str(), visPath.c_str(), createIn.plugin_id
        );
        unloadUnlocked();
        return false;
    }
    if (capsFn_) {
        geniex_VlmCapabilities caps{};
        if (capsFn_(vlmHandle_, &caps) == GENIEX_SUCCESS && !caps.supports_vision) {
            __android_log_print(ANDROID_LOG_ERROR, "VaNative", "VLM plugin lacks vision capability");
            unloadUnlocked();
            return false;
        }
    }

    loadedBundleDir_ = bundleDir;
    loadedPluginId_ = pluginId;
    loadedContextTokens_ = contextTokens;
#ifndef NDEBUG
    __android_log_print(ANDROID_LOG_INFO, "VaVlm",
        "load backend=%s device=%s context=%d config=%s status=ok", createIn.plugin_id,
        createIn.device_id, loadedContextTokens_, fs::path(modelPath).filename().string().c_str());
#endif
    ephemeralDir_ = ephemeralDir;
    lastTruncated_.store(false, std::memory_order_relaxed);
    return true;
}

void GenieVlmExecutor::unload() {
    std::lock_guard<std::mutex> lock(mu_);
    unloadUnlocked();
}

bool GenieVlmExecutor::isLoaded() const {
    std::lock_guard<std::mutex> lock(mu_);
    return vlmHandle_ != nullptr;
}

bool GenieVlmExecutor::wasLastTruncated() const {
    return lastTruncated_.load(std::memory_order_relaxed);
}

std::string GenieVlmExecutor::generate(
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
    if (!vlmHandle_ || !chatFn_ || !genFn_ || !resetFn_) return "";

    if (resetKv) {
        conversationPrefixUtf8_.clear();
        retainedAnchorBmp_.wipeNow();
        hasRetainedAnchorBmp_ = false;
        if (resetFn_(vlmHandle_) != GENIEX_SUCCESS) return "";
    }

    if (abortFlag.load(std::memory_order_relaxed)) return "";
    ScopedEphemeralBmp bmpGuard;
    std::string bmpName;
    if (hasImage) {
        if (!rgb512) return "";
        if (!ephemeralDir_.empty()) {
            std::error_code ec;
            std::filesystem::create_directories(ephemeralDir_, ec);
            bmpName = ephemeralDir_ + "/va_vlm_512.bmp";
        }
        if (!bmpGuard.write(rgb512, ScopedEphemeralBmp::kBytes - ScopedEphemeralBmp::kHeader)) return "";
#if defined(__ANDROID__)
        // Proactively probe /proc/self/fd/<memfd> readability under Android 16 SELinux untrusted_app policy.
        if (!preferNamedImage_ && !bmpName.empty()) {
            const int probeFd = ::open(bmpGuard.path().c_str(), O_RDONLY | O_CLOEXEC);
            if (probeFd >= 0) {
                ::close(probeFd);
            } else {
                preferNamedImage_ = true;
            }
        }
#endif
        if (preferNamedImage_ && !bmpGuard.addName(bmpName)) preferNamedImage_ = false;
        if (resetKv) {
            retainedAnchorBmp_.wipeNow();
            hasRetainedAnchorBmp_ = false;
            if (retainedAnchorBmp_.write(rgb512, ScopedEphemeralBmp::kBytes - ScopedEphemeralBmp::kHeader)) {
                if (preferNamedImage_ && !ephemeralDir_.empty()) {
                    const std::string anchorName = ephemeralDir_ + "/va_vlm_anchor_512.bmp";
                    retainedAnchorBmp_.addName(anchorName);
                }
                hasRetainedAnchorBmp_ = true;
            }
        }
    }

    auto releaseChatGrammar = [this](geniex_ChatTemplateGrammar& g) {
        if (!freeFn_) return;
        if (g.grammar) { freeFn_(g.grammar); g.grammar = nullptr; }
        if (g.generation_prompt) { freeFn_(g.generation_prompt); g.generation_prompt = nullptr; }
        if (g.triggers) { freeFn_(g.triggers); g.triggers = nullptr; }
        if (g.preserved_tokens) { freeFn_(g.preserved_tokens); g.preserved_tokens = nullptr; }
    };

    std::string finalClean;
    for (int attempt = 0; attempt < 2; ++attempt) {
        geniex_VlmContent sysContent{"text", systemPrompt.c_str()};
        geniex_VlmContent userImgAndText[2] = {
            {"image", bmpGuard.path().c_str()},
            {"text", userPrompt.c_str()}
        };
        geniex_VlmContent userTextOnly[1] = {
            {"text", userPrompt.c_str()}
        };

        geniex_VlmChatMessage msgs[2]{};
        int32_t msgCount = 0;
        if (resetKv && !systemPrompt.empty()) {
            msgs[msgCount].role = "system";
            msgs[msgCount].contents = &sysContent;
            msgs[msgCount].content_count = 1;
            ++msgCount;
        }
        msgs[msgCount].role = "user";
        msgs[msgCount].contents = hasImage ? userImgAndText : userTextOnly;
        msgs[msgCount].content_count = hasImage ? 2 : 1;
        ++msgCount;

        geniex_VlmApplyChatTemplateInput chatIn{};
        chatIn.messages = msgs;
        chatIn.message_count = msgCount;
        geniex_VlmApplyChatTemplateOutput formatted{};
        const int32_t chatRc = chatFn_(vlmHandle_, &chatIn, &formatted);
        if (chatRc != GENIEX_SUCCESS || !formatted.formatted_text) {
            if (formatted.formatted_text && freeFn_) freeFn_(formatted.formatted_text);
            releaseChatGrammar(formatted.chat_template_grammar);
            if (attempt == 0 && hasImage && !bmpGuard.named() && !bmpName.empty() &&
                !abortFlag.load(std::memory_order_relaxed)) {
                __android_log_print(
                    ANDROID_LOG_WARN, "VaNative",
                    "GenieX chat template rejected memfd BMP (%s rc=%d); retrying with named memory",
                    bmpGuard.path().c_str(), chatRc
                );
                if (!bmpGuard.addName(bmpName)) return "";
                if (resetKv && hasRetainedAnchorBmp_ && !retainedAnchorBmp_.named() && !ephemeralDir_.empty()) {
                    retainedAnchorBmp_.addName(ephemeralDir_ + "/va_vlm_anchor_512.bmp");
                }
                if (resetKv) {
                    conversationPrefixUtf8_.clear();
                    if (resetFn_(vlmHandle_) != GENIEX_SUCCESS) return "";
                }
                continue;
            }
            return "";
        }

        geniex_SamplerConfig sampler{};
        sampler.temperature = execCfg.temperature;
        sampler.top_k = execCfg.topK;
        sampler.top_p = execCfg.topP;
        sampler.repetition_penalty = execCfg.repetitionPenalty;
        sampler.seed = execCfg.seed;

        const bool reattachPrefixImage = !hasImage && !resetKv && !conversationPrefixUtf8_.empty() && hasRetainedAnchorBmp_;
        const char* imgPtrs[1] = {
            hasImage ? bmpGuard.path().c_str()
                     : (reattachPrefixImage ? retainedAnchorBmp_.path().c_str() : nullptr)
        };
        geniex_GenerationConfig genCfg{};
        genCfg.max_tokens = std::max(VlmExecConfig::kMinMaxPredictTokens, maxTokens);
        genCfg.image_paths = (hasImage || reattachPrefixImage) ? imgPtrs : nullptr;
        genCfg.image_count = (hasImage || reattachPrefixImage) ? 1 : 0;
        genCfg.sampler_config = &sampler;

        struct StreamState {
            std::atomic<bool>& abort;
            const VlmTextStream::Sink& sink;
            VlmTextStream stream;
        } streamState{abortFlag, onTokenChunk, {}};
        // Returning false is reserved for cancellation. A repeated suffix is
        // quarantined locally while QAIRT finishes within the token budget.
        auto tokenTrampoline = [](const char* piece, void* opaque) -> bool {
            auto& st = *static_cast<StreamState*>(opaque);
            if (st.abort.load(std::memory_order_relaxed)) return false;
            if (piece && *piece && !st.stream.append(piece, st.sink)) {
                st.abort.store(true, std::memory_order_relaxed);
                return false;
            }
            return true;
        };

        std::string deltaPromptText(formatted.formatted_text);
        if (!resetKv && !hasImage) {
            constexpr const char* kSysStart = "<|im_start|>system";
            constexpr const char* kImEnd = "<|im_end|>";
            if (deltaPromptText.rfind(kSysStart, 0) == 0) {
                const size_t endPos = deltaPromptText.find(kImEnd);
                if (endPos != std::string::npos) {
                    size_t cut = endPos + std::strlen(kImEnd);
                    while (cut < deltaPromptText.size() && (deltaPromptText[cut] == '\n' || deltaPromptText[cut] == '\r')) {
                        ++cut;
                    }
                    deltaPromptText.erase(0, cut);
                }
            }
        }

        // QAIRT VLMPipeline::generate expects prompt_utf8 to contain the monotonically growing
        // full chat history prefix (and resets the HTP KV cache with "VLM history shrank (...)
        // without reset() - resetting KV cache" whenever prompt_utf8 is shorter than prior history!).
        const std::string promptText = (!resetKv && !conversationPrefixUtf8_.empty())
            ? (conversationPrefixUtf8_ + deltaPromptText)
            : deltaPromptText;

        geniex_VlmGenerateInput genIn{};
        genIn.prompt_utf8 = promptText.c_str();
        genIn.config = &genCfg;
        genIn.on_token = tokenTrampoline;
        genIn.user_data = &streamState;

        geniex_VlmGenerateOutput genOut{};
#ifndef NDEBUG
        __android_log_print(ANDROID_LOG_INFO, "VaVlm",
            "generate backend=%s context=%d temperature=%.3f top_k=%d top_p=%.3f "
            "repetition_penalty=%.3f seed=%d max_tokens=%d image_count=%d",
            loadedPluginId_.c_str(), loadedContextTokens_, sampler.temperature, sampler.top_k,
            sampler.top_p, sampler.repetition_penalty, sampler.seed, genCfg.max_tokens, genCfg.image_count);
#endif
        const int32_t rc = genFn_(vlmHandle_, &genIn, &genOut);

        if (rc != GENIEX_SUCCESS && attempt == 0 && !streamState.stream.emitted() &&
            hasImage && !bmpGuard.named() && !bmpName.empty() &&
            !abortFlag.load(std::memory_order_relaxed)) {
            __android_log_print(
                ANDROID_LOG_WARN, "VaNative",
                "GenieX generate rejected memfd BMP (%s rc=%d); retrying with named memory",
                bmpGuard.path().c_str(), rc
            );
            if (formatted.formatted_text && freeFn_) freeFn_(formatted.formatted_text);
            releaseChatGrammar(formatted.chat_template_grammar);
            if (genOut.full_text && freeFn_) freeFn_(genOut.full_text);
            if (!bmpGuard.addName(bmpName)) return "";
            if (resetKv && hasRetainedAnchorBmp_ && !retainedAnchorBmp_.named() && !ephemeralDir_.empty()) {
                retainedAnchorBmp_.addName(ephemeralDir_ + "/va_vlm_anchor_512.bmp");
            }
            if (resetKv) {
                conversationPrefixUtf8_.clear();
                if (resetFn_(vlmHandle_) != GENIEX_SUCCESS) return "";
            }
            continue;
        }

        const std::string stopReason = genOut.profile_data.stop_reason ? genOut.profile_data.stop_reason : "";
        if (rc == GENIEX_SUCCESS && stopReason != "user" && !abortFlag.load(std::memory_order_relaxed)) {
            const bool atLimit =
                stopReason == "length" || stopReason == "context_length" || stopReason == "max_tokens" ||
                (stopReason.empty() && genOut.profile_data.generated_tokens >= genCfg.max_tokens);
            const bool delivered = streamState.stream.finish(genOut.full_text, atLimit, onTokenChunk);
            if (delivered) finalClean = streamState.stream.text();
            else abortFlag.store(true, std::memory_order_relaxed);
            completed_.store(delivered, std::memory_order_relaxed);
            // Remember a proven name requirement for this handle, never after two failures.
            if (delivered && attempt > 0 && !finalClean.empty()) {
                preferNamedImage_ = true;
                if (resetKv && hasRetainedAnchorBmp_ && !retainedAnchorBmp_.named() && !ephemeralDir_.empty()) {
                    retainedAnchorBmp_.addName(ephemeralDir_ + "/va_vlm_anchor_512.bmp");
                }
            }
            // The device KV includes any hidden tail. Force the next question
            // to rebuild from the retained frame and visible conversation.
            const bool truncatedHere = atLimit || streamState.stream.suppressed();
            if (truncatedHere || !delivered || finalClean.empty()) {
                lastTruncated_.store(truncatedHere, std::memory_order_relaxed);
                conversationPrefixUtf8_.clear();
                retainedAnchorBmp_.wipeNow();
                hasRetainedAnchorBmp_ = false;
            } else {
                conversationPrefixUtf8_ = promptText + finalClean + "<|im_end|>\n";
            }
        } else {
            conversationPrefixUtf8_.clear();
            retainedAnchorBmp_.wipeNow();
            hasRetainedAnchorBmp_ = false;
        }

        if (formatted.formatted_text && freeFn_) freeFn_(formatted.formatted_text);
        releaseChatGrammar(formatted.chat_template_grammar);
        if (genOut.full_text && freeFn_) freeFn_(genOut.full_text);
        break;
    }

    bmpGuard.wipeNow();
    return finalClean;
}

void GenieVlmExecutor::unloadUnlocked() {
    if (vlmHandle_ && destroyFn_) {
        destroyFn_(vlmHandle_);
        vlmHandle_ = nullptr;
    }
    if (runtimeInited_ && deinitFn_) {
        deinitFn_();
        runtimeInited_ = false;
    }
    if (pluginHandle_) {
        dlclose(pluginHandle_);
        pluginHandle_ = nullptr;
    }
    if (libHandle_) {
        dlclose(libHandle_);
        libHandle_ = nullptr;
    }
    initFn_ = nullptr;
    deinitFn_ = nullptr;
    freeFn_ = nullptr;
    setLogFn_ = nullptr;
    setLogLevelFn_ = nullptr;
    registerPluginFn_ = nullptr;
    getErrorMessageFn_ = nullptr;
    createFn_ = nullptr;
    destroyFn_ = nullptr;
    resetFn_ = nullptr;
    chatFn_ = nullptr;
    genFn_ = nullptr;
    capsFn_ = nullptr;
    preferNamedImage_ = false;
    loadedBundleDir_.clear();
    loadedPluginId_.clear();
    loadedContextTokens_ = 0;
    conversationPrefixUtf8_.clear();
    retainedAnchorBmp_.wipeNow();
    hasRetainedAnchorBmp_ = false;
}

GenieVlmExecutor::~GenieVlmExecutor() {
    unload();
}

}  // namespace va_native
