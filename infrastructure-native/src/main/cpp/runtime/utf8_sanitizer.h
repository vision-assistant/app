#pragma once

#include <string>
#include <cstdint>
#include <cstddef>

namespace va_native {

// JNI exposes UTF-16 code units. Models and eSpeak expect standard, zero-terminated UTF-8.
std::string utf16ToUtf8(const uint16_t* text, size_t length);


/**
 * RFC-3629 strict UTF-8 sanitizer: drops invalid bytes, overlongs, surrogates, and > U+10FFFF.
 */
std::string sanitizeUtf8(const std::string& raw);

/**
 * Extracts the maximal complete valid UTF-8 prefix from carryBuffer while retaining
 * up to 3 trailing bytes that form a valid incomplete lead/continuation sequence.
 */
std::string extractCompleteUtf8Prefix(std::string& carryBuffer);

/**
 * Converts UTF-8 to ART CheckJNI-safe Modified UTF-8:
 * - U+0000 -> 0xC0 0x80
 * - 4-byte UTF-8 (U+10000..U+10FFFF) -> CESU-8 UTF-16 surrogate pair (6 bytes)
 */
std::string utf8ToModifiedUtf8(const std::string& utf8);

}  // namespace va_native
