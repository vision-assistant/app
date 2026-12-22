#pragma once

#include <cstdint>
#include <string>

namespace va_native {

struct TtsNormConfig {
    long long kMultiplier = 1000LL;
    long long trMultiplier = 1000000LL;
    long long tyMultiplier = 1000000000LL;
};

uint32_t decodeUtf8Codepoint(const std::string& s, size_t& pos);
bool hasSpeakableText(const std::string& s);
std::string normalizeVietnameseText(const std::string& raw);

}  // namespace va_native
