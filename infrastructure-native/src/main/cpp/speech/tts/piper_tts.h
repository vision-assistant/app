#pragma once

#include "speech/tts/piper_phonemes.h"

#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace va_native {

class QnnGraphExecutor;
class OrtGraphExecutor;
class EspeakPhonemizer;

/**
 * Piper-VIE Clause-Level TTS:
 * Supports split bucket models (text 128/256/512, frame 256/512/1024/1536 in .dlc/.onnx/.bin)
 * as well as monolithic ONNX fallback (piper_onnx_native.onnx).
 */
class PiperTts {
public:
    std::vector<int16_t> synthesizeClause(
        QnnGraphExecutor& qnn,
        OrtGraphExecutor& ort,
        EspeakPhonemizer& espeak,
        const std::string& bundleDir,
        const std::string& gpuBackendPath,
        const std::string& cpuBackendPath,
        const std::string& systemPath,
        const std::string& clauseVi,
        float lengthScale
    );

private:
    std::mutex mu_;
    piper::PhonemeInventory phonemes_;
};

}  // namespace va_native
