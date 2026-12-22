#include "speech/tts/piper_buckets.h"
#include "speech/tts/espeak_phonemizer.h"
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "speech/tts/piper_tts.h"
#include "speech/tts/piper_dsp.h"
#include "speech/tts/piper_text_vi.h"
#include <algorithm>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>

namespace {
enum class Fault { None, IncompleteNames, InvalidDuration, ShortFlow, ShortVocoder };
Fault fault = Fault::None;
bool mockQnn = false;
std::vector<std::string> stageCalls;
std::vector<float> sampledLatent;

using Floats = std::vector<float>;
using Outputs = std::vector<Floats>;

// Use the smallest complete bucket pair. The fixture deliberately permutes the ORT output names.
constexpr int kText = 128;
constexpr int kFrames = 256;
constexpr int kTextPlane = kText * va_native::piper::kLatentChannels;
constexpr int kFramePlane = kFrames * va_native::piper::kLatentChannels;

Floats fixtureWave(size_t samples) {
    Floats wave(samples);
    for (size_t i = 0; i < samples; ++i) wave[i] = .2f * std::sin(.07f * static_cast<float>(i));
    return wave;
}

Outputs runFixture(const std::string& key, const std::vector<size_t>& sizes, const float* data) {
    stageCalls.push_back(key);
    auto expect = [&](std::vector<size_t> shape) {
        if (sizes != shape) throw std::runtime_error("Incorrect input order or size for " + key);
    };
    if (key == "piper_ac_128") {
        expect({kText, 1});
        if (data[0] != 1.f || data[1] != 0.f) throw std::runtime_error("Phoneme padding changed");
        Floats mask(kText);
        mask[0] = 1.f;
        return {Floats(kTextPlane, 1.f), Floats(kTextPlane, .5f), Floats(kTextPlane), std::move(mask)};
    }
    if (key == "piper_dur_128") {
        expect({kTextPlane, kText, 3, 2 * kText});
        if (data[0] != 1.f) throw std::runtime_error("Missing encoded features");
        Floats duration(kText);
        if (fault == Fault::InvalidDuration) duration[0] = std::numeric_limits<float>::infinity();
        return {std::move(duration)};
    }
    if (key == "piper_flow_256") {
        expect({kFramePlane, kFrames});
        sampledLatent.assign(data, data + kFramePlane);
        return {Floats(kFramePlane - (fault == Fault::ShortFlow), .5f)};
    }
    if (key == "piper_voc_256") {
        expect({kFramePlane});
        return {fixtureWave(kFrames * va_native::piper::kSamplesPerFrame - (fault == Fault::ShortVocoder))};
    }
    throw std::runtime_error("Unexpected Piper stage " + key);
}

std::string gCapturedNormalizedVi;
std::string gReturnIpa;
bool gEnableMockOrt = false;
float gCapturedScales[3] = {0.f, 0.f, 0.f};
}

namespace va_native {
EspeakPhonemizer::~EspeakPhonemizer() = default;
bool EspeakPhonemizer::initialize(const std::string&, const std::string&) { return true; }
void EspeakPhonemizer::terminate() {}
std::string EspeakPhonemizer::phonemizeVi(const std::string& textVi) {
    gCapturedNormalizedVi = textVi;
    return gReturnIpa;
}
OrtGraphExecutor::~OrtGraphExecutor() = default;
bool OrtGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&) { return gEnableMockOrt; }
bool OrtGraphExecutor::infer(const std::string& key, const std::vector<OrtTensorInput>& inputs, std::vector<OrtTensorOutput>& outputs) {
    if (!gEnableMockOrt) return false;
    if (key != "piper_mono") {
        std::vector<size_t> sizes;
        for (const auto& t : inputs) sizes.push_back(t.numFloats);
        if (key == "piper_dur_128") {
            if (inputs.at(2).name != "duration_noise" || inputs.at(3).name != "scales")
                throw std::runtime_error("Named ORT duration inputs changed");
            std::swap(sizes[2], sizes[3]);  // QNN is positional, scales before duration noise.
        }
        auto tensors = runFixture(key, sizes, inputs.at(0).data);
        outputs.clear();
        if (key == "piper_ac_128") {
            outputs.push_back({"text_mask", std::move(tensors[3]), {}});
            outputs.push_back({"output_2", std::move(tensors[2]), {}});
            outputs.push_back({"encoded", std::move(tensors[0]), {}});
            outputs.push_back({fault == Fault::IncompleteNames ? "bad" : "mean", std::move(tensors[1]), {}});
        } else outputs.push_back({"output", std::move(tensors[0]), {}});
        return true;
    }
    stageCalls.push_back(key);
    for (const auto& inp : inputs) {
        if (inp.name == "scales" && inp.data && inp.numFloats >= 3) {
            gCapturedScales[0] = inp.data[0];
            gCapturedScales[1] = inp.data[1];
            gCapturedScales[2] = inp.data[2];
        }
    }
    OrtTensorOutput out;
    out.name = "output";
    out.data = fixtureWave(4410u);
    out.shape = {1, 1, 1, 4410};
    outputs = {std::move(out)};
    return true;
}
void OrtGraphExecutor::unloadPrefix(const std::string&) {}
void OrtGraphExecutor::unloadAll() {}
QnnGraphExecutor::~QnnGraphExecutor() = default;
bool QnnGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&, const std::string&) { return mockQnn; }
bool QnnGraphExecutor::infer(const std::string& key, const float* const* inputs, const size_t* sizes,
                             size_t count, std::vector<std::vector<float>>& outputs) {
    if (!mockQnn) return false;
    outputs = runFixture(key, std::vector<size_t>(sizes, sizes + count), inputs[0]);
    return true;
}
bool QnnGraphExecutor::getGraphIoMeta(const std::string&, QnnGraphIoMeta&) const { return false; }
}

using namespace va_native::piper;

static void verify(bool ok, const char* name) {
    if (!ok) throw std::runtime_error(name);
    std::cout << name << "\tok\n";
}
int main() {
    const std::vector<int> choices{512,128,256};
    verify(fitBucket(128, choices) == 128 && fitBucket(129, choices) == 256 &&
           fitBucket(512, choices) == 512, "exact_or_next_capacity");
    verify(!fitBucket(513, choices) && !fitBucket(1, {}) && !fitBucket(0, choices), "no_truncated_text");
    int calls = 0;
    const auto noise = durationNoise(3, 5, [&] { return float(++calls); });
    verify(noise == std::vector<float>({1,2,3,0,0,4,5,6,0,0}) && calls == 6, "noise_channel_stride");
    verify(durationNoise(4, 3, [] { return 2.f; }).empty(), "bad_noise_capacity");
    size_t rows = 0;
    for (int n : choices) for (int len=1; len<=n; ++len) {
        int seq = 0;
        const auto tests = durationNoise(len, n, [&] { return float(++seq); });
        for (int channel=0; channel<2; ++channel) for (int t=0; t<n; ++t) {
            if (tests[channel*n+t] != float(t < len ? channel*len+t+1 : 0)) return 2;
        }
        ++rows;
    }
    verify(rows==896, "noise_all_896_lengths");
    const auto nan = std::numeric_limits<float>::quiet_NaN();
    const auto inf = std::numeric_limits<float>::infinity();
    verify(!finiteTensor({1,nan,0},3) && !finiteTensor({1,0},3) &&
           !finiteTensor({inf,0,0},3) && finiteTensor({1,2,3},3), "tensor_shape_and_finiteness");
    const std::vector<float> duration{0,0,0,0}, mask{1,1,1,0};
    const auto plan = alignFrames(3,4,duration,mask,1.24f,{4,8,12});
    verify(plan.capacity == 8 && plan.frames == std::vector<int>({2,2,2}) && plan.length == 6, "full_alignment");
    verify(!alignFrames(3,4,duration,mask,1.24f,{4}).capacity, "retry_instead_of_truncating_audio");
    verify(!alignFrames(3,4,{0,0,0},mask,1,{8}).capacity && !alignFrames(3,4,duration,{1},1,{8}).capacity, "short_duration_or_mask");
    verify(!alignFrames(3,4,duration,{1,0,1,0},1,{8}).capacity &&
           !alignFrames(3,4,duration,mask,nan,{8}).capacity, "missing_token_or_invalid_speed");
    verify(!alignFrames(3,4,{0,9000,0,0},mask,1,{8}).capacity &&
           !alignFrames(3,4,{0,-9000,0,0},mask,1,{8}).capacity, "exp_overflow_and_underflow");
    verify(!alignFrames(3,4,{0,nan,0,0},mask,1,{8}).capacity, "nonfinite_duration");
    verify(pcmLength(6,8,2048)==1536 && pcmLength(8,8,2048)==2048, "remove_padding_only");
    verify(!pcmLength(6,8,1500) && !pcmLength(6,8,2049) &&
           !pcmLength(9,8,2048) && !pcmLength(0,0,0), "reject_incomplete_vocoder_signal");

    // #R3: UTF-8 boundary and decimal normalization contracts in piper_tts.cpp
    va_native::QnnGraphExecutor qnn;
    va_native::OrtGraphExecutor ort;
    va_native::EspeakPhonemizer espeak;
    va_native::PiperTts piper;
    auto normOf = [&](const std::string& input) {
        gCapturedNormalizedVi.clear();
        piper.synthesizeClause(qnn, ort, espeak, ".", "libonnxruntime.so", "libonnxruntime.so", "", input, 1.0f);
        return gCapturedNormalizedVi;
    };
    // VietnameseNormalizer.kt owns Vietnamese number/currency/unit/date/time expansion (SSOT).
    // C++ piper_text_vi validates UTF-8, folds ellipses/whitespace, and guards short-clause prosody.
    verify(normOf("  108 đĩa   ngon \n") == "108 đĩa ngon.", "lean_utf8_whitespace_and_short_period");
    verify(normOf("56 món…  bảy món") == "56 món, bảy món.", "lean_utf8_unicode_ellipsis_folded");
    verify(normOf("56 món…  bảy món hôm nay ngon quá") == "56 món, bảy món hôm nay ngon quá", "lean_utf8_long_unicode_ellipsis_folded");
    verify(normOf("một\xFF hai") == "một hai.", "lean_utf8_drops_invalid_byte");
    verify(!va_native::hasSpeakableText("... \t "), "lean_nonspeakable_punctuation_rejected");
    verify(va_native::hasSpeakableText("đĩa"), "lean_utf8_speakable_text_accepted");

    // #TTS-VOICE-1: 2nd-order RBJ High-Shelf Biquad, soft-knee tanh limiter, 65ms lead, 3ms/8ms fades
    {
        using va_native::piper_dsp::Narration;
        using va_native::piper_dsp::normalizeToPcm16;
        static_assert(Narration::kLeadingMs == 45, "kLeadingMs");
        static_assert(Narration::kAttackFadeMs == 4, "kAttackFadeMs");
        static_assert(Narration::kReleaseFadeMs == 16, "kReleaseFadeMs");
        static_assert(Narration::kLength == 1.10f, "kLength");
        static_assert(Narration::kShortClauseLength == 1.15f, "kShortClauseLength");

        constexpr size_t kSamples = 4410; // 200 ms at 22050 Hz
        constexpr double kTwoPi = 6.28318530717958647692;
        std::vector<float> midSine(kSamples);
        std::vector<float> twoTone(kSamples);
        for (size_t i = 0; i < kSamples; ++i) {
            const double t = static_cast<double>(i) / static_cast<double>(Narration::kRate);
            const float lo = 0.25f * static_cast<float>(std::sin(kTwoPi * 1000.0 * t));
            const float hi = 0.25f * static_cast<float>(std::sin(kTwoPi * 5500.0 * t));
            midSine[i] = lo;
            twoTone[i] = lo + hi;
        }

        const auto pcmMid = normalizeToPcm16(midSine.data(), kSamples, '.');
        const auto pcmTwoTone = normalizeToPcm16(twoTone.data(), kSamples, '.');
        const size_t lead = static_cast<size_t>(Narration::kRate * Narration::kLeadingMs / 1000);
        const size_t tail = static_cast<size_t>(Narration::kRate * Narration::kFinalMs / 1000);
        verify(lead == 992 && pcmMid.size() == lead + kSamples + tail && pcmTwoTone.size() == lead + kSamples + tail,
               "tts_voice_1_leading_45ms_and_tail_length");

        bool leadZero = true;
        for (size_t i = 0; i < lead; ++i) {
            if (pcmMid[i] != 0) { leadZero = false; break; }
        }
        bool tailZero = true;
        for (size_t i = lead + kSamples; i < pcmMid.size(); ++i) {
            if (pcmMid[i] != 0) { tailZero = false; break; }
        }
        verify(leadZero && tailZero, "tts_voice_1_leading_silence_and_tail_zeros");
        verify(pcmMid[lead] == 0 && pcmMid[lead + kSamples - 1] == 0, "tts_voice_1_attack_3ms_release_8ms_zero_endpoints");

        auto toneMag = [&](const std::vector<int16_t>& pcm, double freqHz) {
            double cSum = 0.0, sSum = 0.0;
            for (size_t i = lead + 220; i < lead + kSamples - 220; ++i) {
                const double t = static_cast<double>(i - lead) / static_cast<double>(Narration::kRate);
                const double v = static_cast<double>(pcm[i]);
                cSum += v * std::cos(kTwoPi * freqHz * t);
                sSum += v * std::sin(kTwoPi * freqHz * t);
            }
            return std::sqrt(cSum * cSum + sSum * sSum);
        };
        const double midMag = toneMag(pcmTwoTone, 1000.0);
        const double hiMag = toneMag(pcmTwoTone, 5500.0);
        verify(midMag > 1e5 && hiMag > midMag * 0.85, "tts_voice_v4_preserves_5_5khz_air");

        // Soft-knee tanh limiter ceiling <= 0.88f of 32767
        std::vector<float> hotSignal(kSamples);
        for (size_t i = 0; i < kSamples; ++i) {
            const double t = static_cast<double>(i) / static_cast<double>(Narration::kRate);
            hotSignal[i] = 0.10f * static_cast<float>(std::sin(kTwoPi * 1000.0 * t));
        }
        hotSignal[1500] = 3.2f;
        hotSignal[2500] = -3.2f;
        const auto pcmLimited = normalizeToPcm16(hotSignal.data(), kSamples, '.');
        int maxAbs = 0;
        for (int16_t s : pcmLimited) maxAbs = std::max(maxAbs, std::abs(static_cast<int>(s)));
        const int ceilingInt = static_cast<int>(std::round(Narration::kPeakCeiling * 32767.0f));
        verify(maxAbs > 0 && maxAbs <= ceilingInt, "tts_voice_1_tanh_limiter_ceiling_0_88f");

        // Short unpunctuated phrases automatically get trailing '.' without dropping words
        verify(normOf("Cái bàn") == "Cái bàn.", "tts_voice_1_short_2words_auto_period");
        verify(normOf("Đứng yên nào") == "Đứng yên nào.", "tts_voice_1_short_3words_auto_period");
        verify(normOf("Sẵn sàng,") == "Sẵn sàng.", "tts_voice_1_short_comma_to_period");
        const std::string longComma = "Hướng máy về phía trước ngay bây giờ,";
        verify(normOf(longComma) == longComma, "tts_voice_1_long_comma_preserved");

        // End-to-end scale selection: kShortClauseLength (1.15f) vs kLength (1.10f)
        namespace fs = std::filesystem;
        const fs::path tmpRoot = fs::temp_directory_path() / "va_piper_tts_voice1_test";
        const fs::path piperDir = tmpRoot / "piper-vie";
        fs::remove_all(tmpRoot);
        fs::create_directories(piperDir);
        {
            std::ofstream(piperDir / "voice_config.json") << R"({"phoneme_id_map":{"a":[1]," ":[0]}})";
            std::ofstream(piperDir / "piper_onnx_native.onnx") << "stub";
        }
        gEnableMockOrt = true;
        gReturnIpa = "a";
        va_native::PiperTts piperWithOrt;
        piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(), "libonnxruntime.so", "libonnxruntime.so", "", "Cái bàn", 1.0f);
        const float shortScale = gCapturedScales[1];
        piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(), "libonnxruntime.so", "libonnxruntime.so", "", "Hướng máy về phía trước ngay bây giờ.", 1.0f);
        const float normalScale = gCapturedScales[1];

        // Single normalizer path folds ellipsis and preserves pre-normalized Kotlin speech clauses untouched.
        gCapturedNormalizedVi.clear();
        piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(), "libonnxruntime.so", "libonnxruntime.so", "", "50.000 đồng...", 1.0f);
        verify(gCapturedNormalizedVi == "50.000 đồng.", "ssot_folds_short_ellipsis_to_period");
        gCapturedNormalizedVi.clear();
        piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(), "libonnxruntime.so", "libonnxruntime.so", "", "năm mươi nghìn đồng và hai triệu đồng.", 1.0f);
        verify(gCapturedNormalizedVi == "năm mươi nghìn đồng và hai triệu đồng.", "ssot_preserves_normalized_vietnamese_clause");

        const auto render = [&](Fault next) {
            stageCalls.clear();
            fault = next;
            return piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(),
                                                  "libQnnGpu.so", "libQnnCpu.so", "", "Cái bàn", 1.f);
        };
        gReturnIpa = "aŋa";
        verify(render(Fault::None).empty() && stageCalls.empty(), "reject_missing_middle_phoneme_before_inference");
        gReturnIpa = "a";
        const auto mono = render(Fault::None);
        verify(!mono.empty() && stageCalls == std::vector<std::string>{"piper_mono"}, "no_buckets_mono_only");
        const auto stageFiles = [&](const std::string& extension) {
            for (const auto* stem : {"acoustic_128", "duration_128", "flow_256", "vocoder_256"}) {
                std::ofstream(piperDir / (std::string(stem) + extension)) << "fixture";
            }
        };
        stageFiles(".onnx");
        const std::vector<std::string> split{"piper_ac_128", "piper_dur_128", "piper_flow_256", "piper_voc_256"};
        const auto ortPcm = render(Fault::None);
        const auto latent = sampledLatent;
        verify(stageCalls == split && !ortPcm.empty() && ortPcm != mono && !latent.empty(), "split_ort_named_path");
        for (const auto bad : {Fault::IncompleteNames, Fault::InvalidDuration, Fault::ShortFlow, Fault::ShortVocoder}) {
            const auto pcm = render(bad);
            const size_t success = static_cast<size_t>(bad);
            auto expected = std::vector<std::string>(split.begin(), split.begin() + success);
            expected.push_back("piper_mono");
            verify(stageCalls == expected && pcm == mono, "recover_whole_clause_from_bad_split_output");
        }
        stageFiles(".bin");
        mockQnn = true;
        const auto qnnPcm = render(Fault::None);
        verify(stageCalls == split && sampledLatent == latent && qnnPcm == ortPcm, "split_qnn_positional_equivalence");
        verify(render(Fault::ShortFlow) == mono && stageCalls.back() == "piper_mono", "split_qnn_bad_flow_falls_back");
        mockQnn = false;
        fault = Fault::None;
        stageCalls.clear();
        piperWithOrt.synthesizeClause(qnn, ort, espeak, tmpRoot.string(),
                                     "libonnxruntime.so", "libonnxruntime.so", "", "Cái bàn", 1.f);
        verify(stageCalls == std::vector<std::string>{"piper_mono"}, "portable_bypasses_installed_split_graphs");

        // The map is read as one unit. A prefix of a damaged table must never produce speech.
        const auto checkInventory = [&](const std::string& config, const std::string& phonemes) {
            std::ofstream(piperDir / "voice_config.json") << config;
            gReturnIpa = phonemes;
            stageCalls.clear();
            va_native::PiperTts fresh;
            return fresh.synthesizeClause(qnn, ort, espeak, tmpRoot.string(),
                "libonnxruntime.so", "libonnxruntime.so", "", "Hãy thử.", 1.f);
        };
        const std::string valid = R"({"phoneme_id_map":{"^":[1],"_":[0],"$":[2],"a":[3],"\u014b":[4,5],".":[6]}})";
        verify(!checkInventory(valid, "aŋ.").empty(), "escaped_ipa_and_multi_id_phoneme");
        verify(checkInventory(valid, "ŋaɲ").empty() && stageCalls.empty(), "no_partial_voice_for_missing_end");
        verify(checkInventory(valid, "ɲ").empty() && stageCalls.empty(), "do_not_submit_sentinels_alone");
        verify(checkInventory(valid.substr(0, valid.size()-3), "a").empty(), "reject_partial_inventory");
        verify(checkInventory(R"({"phoneme_id_map":{"a":[-1]}})", "a").empty(), "reject_negative_id");
        verify(checkInventory(R"({"phoneme_id_map":{"a":[1],"a":[3]}})", "a").empty(), "reject_duplicate_ipa");
        gEnableMockOrt = false;
        gReturnIpa.clear();
        fs::remove_all(tmpRoot);
        verify(std::abs(shortScale - 1.15f) < 1e-4f && std::abs(normalScale - 1.10f) < 1e-4f,
               "tts_voice_1_short_1_15f_vs_normal_1_10f_scale");
    }
}
