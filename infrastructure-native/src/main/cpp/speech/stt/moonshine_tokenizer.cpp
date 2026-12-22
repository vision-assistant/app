#include "speech/stt/moonshine_tokenizer.h"
#include "runtime/utf8_sanitizer.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iterator>

namespace va_native {

namespace {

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
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    if (pos + 4 > s.size()) return false;
                    uint32_t u = static_cast<uint32_t>(std::strtoul(s.substr(pos, 4).c_str(), nullptr, 16));
                    pos += 4;
                    if (u >= 0xD800u && u <= 0xDBFFu && pos + 6 <= s.size() && s[pos] == '\\' && s[pos + 1] == 'u') {
                        const uint32_t lo = static_cast<uint32_t>(std::strtoul(s.substr(pos + 2, 4).c_str(), nullptr, 16));
                        if (lo >= 0xDC00u && lo <= 0xDFFFu) {
                            pos += 6;
                            u = 0x10000u + (((u - 0xD800u) << 10) | (lo - 0xDC00u));
                        }
                    }
                    appendCodepointUtf8(out, u);
                    break;
                }
                default: out.push_back(esc); break;
            }
        } else {
            out.push_back(ch);
        }
    }
    return false;
}

bool parseJsonInt64(const std::string& s, size_t& pos, int64_t& val) {
    skipWs(s, pos);
    if (pos >= s.size()) return false;
    char* endPtr = nullptr;
    val = std::strtoll(s.c_str() + pos, &endPtr, 10);
    if (endPtr == s.c_str() + pos) return false;
    pos = static_cast<size_t>(endPtr - s.c_str());
    return true;
}

}  // namespace

void MoonshineTokenizer::populateBiasTokens() {
    static const char* const kDomainWords[] = {
        "tìm", "tiền", "tờ", "biển", "đọc", "chữ", "mô", "tả", "cảnh",
        "chai", "ghế", "bàn", "cửa", "xe", "người", "đồng", "nghìn", "trăm",
        "mươi", "túi", "ví", "sách", "điện", "thoại", "cốc", "nước", "thuốc",
        "chìa", "khóa", "kính", "giày", "mũ", "hộp", "cấm", "rẽ", "trái", "phải"
    };
    for (const auto& kv : vocab_) {
        std::string piece = kv.second;
        size_t p = 0;
        while ((p = piece.find("\xe2\x96\x81", p)) != std::string::npos) {
            piece.replace(p, 3, "");
        }
        if (piece.empty()) continue;
        for (const char* w : kDomainWords) {
            if (piece == w) {
                domainBiasTokens_.push_back(kv.first);
                break;
            }
        }
    }
}

void MoonshineTokenizer::load(const std::string& sttDir) {
    if (!vocab_.empty() && loadedVocabDir_ == sttDir) return;
    vocab_.clear();
    domainBiasTokens_.clear();
    loadedVocabDir_ = sttDir;
    namespace fs = std::filesystem;
    const fs::path root(sttDir);

    const fs::path tsvPath = root / "vocab.tsv";
    if (fs::exists(tsvPath)) {
        std::ifstream f(tsvPath);
        int64_t id = 0;
        std::string piece;
        while (f >> id >> piece) vocab_[id] = piece;
        if (!vocab_.empty()) {
            populateBiasTokens();
            return;
        }
    }

    const fs::path tokJsonPath = root / "tokenizer.json";
    if (!fs::exists(tokJsonPath)) return;
    std::ifstream jf(tokJsonPath, std::ios::binary);
    if (!jf) return;
    const std::string raw((std::istreambuf_iterator<char>(jf)), std::istreambuf_iterator<char>());

    size_t pos = raw.find("\"vocab\"");
    if (pos == std::string::npos) return;
    pos = raw.find(':', pos + 7);
    if (pos == std::string::npos) return;
    ++pos;
    skipWs(raw, pos);
    if (pos >= raw.size()) return;

    if (raw[pos] == '{') {
        ++pos;
        while (pos < raw.size()) {
            skipWs(raw, pos);
            if (pos < raw.size() && raw[pos] == '}') break;
            if (pos < raw.size() && raw[pos] == ',') { ++pos; continue; }
            std::string piece;
            if (!parseJsonString(raw, pos, piece)) break;
            skipWs(raw, pos);
            if (pos >= raw.size() || raw[pos] != ':') break;
            ++pos;
            int64_t id = -1;
            if (!parseJsonInt64(raw, pos, id)) break;
            vocab_[id] = std::move(piece);
        }
    } else if (raw[pos] == '[') {
        ++pos;
        int64_t idx = 0;
        while (pos < raw.size()) {
            skipWs(raw, pos);
            if (pos >= raw.size() || raw[pos] == ']') break;
            if (raw[pos] == ',') { ++pos; continue; }
            if (raw[pos] == '[') {
                ++pos;
                skipWs(raw, pos);
                std::string piece;
                if (parseJsonString(raw, pos, piece)) vocab_[idx++] = std::move(piece);
                const size_t closeArr = raw.find(']', pos);
                if (closeArr == std::string::npos) break;
                pos = closeArr + 1;
            } else {
                ++pos;
            }
        }
    }
    populateBiasTokens();
}

std::string MoonshineTokenizer::detokenize(const std::vector<int64_t>& tokens, int64_t bosId, int64_t eosId) const {
    std::string text;
    for (int64_t tid : tokens) {
        if (tid == bosId || tid == eosId) continue;
        auto it = vocab_.find(tid);
        if (it == vocab_.end()) continue;
        std::string piece = it->second;
        if (piece.size() == 6 && piece[0] == '<' && piece[1] == '0' && piece[2] == 'x' && piece[5] == '>') {
            auto hexNib = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return c - 'a' + 10;
                if (c >= 'A' && c <= 'F') return c - 'A' + 10;
                return -1;
            };
            const int hi = hexNib(piece[3]);
            const int lo = hexNib(piece[4]);
            if (hi >= 0 && lo >= 0) {
                text.push_back(static_cast<char>((hi << 4) | lo));
                continue;
            }
        }
        size_t pos = 0;
        while ((pos = piece.find("\xe2\x96\x81", pos)) != std::string::npos) {
            piece.replace(pos, 3, " ");
            pos += 1;
        }
        text += piece;
    }
    text = sanitizeUtf8(text);
    const size_t a = text.find_first_not_of(" \t\r\n");
    if (a == std::string::npos) return "";
    const size_t b = text.find_last_not_of(" \t\r\n");
    return text.substr(a, b - a + 1);
}

int64_t selectNextMoonshineToken(
    std::vector<float>& logits,
    const std::vector<int64_t>& genTokens,
    const std::vector<int64_t>& domainBiasTokens,
    int64_t bosId,
    double& outStepLogProb
) {
    outStepLogProb = -10.0;
    if (logits.empty()) return 0;

    // Compute raw log-softmax normalizer BEFORE penalties for accurate mean_logprob gating
    float rawMax = logits[0];
    for (size_t v = 1; v < logits.size(); ++v) {
        if (std::isfinite(logits[v]) && logits[v] > rawMax) rawMax = logits[v];
    }
    double expSum = 0.0;
    for (float l : logits) {
        if (std::isfinite(l)) {
            expSum += std::exp(static_cast<double>(l - rawMax));
        }
    }
    const double rawLogZ = static_cast<double>(rawMax) + std::log(std::max(expSum, 1e-12));
    const std::vector<float> rawLogitsCopy = logits;

    // 1. Shallow Contextual Logit Biasing (disabled: 0.0f baseline alignment)
    constexpr float kContextBias = 0.0f;
    if (kContextBias != 0.0f) {
        for (int64_t tid : domainBiasTokens) {
            if (tid >= 0 && static_cast<size_t>(tid) < logits.size()) {
                logits[static_cast<size_t>(tid)] += kContextBias;
            }
        }
    }

    // 2. Repetition penalty (disabled: 1.0f baseline alignment)
    constexpr float kRepetitionPenalty = 1.0f;
    if (kRepetitionPenalty > 1.0f) {
        std::vector<uint8_t> seen(logits.size(), 0);
        for (int64_t prevId : genTokens) {
            if (prevId == bosId || prevId < 0 || static_cast<size_t>(prevId) >= logits.size()) continue;
            if (seen[static_cast<size_t>(prevId)]) continue;
            seen[static_cast<size_t>(prevId)] = 1;
            float& val = logits[static_cast<size_t>(prevId)];
            val = (val > 0.0f) ? (val / kRepetitionPenalty) : (val * kRepetitionPenalty);
        }
    }

    // 3. No-repeat n-gram blocking (disabled: 0 baseline alignment)
    constexpr size_t kNoRepeatNgramSize = 0;
    if (kNoRepeatNgramSize >= 2 && genTokens.size() >= kNoRepeatNgramSize - 1) {
        const size_t prefixLen = kNoRepeatNgramSize - 1;
        const size_t tailStart = genTokens.size() - prefixLen;
        for (size_t i = 0; i + prefixLen < genTokens.size(); ++i) {
            bool match = true;
            for (size_t j = 0; j < prefixLen; ++j) {
                if (genTokens[i + j] != genTokens[tailStart + j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                const int64_t banned = genTokens[i + prefixLen];
                if (banned >= 0 && static_cast<size_t>(banned) < logits.size()) {
                    logits[static_cast<size_t>(banned)] = -1e9f;
                }
            }
        }
    }

    size_t bestTok = 0;
    float bestVal = logits[0];
    for (size_t v = 1; v < logits.size(); ++v) {
        if (logits[v] > bestVal) {
            bestVal = logits[v];
            bestTok = v;
        }
    }
    outStepLogProb = static_cast<double>(rawLogitsCopy[bestTok]) - rawLogZ;
    return static_cast<int64_t>(bestTok);
}

}  // namespace va_native
