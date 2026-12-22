#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "speech/stt/moonshine_graph.h"
#include "speech/stt/moonshine_tokenizer.h"
#include <atomic>
#include <cassert>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace va_native {
OrtGraphExecutor::~OrtGraphExecutor() = default;
bool OrtGraphExecutor::getInputMetas(const std::string&, std::vector<OrtTensorMeta>&) const { std::abort(); }
bool OrtGraphExecutor::infer(const std::string&, const std::vector<OrtTensorInput>&, std::vector<OrtTensorOutput>&) { std::abort(); }
}  // namespace va_native

namespace {
std::vector<std::string> gPerfCalls;
int gInferCalls = 0;
float gDummyOut = 1.0f;
size_t gDummyFloats = 1;
float* gDummyOutPtr = &gDummyOut;
std::mutex gMockMu;
std::condition_variable gMockCv;
bool gHoldInfer = false;
bool gInsideInfer = false;
bool gReleaseInfer = false;

int mockInit(const char*, const char*, const char*, const char*) { return 0; }

bool gVerifyMoonshineDecoder = false;
int gDecoderSteps = 0;

int mockInfer(
    const char*,
    const float* const* inputs,
    const size_t* inputFloats,
    size_t inputCount,
    float*** outputs,
    size_t** outputFloats,
    size_t* outputCount
) {
    if (gVerifyMoonshineDecoder) {
        // Verify QAIRT 2.51.40 reordered static decoder inputs:
        // IN[0]=last_index[1], IN[1]=encoder_hidden_states[121248], IN[2]=ids[133],
        // IN[3]=cos[4256], IN[4]=sin[4256], IN[5]=self_mask[17689], IN[6]=cross_mask[55993].
        assert(inputCount == 7);
        assert(inputFloats[0] == 1 && inputs[0][0] == static_cast<float>(gDecoderSteps));
        assert(inputFloats[1] == 421 * 288 && inputs[1][0] == 0.25f);
        assert(inputFloats[2] == 133 && inputs[2][0] == 1.0f);
        if (gDecoderSteps == 1) assert(inputs[2][1] == 3.0f);
        assert(inputFloats[3] == 133 * 32 && inputs[3][0] == 0.75f);
        assert(inputFloats[4] == 133 * 32 && inputs[4][0] == -0.5f);
        assert(inputFloats[5] == 133 * 133);
        assert(inputFloats[6] == 133 * 421);
        static std::vector<float> sLogits(va_native::moonshine::kVocabularySize, 0.0f);
        static float* sLogitsPtr = nullptr;
        static size_t sLogitsLen = va_native::moonshine::kVocabularySize;
        std::fill(sLogits.begin(), sLogits.end(), 0.0f);
        sLogits[gDecoderSteps == 0 ? 3 : va_native::moonshine::kEosId] = 40.0f;
        sLogitsPtr = sLogits.data();
        ++gDecoderSteps;
        *outputs = &sLogitsPtr;
        *outputFloats = &sLogitsLen;
        *outputCount = 1;
        return 0;
    }
    {
        std::unique_lock<std::mutex> lk(gMockMu);
        if (gHoldInfer) {
            gInsideInfer = true;
            gMockCv.notify_all();
            gMockCv.wait(lk, [] { return gReleaseInfer; });
            gHoldInfer = false;
        }
    }
    ++gInferCalls;
    *outputs = &gDummyOutPtr;
    *outputFloats = &gDummyFloats;
    *outputCount = 1;
    return 0;
}

void mockDestroy(const char*) {}
void mockFreeOutputs(float**, size_t*, size_t) {}
int gMockHtpReady = 1;
int mockProbeHtp(const char*, const char*) { return gMockHtpReady; }

int mockSetPerfProfile(const char* profile) {
    gPerfCalls.emplace_back(profile ? profile : "");
    return 0;
}
}  // namespace

void* dlsym(void*, const char* nm) {
    if (!nm) return nullptr;
    if (std::strcmp(nm, "va_graph_init") == 0) return reinterpret_cast<void*>(&mockInit);
    if (std::strcmp(nm, "va_graph_infer") == 0) return reinterpret_cast<void*>(&mockInfer);
    if (std::strcmp(nm, "va_graph_destroy") == 0) return reinterpret_cast<void*>(&mockDestroy);
    if (std::strcmp(nm, "va_graph_free_outputs") == 0) return reinterpret_cast<void*>(&mockFreeOutputs);
    if (std::strcmp(nm, "va_qnn_probe_htp_ready") == 0) return reinterpret_cast<void*>(&mockProbeHtp);
    if (std::strcmp(nm, "va_qnn_set_perf_profile") == 0) return reinterpret_cast<void*>(&mockSetPerfProfile);
    return nullptr;
}

int main(int, char** argv) {
    using namespace va_native;
    QnnGraphExecutor qnn;
    assert(qnn.configureLibrary("."));
    gMockHtpReady = 1;
    assert(qnn.probeHtpReady("libQnnHtp.so", "libcdsprpc.so"));
    gMockHtpReady = 0;
    assert(!qnn.probeHtpReady("libQnnHtp.so", "libcdsprpc.so"));
    gMockHtpReady = 1;
    assert(qnn.ensureLoaded("test_graph", argv[0], "libQnnHtp.so", "libQnnSystem.so"));

    const float inputVal = 0.5f;
    const float* inputs[1] = {&inputVal};
    const size_t inputFloats[1] = {1};
    std::vector<std::vector<float>> outputs;

    // 1. Normal -> "burst" on infer entry, "balanced" reset on exit.
    gPerfCalls.clear();
    qnn.setThermalLevel(QnnThermalLevel::Normal);
    assert(gPerfCalls.empty());
    assert(qnn.infer("test_graph", inputs, inputFloats, 1, outputs));
    assert((gPerfCalls == std::vector<std::string>{"burst", "balanced"}));
    assert(outputs.size() == 1 && outputs[0].size() == 1 && outputs[0][0] == 1.0f);

    // 2. Throttling -> "sustained_high_performance" on infer entry, "balanced" reset on exit.
    gPerfCalls.clear();
    qnn.setThermalLevel(QnnThermalLevel::Throttling);
    assert(gPerfCalls.empty());
    assert(qnn.infer("test_graph", inputs, inputFloats, 1, outputs));
    assert((gPerfCalls == std::vector<std::string>{"sustained_high_performance", "balanced"}));

    // 3. Severe -> immediate "balanced" reset on setThermalLevel, and "balanced" on infer.
    gPerfCalls.clear();
    qnn.setThermalLevel(QnnThermalLevel::Severe);
    assert((gPerfCalls == std::vector<std::string>{"balanced"}));
    gPerfCalls.clear();
    assert(qnn.infer("test_graph", inputs, inputFloats, 1, outputs));
    assert((gPerfCalls == std::vector<std::string>{"balanced", "balanced"}));

    // 4. Cooling back to Normal restores "burst".
    gPerfCalls.clear();
    qnn.setThermalLevel(QnnThermalLevel::Normal);
    assert(qnn.infer("test_graph", inputs, inputFloats, 1, outputs));
    assert((gPerfCalls == std::vector<std::string>{"burst", "balanced"}));
    assert(gInferCalls == 4);

    // 5. setThermalLevel(Severe) while another thread holds mu_ in infer() returns
    // non-blocking (try_to_lock) and subsequent infer observes "balanced".
    gPerfCalls.clear();
    {
        std::lock_guard<std::mutex> lk(gMockMu);
        gHoldInfer = true;
        gInsideInfer = false;
        gReleaseInfer = false;
    }
    std::vector<std::vector<float>> asyncOut;
    bool asyncOk = false;
    std::thread worker([&] {
        asyncOk = qnn.infer("test_graph", inputs, inputFloats, 1, asyncOut);
    });
    {
        std::unique_lock<std::mutex> lk(gMockMu);
        gMockCv.wait(lk, [] { return gInsideInfer; });
    }
    // Must not deadlock even though worker holds QnnGraphExecutor::mu_.
    qnn.setThermalLevel(QnnThermalLevel::Severe);
    {
        std::lock_guard<std::mutex> lk(gMockMu);
        gReleaseInfer = true;
    }
    gMockCv.notify_all();
    worker.join();
    assert(asyncOk);
    // Worker entered with Normal ("burst"), did not get stalled by setThermalLevel(Severe), exited with "balanced".
    assert((gPerfCalls == std::vector<std::string>{"burst", "balanced"}));
    // Next infer observes Severe -> "balanced" immediately.
    gPerfCalls.clear();
    assert(qnn.infer("test_graph", inputs, inputFloats, 1, outputs));
    assert((gPerfCalls == std::vector<std::string>{"balanced", "balanced"}));
    assert(gInferCalls == 6);

    // 6. Verify Moonshine static QNN decoder reorders all 7 tensors to match graph IoMeta
    // (QAIRT 2.51.40 order: last_index, encoder_hidden_states, ids, cos, sin, self_mask, cross_mask).
    {
        namespace fs = std::filesystem;
        const fs::path tmpDir = fs::temp_directory_path() / "va_qnn_moonshine_meta";
        fs::remove_all(tmpDir);
        fs::create_directories(tmpDir);
        const fs::path decBin = tmpDir / "decoder.bin";
        std::ofstream(decBin) << "bin";
        std::ofstream(tmpDir / "metadata.json")
            << R"({"buckets":{"10.14s":{)"
            << R"("decoder_in_names":["last_index","encoder_hidden_states","ids","cos","sin","self_mask","cross_mask"],)"
            << R"("decoder_in_shapes":[[1],[1,421,288],[1,133],[1,133,32],[1,133,32],[1,1,133,133],[1,1,133,421]],)"
            << R"("decoder_out_names":["logits"],)"
            << R"("decoder_out_shapes":[[1,1,32768]]}}})";

        assert(qnn.ensureLoaded("stt_dec_10.14s", decBin.string(), "libQnnHtp.so", "libQnnSystem.so"));
        QnnGraphIoMeta meta;
        assert(qnn.getGraphIoMeta("stt_dec_10.14s", meta) && meta.inputNames.size() == 7 && meta.inputNames[0] == "last_index");

        OrtGraphExecutor dummyOrt;
        const moonshine::SttBucketSpec bucket{"10.14s", 162240, 421, 133, "", "", decBin.string(), false};
        const std::vector<float> ropeCos(133 * 32, 0.75f);
        const std::vector<float> ropeSin(133 * 32, -0.5f);
        const std::vector<float> encoded(421 * 288, 0.25f);
        const std::vector<int64_t> bias;
        std::atomic<bool> abortFlag{false};
        const moonshine::DecoderInput decIn{
            dummyOrt, qnn, "stt_dec_10.14s", false, bucket,
            40, 8, ropeCos, ropeSin, encoded, bias, abortFlag
        };
        gVerifyMoonshineDecoder = true;
        gDecoderSteps = 0;
        moonshine::DecodedTokens decoded;
        assert(moonshine::decode(decIn, decoded));
        gVerifyMoonshineDecoder = false;
        assert(gDecoderSteps == 2);
        assert((decoded.ids == std::vector<int64_t>{moonshine::kBosId, 3, moonshine::kEosId}));
        fs::remove_all(tmpDir);
    }

    std::cout << "qnn_contract: normal/throttling/severe + bug_app_6_try_to_lock + moonshine_reordered_7in ok\n";
    return 0;
}
