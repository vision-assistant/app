#include "runtime/utf8_sanitizer.h"

namespace va_native {

std::string utf16ToUtf8(const uint16_t* text, size_t length) {
    std::string result;
    if (!text) return result;
    result.reserve(length);
    for (size_t i = 0; i < length; ++i) {
        uint32_t cp = text[i];
        if (cp >= 0xd800 && cp < 0xdc00 && i + 1 < length && text[i + 1] >= 0xdc00 && text[i + 1] <= 0xdfff) {
            cp = 0x10000 + ((cp - 0xd800) << 10) + (text[++i] - 0xdc00);
        } else if (cp == 0 || (cp >= 0xd800 && cp <= 0xdfff)) {
            cp = 0xfffd; // Do not truncate a user question at an embedded NUL.
        }
        if (cp <= 0x7f) {
            result.push_back(static_cast<char>(cp));
            continue;
        }
        const int tail = cp <= 0x7ff ? 1 : cp <= 0xffff ? 2 : 3;
        const unsigned lead = tail == 1 ? 0xc0 : tail == 2 ? 0xe0 : 0xf0;
        result.push_back(static_cast<char>(lead | (cp >> (6 * tail))));
        for (int shift = (tail - 1) * 6; shift >= 0; shift -= 6) {
            result.push_back(static_cast<char>(0x80 | ((cp >> shift) & 63)));
        }
    }
    return result;
}


namespace {

bool isCont(unsigned char b) {
    return (b & 0xC0u) == 0x80u;
}

size_t expectedSeqLen(unsigned char b0) {
    if (b0 < 0x80u) return 1;
    if (b0 >= 0xC2u && b0 <= 0xDFu) return 2;
    if (b0 >= 0xE0u && b0 <= 0xEFu) return 3;
    if (b0 >= 0xF0u && b0 <= 0xF4u) return 4;
    return 0;
}

bool isValidSeq(const unsigned char* p, size_t len) {
    if (len == 1) return p[0] < 0x80u;
    if (len == 2) return p[0] >= 0xC2u && p[0] <= 0xDFu && isCont(p[1]);
    if (len == 3) {
        if (!isCont(p[1]) || !isCont(p[2])) return false;
        if (p[0] == 0xE0u && p[1] < 0xA0u) return false;
        if (p[0] == 0xEDu && p[1] >= 0xA0u) return false;
        return p[0] >= 0xE0u && p[0] <= 0xEFu;
    }
    if (len == 4) {
        if (!isCont(p[1]) || !isCont(p[2]) || !isCont(p[3])) return false;
        if (p[0] == 0xF0u && p[1] < 0x90u) return false;
        if (p[0] == 0xF4u && p[1] >= 0x90u) return false;
        return p[0] >= 0xF0u && p[0] <= 0xF4u;
    }
    return false;
}

bool isValidPrefix(const unsigned char* p, size_t avail, size_t expectedLen) {
    if (avail == 0 || avail >= expectedLen) return false;
    for (size_t i = 1; i < avail; ++i) {
        if (!isCont(p[i])) return false;
    }
    if (avail >= 2) {
        if (expectedLen == 3) {
            if (p[0] == 0xE0u && p[1] < 0xA0u) return false;
            if (p[0] == 0xEDu && p[1] >= 0xA0u) return false;
        } else if (expectedLen == 4) {
            if (p[0] == 0xF0u && p[1] < 0x90u) return false;
            if (p[0] == 0xF4u && p[1] >= 0x90u) return false;
        }
    }
    return true;
}

void appendCesu8CodeUnit(std::string& out, uint16_t unit) {
    out.push_back(static_cast<char>(0xE0u | ((unit >> 12) & 0x0Fu)));
    out.push_back(static_cast<char>(0x80u | ((unit >> 6) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | (unit & 0x3Fu)));
}

}  // namespace

std::string sanitizeUtf8(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    size_t i = 0;
    const size_t n = raw.size();
    while (i < n) {
        const auto* p = reinterpret_cast<const unsigned char*>(raw.data() + i);
        const size_t seqLen = expectedSeqLen(p[0]);
        if (seqLen > 0 && i + seqLen <= n && isValidSeq(p, seqLen)) {
            out.append(raw, i, seqLen);
            i += seqLen;
        } else {
            ++i;
        }
    }
    return out;
}

std::string extractCompleteUtf8Prefix(std::string& carryBuffer) {
    std::string out;
    out.reserve(carryBuffer.size());
    size_t i = 0;
    const size_t n = carryBuffer.size();
    while (i < n) {
        const auto* p = reinterpret_cast<const unsigned char*>(carryBuffer.data() + i);
        const size_t seqLen = expectedSeqLen(p[0]);
        if (seqLen == 0) {
            ++i;
            continue;
        }
        if (i + seqLen <= n) {
            if (isValidSeq(p, seqLen)) {
                out.append(carryBuffer, i, seqLen);
                i += seqLen;
            } else {
                ++i;
            }
        } else {
            if (isValidPrefix(p, n - i, seqLen)) {
                carryBuffer = carryBuffer.substr(i);
                return out;
            }
            ++i;
        }
    }
    carryBuffer.clear();
    return out;
}

std::string utf8ToModifiedUtf8(const std::string& utf8) {
    std::string out;
    out.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        const auto* p = reinterpret_cast<const unsigned char*>(utf8.data() + i);
        if (p[0] == 0x00u) {
            out.push_back(static_cast<char>(0xC0u));
            out.push_back(static_cast<char>(0x80u));
            ++i;
            continue;
        }
        const size_t seqLen = expectedSeqLen(p[0]);
        if (seqLen == 0 || i + seqLen > n || !isValidSeq(p, seqLen)) {
            ++i;
            continue;
        }
        if (seqLen < 4) {
            out.append(utf8, i, seqLen);
        } else {
            const uint32_t cp = (static_cast<uint32_t>(p[0] & 0x07u) << 18) |
                                (static_cast<uint32_t>(p[1] & 0x3Fu) << 12) |
                                (static_cast<uint32_t>(p[2] & 0x3Fu) << 6) |
                                static_cast<uint32_t>(p[3] & 0x3Fu);
            const uint32_t adj = cp - 0x10000u;
            const uint16_t hi = static_cast<uint16_t>(0xD800u + (adj >> 10));
            const uint16_t lo = static_cast<uint16_t>(0xDC00u + (adj & 0x3FFu));
            appendCesu8CodeUnit(out, hi);
            appendCesu8CodeUnit(out, lo);
        }
        i += seqLen;
    }
    return out;
}

}  // namespace va_native
