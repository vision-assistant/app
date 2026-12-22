#pragma once

#include <mutex>
#include <string>

namespace va_native {

/**
 * In-process libespeak-ng dynamic binder (SELinux W^X safe — zero fork()/execv()).
 */
class EspeakPhonemizer {
public:
    EspeakPhonemizer() = default;
    EspeakPhonemizer(const EspeakPhonemizer&) = delete;
    EspeakPhonemizer& operator=(const EspeakPhonemizer&) = delete;
    ~EspeakPhonemizer();

    bool initialize(const std::string& libPath, const std::string& espeakDataDir);
    std::string phonemizeVi(const std::string& utf8Clause);
    void terminate();

private:
    void resetLocked();
    using InitFn = int (*)(int, int, const char*, int);
    using SetVoiceFn = int (*)(const char*);
    using TextToPhonemesFn = const char* (*)(const void**, int, int);
    using TerminatedPhonemesFn = const char* (*)(const void**, int, int, int*);
    using TerminateFn = int (*)();

    std::mutex mu_;
    void* handle_ = nullptr;
    TextToPhonemesFn textToPhonemesFn_ = nullptr;
    TerminatedPhonemesFn terminated_ = nullptr;
    TerminateFn terminateFn_ = nullptr;
    bool initialized_ = false;
    std::string loadedLibPath_;
    std::string loadedDataDir_;
};

}  // namespace va_native
