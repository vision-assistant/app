#include "speech/tts/espeak_phonemizer.h"
#include "runtime/utf8_sanitizer.h"

#include <dlfcn.h>
#include <vector>
#include <cstring>

namespace va_native {
namespace {
// eSpeak NG translate.h, ReadClause result. High flags (e.g. dot after a word) are metadata.
// Match the separators used by the Piper phonemizer. Other pauses never become pronounced words.
char separator(int code) {
    constexpr int kClause = 0x40000;
    constexpr int kSentence = 0x80000;
    constexpr int kFalling = 0;
    constexpr int kContinuing = 0x1000;
    constexpr int kQuestion = 0x2000;
    constexpr int kExclamation = 0x3000;
    constexpr int kClauseMask = 0x000fffff;
    switch (code & kClauseMask) {
        case kSentence | kFalling | 40: return '.';
        case kSentence | kQuestion | 40: return '?';
        case kSentence | kExclamation | 45: return '!';
        case kClause | kContinuing | 4:
        case kClause | kContinuing | 20: return ',';
        case kClause | kContinuing | 30: return ';';
        case kClause | kFalling | 30: return ':';
        default: return 0;
    }
}
}  // namespace

bool EspeakPhonemizer::initialize(const std::string& libPath, const std::string& espeakDataDir) {
    std::lock_guard<std::mutex> lock(mu_);
    if (initialized_ && loadedLibPath_ == libPath && loadedDataDir_ == espeakDataDir) {
        return true;
    }
    resetLocked();

    handle_ = libPath.empty() ? nullptr : dlopen(libPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!handle_) {
        handle_ = dlopen("libespeak-ng.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (!handle_) return false;

    auto initFn = reinterpret_cast<InitFn>(dlsym(handle_, "espeak_Initialize"));
    auto voiceFn = reinterpret_cast<SetVoiceFn>(dlsym(handle_, "espeak_SetVoiceByName"));
    textToPhonemesFn_ = reinterpret_cast<TextToPhonemesFn>(dlsym(handle_, "espeak_TextToPhonemes"));
    terminated_ = reinterpret_cast<TerminatedPhonemesFn>(dlsym(handle_, "espeak_TextToPhonemesWithTerminator"));
    terminateFn_ = reinterpret_cast<TerminateFn>(dlsym(handle_, "espeak_Terminate"));

    // The values are part of the eSpeak NG speak_lib.h ABI.
    constexpr int kAudioSynchronous = 2;
    constexpr int kDoNotExitOnMissingData = 0x8000;
    constexpr int kVoiceOk = 0;
    if (!initFn || !voiceFn || (!textToPhonemesFn_ && !terminated_) || !terminateFn_ ||
        initFn(kAudioSynchronous, 0, espeakDataDir.c_str(), kDoNotExitOnMissingData) <= 0) {
        resetLocked();
        return false;
    }
    // Initialisation succeeded and must now be paired with terminate, even on voice failure.
    initialized_ = true;
    if (voiceFn("vi") != kVoiceOk) {
        resetLocked();
        return false;
    }
    loadedLibPath_ = libPath;
    loadedDataDir_ = espeakDataDir;
    return true;
}

std::string EspeakPhonemizer::phonemizeVi(const std::string& utf8Clause) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!initialized_ || (!textToPhonemesFn_ && !terminated_) || utf8Clause.empty()) return "";
    const void* ptr = utf8Clause.c_str();
    std::string acc;
    // Repeated comma tokens between isolated syllables can collapse into repetitions on
    // the Vietnamese voice. Use stronger internal boundaries only within a list of at
    // least three one-word clauses. Never remove a word, change its tone or split the graph.
    constexpr size_t kMinList = 3;
    std::vector<size_t> listCommas;
    while (ptr != nullptr && *static_cast<const char*>(ptr) != '\0') {
        const void* before = ptr;
        int code = 0;
        const char* ipa = terminated_ ? terminated_(&ptr, 1, 2, &code) : textToPhonemesFn_(&ptr, 1, 2);
        // Do not speak an incomplete amount or repeat a clause if the provider stalls.
        if (!ipa || before == ptr) return "";
        if (*ipa) {
            if (!acc.empty()) acc.push_back(' ');
            acc.append(ipa);
            const char punctuation = separator(code);
            const bool oneWord = std::strpbrk(ipa, " \r\t\n") == nullptr;
            if (!oneWord) listCommas.clear();
            if (listCommas.size() + 1 == kMinList) {
                for (size_t i : listCommas) acc[i] = '.';
            } else if (listCommas.size() + 1 > kMinList) {
                acc[listCommas.back()] = '.';
            }
            if (oneWord && punctuation == ',') listCommas.push_back(acc.size());
            else listCommas.clear();
            if (punctuation) acc.push_back(punctuation);
        }
    }
    std::string stripped;
    stripped.reserve(acc.size());
    bool inParens = false;
    for (char ch : acc) {
        if (ch == '(') {
            inParens = true;
            continue;
        }
        if (inParens) {
            if (ch == ')') inParens = false;
            continue;
        }
        stripped.push_back(ch);
    }
    return sanitizeUtf8(stripped);
}

void EspeakPhonemizer::terminate() {
    std::lock_guard<std::mutex> lock(mu_);
    resetLocked();
}

void EspeakPhonemizer::resetLocked() {
    if (initialized_ && terminateFn_) {
        terminateFn_();
    }
    initialized_ = false;
    textToPhonemesFn_ = nullptr;
    terminated_ = nullptr;
    terminateFn_ = nullptr;
    loadedLibPath_.clear();
    loadedDataDir_.clear();
    if (handle_) {
        dlclose(handle_);
        handle_ = nullptr;
    }
}

EspeakPhonemizer::~EspeakPhonemizer() {
    terminate();
}

}  // namespace va_native
