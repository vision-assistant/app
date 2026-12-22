#include "speech/tts/piper_phonemes.h"
#include "speech/tts/piper_text_vi.h"

#include <charconv>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string_view>

namespace va_native::piper {
namespace {
namespace fs = std::filesystem;
using Inventory = std::map<std::string, std::vector<int64_t>>;

void appendCodepointUtf8(std::string& out, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FFu) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0x10FFFFu) {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

void skipWs(const std::string& s, size_t& pos) {
    while (pos < s.size() && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) ++pos;
}

bool unicodeUnit(const std::string& raw, size_t pos, uint32_t& unit) {
    if (pos + 4 > raw.size()) return false;
    const auto* start = raw.data() + pos;
    const auto number = std::from_chars(start, start + 4, unit, 16);
    return number.ec == std::errc{} && number.ptr == start + 4;
}

bool parseJsonString(const std::string& s, size_t& pos, std::string& out) {
    out.clear();
    if (pos >= s.size() || s[pos] != '"') return false;
    ++pos;
    while (pos < s.size()) {
        const char ch = s[pos++];
        if (ch == '"') return true;
        if (ch == '\\' && pos < s.size()) {
            const char esc = s[pos++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    uint32_t u = 0;
                    if (!unicodeUnit(s, pos, u)) return false;
                    pos += 4;
                    if (u >= 0xD800u && u <= 0xDBFFu) {
                        uint32_t low = 0;
                        if (s.compare(pos, 2, "\\u") != 0 || !unicodeUnit(s, pos + 2, low) ||
                            low < 0xDC00u || low > 0xDFFFu) return false;
                        pos += 6;
                        u = 0x10000u + (((u - 0xD800u) << 10) | (low - 0xDC00u));
                    } else if (u >= 0xDC00u && u <= 0xDFFFu) return false;
                    appendCodepointUtf8(out, u);
                    break;
                }
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                default: return false;
            }
        } else {
            out.push_back(ch);
        }
    }
    return false;
}

bool take(const std::string& raw, size_t& pos, char expected) {
    skipWs(raw, pos);
    if (pos == raw.size() || raw[pos] != expected) return false;
    ++pos;
    return true;
}

Inventory readJson(const fs::path& source) {
    std::ifstream file(source, std::ios::binary);
    if (!file) return {};
    const std::string raw((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    constexpr std::string_view key = "\"phoneme_id_map\"";
    size_t pos = raw.find(key);
    if (pos == std::string::npos) return {};
    pos += key.size();
    if (!take(raw, pos, ':') || !take(raw, pos, '{')) return {};
    Inventory result;
    do {
        std::string symbol;
        skipWs(raw, pos);
        if (!parseJsonString(raw, pos, symbol) || symbol.empty() ||
            !take(raw, pos, ':') || !take(raw, pos, '[')) return {};
        std::vector<int64_t> ids;
        do {
            skipWs(raw, pos);
            int64_t value = 0;
            const auto number = std::from_chars(raw.data() + pos, raw.data() + raw.size(), value);
            if (number.ec != std::errc{} || value < 0) return {};
            pos = static_cast<size_t>(number.ptr - raw.data());
            ids.push_back(value);
        } while (take(raw, pos, ','));
        if (!take(raw, pos, ']') || !result.emplace(symbol, std::move(ids)).second) return {};
    } while (take(raw, pos, ','));
    if (!take(raw, pos, '}')) return {};
    return result;
}

Inventory readTsv(const fs::path& source) {
    std::ifstream file(source);
    std::string line;
    Inventory result;
    while (std::getline(file, line)) {
        if (line.empty() || line == "\r") continue;
        const auto tab = line.find('\t');
        if (tab == std::string::npos || tab == 0) return {};
        std::istringstream row(line.substr(tab + 1));
        std::vector<int64_t> ids;
        while (row >> std::ws && !row.eof()) {
            int64_t id = 0;
            if (!(row >> id) || id < 0) return {};
            ids.push_back(id);
        }
        if (ids.empty() || !result.emplace(line.substr(0, tab), std::move(ids)).second) return {};
    }
    return result;
}

Inventory readInventory(const fs::path& root) {
    auto table = readTsv(root / "phoneme_map.tsv");
    if (!table.empty()) return table;
    for (const auto& directory : {root, root / "ort", root / "ort-onnx", root / "tier3_ort", root / "qnn-dlc"}) {
        if (!fs::is_directory(directory)) continue;
        if (fs::is_regular_file(directory / "voice_config.json")) return readJson(directory / "voice_config.json");
        for (const auto& entry : fs::directory_iterator(directory)) {
            if (entry.is_regular_file() && entry.path().extension() == ".json" &&
                entry.path().stem().extension() == ".onnx") return readJson(entry.path());
        }
        table = readJson(directory / "config.json");
        if (!table.empty()) return table;
    }
    return {};
}
}  // namespace

bool PhonemeInventory::load(const std::string& directory) {
    if (!symbols_.empty() && directory_ == directory) return true;
    auto next = readInventory(directory);
    if (next.empty()) return false;
    symbols_ = std::move(next);
    directory_ = directory;
    return true;
}

std::vector<int64_t> PhonemeInventory::encode(const std::string& ipa) const {
    std::vector<int64_t> ids;
    const auto append = [&](const std::string& symbol) {
        const auto found = symbols_.find(symbol);
        if (found == symbols_.end()) return false;
        ids.insert(ids.end(), found->second.begin(), found->second.end());
        return true;
    };
    append("^");
    append("_");
    const size_t prefix = ids.size();
    for (size_t next = 0; next < ipa.size();) {
        const size_t start = next;
        const auto codePoint = decodeUtf8Codepoint(ipa, next);
        if (codePoint == '\r' || codePoint == '\n') continue;
        // A dropped tone or consonant can change the meaning of an entire Vietnamese syllable.
        if (!append(ipa.substr(start, next - start))) return {};
        append("_");
    }
    if (ids.size() == prefix) return {};
    append("$");
    return ids;
}

}  // namespace va_native::piper
