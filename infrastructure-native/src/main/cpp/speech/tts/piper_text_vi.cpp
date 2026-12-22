#include "speech/tts/piper_text_vi.h"
#include "runtime/utf8_sanitizer.h"

#include <cctype>
#include <cstddef>
#include <cstdint>
#include <string>

namespace va_native {

uint32_t decodeUtf8Codepoint(const std::string& s, size_t& pos) {
    if (pos >= s.size()) return 0;
    const unsigned char b0 = static_cast<unsigned char>(s[pos]);
    if (b0 < 0x80u) {
        ++pos;
        return b0;
    }
    auto isCont = [&](size_t idx) -> bool {
        return idx < s.size() && (static_cast<unsigned char>(s[idx]) & 0xC0u) == 0x80u;
    };
    if ((b0 & 0xE0u) == 0xC0u && pos + 1 < s.size() && isCont(pos + 1)) {
        const uint32_t cp = ((b0 & 0x1Fu) << 6) | (static_cast<unsigned char>(s[pos + 1]) & 0x3Fu);
        pos += 2;
        return cp;
    }
    if ((b0 & 0xF0u) == 0xE0u && pos + 2 < s.size() && isCont(pos + 1) && isCont(pos + 2)) {
        const uint32_t cp = ((b0 & 0x0Fu) << 12) |
                            ((static_cast<unsigned char>(s[pos + 1]) & 0x3Fu) << 6) |
                            (static_cast<unsigned char>(s[pos + 2]) & 0x3Fu);
        pos += 3;
        return cp;
    }
    if ((b0 & 0xF8u) == 0xF0u && pos + 3 < s.size() &&
        isCont(pos + 1) && isCont(pos + 2) && isCont(pos + 3)) {
        const uint32_t cp = ((b0 & 0x07u) << 18) |
                            ((static_cast<unsigned char>(s[pos + 1]) & 0x3Fu) << 12) |
                            ((static_cast<unsigned char>(s[pos + 2]) & 0x3Fu) << 6) |
                            (static_cast<unsigned char>(s[pos + 3]) & 0x3Fu);
        pos += 4;
        return cp;
    }
    ++pos;
    return 0xFFFDu;
}

bool hasSpeakableText(const std::string& text) {
    size_t pos = 0;
    while (pos < text.size()) {
        const uint32_t cp = decodeUtf8Codepoint(text, pos);
        if ((cp >= '0' && cp <= '9') ||
            (cp >= 'a' && cp <= 'z') ||
            (cp >= 'A' && cp <= 'Z')) {
            return true;
        }
        if (cp >= 0x00C0u && cp <= 0x1FFFu && cp != 0x00D7u && cp != 0x00F7u) {
            return true;
        }
        if (cp >= 0x2C00u && cp != 0x3000u && cp != 0xFFFDu) {
            return true;
        }
    }
    return false;
}

std::string normalizeVietnameseText(const std::string& raw) {
    // VietnameseNormalizer.kt handles Vietnamese number/currency/unit/date/time expansion.
    // C++ performs UTF-8 sanitization and ellipsis/whitespace folding before phonemization.
    std::string text = sanitizeUtf8(raw);
    size_t pos = 0;
    while ((pos = text.find("...", pos)) != std::string::npos) {
        text.replace(pos, 3, ", ");
        pos += 2;
    }
    pos = 0;
    while ((pos = text.find("\xe2\x80\xa6", pos)) != std::string::npos) {
        text.replace(pos, 3, ", ");
        pos += 2;
    }
    std::string collapsed;
    collapsed.reserve(text.size());
    bool lastSpace = true;
    for (unsigned char c : text) {
        if (std::isspace(c) != 0) {
            if (!lastSpace) {
                collapsed.push_back(' ');
                lastSpace = true;
            }
        } else {
            collapsed.push_back(static_cast<char>(c));
            lastSpace = false;
        }
    }
    while (!collapsed.empty() && collapsed.back() == ' ') {
        collapsed.pop_back();
    }
    return collapsed;
}

}  // namespace va_native
