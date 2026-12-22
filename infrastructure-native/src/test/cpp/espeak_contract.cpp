// Host-only, deterministic ABI failures. No actual voice or sound card is needed.
#include "speech/tts/espeak_phonemizer.h"
#include <cstring>
#include <iostream>
#include <stdexcept>
#include <string>

namespace {
enum class Mode { ok, init, voice, missing, stalled, partial, punct };
Mode mode = Mode::ok;
int opens = 0;
int closes = 0;
int starts = 0;
int stops = 0;
int choices = 0;
int calls = 0;
void check(bool ok, const char* what) {
    if (!ok) throw std::runtime_error(what);
}
int initialize(int output, int, const char*, int options) {
    check(output == 2 && (options & 0x8000) != 0, "init flags");
    ++starts;
    return mode == Mode::init ? -1 : 22050;
}
int setVoice(const char* name) {
    ++choices;
    check(std::strcmp(name, "vi") == 0, "wrong language");
    return mode == Mode::voice ? 2 : 0;
}
int terminateVoice() { ++stops; return 0; }
const char* say(const void** cursor, int encoding, int format) {
    check(encoding == 1 && format == 2, "encoding");
    check(++calls < 30, "unbounded iteration");
    if (mode == Mode::stalled) return "never";
    auto p = static_cast<const char*>(*cursor);
    if (*p == 'a') { *cursor = p + 1; return "(vi)one"; }
    *cursor = nullptr;
    return mode == Mode::partial ? nullptr : "two";
}
const char* sayWithTerminator(const void** cursor, int encoding, int format, int* code) {
    check(++calls < 64 && encoding == 1 && format == 2, "terminated encoding");
    const auto* p = static_cast<const char*>(*cursor);
    *cursor = *(p+1) ? p+1 : nullptr;
    switch (*p) {
        case 'a': *code = 0x41014; return "(vi)one";
        case 'b': *code = 0x82028; return "two";
        case 'c': *code = 0x480028; return "three";
        case 'd': *code = 0x41014; return "more words";
        case 'e': *code = 0x4101e; return "semi";
        case 'f': *code = 0x8302d; return "end";
        case 'g': *code = 0x4001e; return "colon";
        case 'h': *code = 0x41004; return "brief";
        case 'i': *code = 0; return "unknown";
        default: return nullptr;
    }
}
void record(const char* scenario) {
    std::cout << scenario << "\t" << opens << "\t" << closes << "\t" << starts << "\t"
              << choices << "\t" << stops << "\t" << calls << "\tok\n";
}
}
void* shim_open(const char*, int) { ++opens; return &opens; }
int shim_close(void*) { ++closes; return 0; }
void* shim_sym(void*, const char* symbol) {
    const std::string name(symbol);
    if (name == "espeak_Initialize") return reinterpret_cast<void*>(initialize);
    if (name == "espeak_SetVoiceByName") return reinterpret_cast<void*>(setVoice);
    if (name == "espeak_Terminate") return reinterpret_cast<void*>(terminateVoice);
    if (mode == Mode::punct && name == "espeak_TextToPhonemesWithTerminator")
        return reinterpret_cast<void*>(sayWithTerminator);
    if (mode != Mode::missing && name == "espeak_TextToPhonemes") return reinterpret_cast<void*>(say);
    return nullptr;
}
int main() {
    va_native::EspeakPhonemizer e;
    const auto init = [&]{ return e.initialize("same-lib", "data"); };
    mode = Mode::missing;
    check(!init() && closes == 1 && starts == 0, "symbol");
    record("missing_symbol");
    mode = Mode::init;
    check(!init() && stops == 0 && choices == 0 && closes == 2, "failed init");
    record("missing_data");
    mode = Mode::voice;
    check(!init() && e.phonemizeVi("ab").empty() && calls == 0 && stops == 1 && closes == 3, "voice rejected");
    record("voice_not_selected");
    mode = Mode::ok;
    check(init() && init() && choices == 2 && e.phonemizeVi("ab") == "one two", "retry");
    record("retry_and_reuse");
    mode = Mode::stalled;
    check(e.phonemizeVi("ab").empty(), "stalled");
    record("cursor_stalled");
    mode = Mode::partial;
    check(e.phonemizeVi("ab").empty(), "partial speech");
    record("second_clause_failed");
    mode = Mode::voice;
    check(!e.initialize("same-lib", "changed") && stops == 3 && opens == closes, "changed data");
    record("different_data_voice_failed");
    e.terminate();
    e.terminate();
    check(stops == 3 && opens == closes && e.phonemizeVi("ab").empty(), "idempotent");
    record("idempotent_release");
    mode = Mode::punct;
    check(init(), "terminator table");
    check(e.phonemizeVi("ab") == "one, two?", "question");
    check(e.phonemizeVi("eghf") == "semi; colon: brief, end!", "boundaries");
    check(e.phonemizeVi("ci") == "three. unknown", "flagged dot, unknown");
    check(e.phonemizeVi("ax").empty(), "fail closed on partial data");
    record("terminator_flags");
    check(e.phonemizeVi("aaaac") == "one. one. one. one. three.", "single-word list");
    check(e.phonemizeVi("dac") == "more words, one, three.", "unrelated phrase");
    check(e.phonemizeVi("aadaab") == "one, one, more words, one. one. two?", "list restarts");
    e.terminate();
    check(stops == 4 && opens == closes, "terminated release");
    record("list_boundaries");
}
