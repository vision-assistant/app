#pragma once

#include <array>
#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

namespace va_native {
class OrtGraphExecutor;
class QnnGraphExecutor;

namespace piper {

// ONNX and QNN export scales in the same order: noise, length and duration noise.
struct SynthesisScales {
    std::array<float, 3> values;
    float noise() const { return values[0]; }
    float length() const { return values[1]; }
};

struct SplitRuntime {
    QnnGraphExecutor& qnn;
    OrtGraphExecutor& ort;
    const std::string& gpu;
    const std::string& cpu;
    const std::string& system;
};

// An empty result signals that the caller must retry the entire clause with the monolithic graph.
std::vector<int16_t> synthesizeSplit(const SplitRuntime& runtime, const std::filesystem::path& directory,
                                     const std::vector<int64_t>& ids, const SynthesisScales& scales,
                                     char punctuation);

}  // namespace piper
}  // namespace va_native
