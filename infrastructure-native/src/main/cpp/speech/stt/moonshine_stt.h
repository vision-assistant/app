#pragma once

#include "speech/stt/moonshine_tokenizer.h"

#include <atomic>
#include <array>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace va_native {

class QnnGraphExecutor;
class OrtGraphExecutor;

/**
 * Moonshine-Tiny-Vi Offline Vietnamese STT:
 * 16 kHz PCM float -> silence-window chunking -> Frontend -> Encoder ->
 * RoPE Greedy Decoder -> SentencePiece UTF-8 detokenization.
 */
struct SttTrace {
    // Per stage: 0 absent, 1 started, 2 loaded, 3 executed successfully.
    std::array<int64_t, 3> state{};
    std::array<int64_t, 3> micros{};
    bool kv = false;
};

class MoonshineStt {
public:
    std::string transcribe(
        QnnGraphExecutor& qnn,
        OrtGraphExecutor& ort,
        const std::string& bundleDir,
        const std::string& gpuBackendPath,
        const std::string& cpuBackendPath,
        const std::string& systemPath,
        const float* pcm16k,
        size_t numSamples,
        std::atomic<bool>& abortFlag,
        bool* inferSucceeded,
        SttTrace& trace
    );

private:
    void ensureRopeTablesUnlocked(size_t maxSeqLen, size_t rotaryDim, float theta);

    std::mutex mu_;
    std::vector<float> ropeCos_;
    std::vector<float> ropeSin_;
    MoonshineTokenizer tokenizer_;
};

}  // namespace va_native
