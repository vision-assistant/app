#pragma once

#include "runtime/utf8_sanitizer.h"

#include <algorithm>
#include <cstddef>
#include <functional>
#include <string>
#include <vector>

namespace va_native {

// A callback is append-only. A final string cannot retract text that Piper has
// already spoken. Keep just the ambiguous suffix until it diverges or ends.
// No history-wide deduplication: repeated rows, headers and prices are valid.
class VlmTextStream {
public:
    using Sink = std::function<bool(const std::string&)>;

    bool append(const std::string& piece, const Sink& sink) {
        carry_ += piece;
        const auto ready = extractCompleteUtf8Prefix(carry_);
        if (ready.empty()) return true;
        const auto offset = text_.size();
        text_.append(ready);
        for (size_t i = offset; i < text_.size(); ++i) observe(i);
        return sendTo(matches_.empty() ? text_.size() : matches_.front().start, sink);
    }

    // Some runtimes only return full_text or omit its suffix from callbacks.
    // Never replay an already delivered prefix or switch to a different answer.
    bool finish(const char* fullText, bool atLimit, const Sink& sink) {
        if (fullText) {
            const auto full = sanitizeUtf8(fullText);
            if (full.size() > text_.size() && full.compare(0, text_.size(), text_) == 0) {
                carry_.clear();
                if (!append(full.substr(text_.size()), sink)) return false;
            }
        }
        for (const auto& match : matches_) {
            if (!isLoop(match, atLimit)) continue;
            text_.resize(match.start);
            suppressed_ = true;
            break;
        }
        return sendTo(text_.size(), sink);
    }

    bool emitted() const { return sent_ != 0; }
    bool suppressed() const { return suppressed_; }
    const std::string& text() const { return text_; }

private:
    struct Match { size_t start, period; };
    // Bound the search per new word. A repeated unit has to occur at least
    // three times within the 224-token OCR budget.
    static constexpr size_t kMaxPeriodBytes = 512;
    static constexpr size_t kMinPeriodBytes = 3;
    std::vector<Match> matches_;
    std::string text_, carry_;
    size_t sent_ = 0;
    bool suppressed_ = false;

    static bool separator(char c) {
        return static_cast<unsigned char>(c) <= ' ' || c == '.' || c == '!' ||
               c == '?' || c == ',' || c == ';' || c == ':';
    }

    bool wordStart(size_t i) const {
        return (i == 0 || separator(text_[i - 1])) && !separator(text_[i]);
    }

    void observe(size_t i) {
        matches_.erase(std::remove_if(matches_.begin(), matches_.end(), [&](Match m) {
            return text_[i] != text_[i - m.period];
        }), matches_.end());
        if (!wordStart(i)) return;
        for (size_t p = kMinPeriodBytes; p <= std::min(i, kMaxPeriodBytes); ++p) {
            if (text_[i - p] == text_[i] && wordStart(i - p)) {
                matches_.push_back({i, p});
            }
        }
    }

    bool isLoop(Match m, bool atLimit) const {
        const auto first = m.start - m.period;
        size_t end = m.start;
        while (end > first && separator(text_[end - 1])) --end;
        // Numbers alone (account codes, columns of zeroes) are not evidence.
        bool letters = false, digits = false;
        for (size_t i = first; i < end; ++i) {
            const auto c = static_cast<unsigned char>(text_[i]);
            letters |= c >= 128 || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
            digits |= c >= '0' && c <= '9';
        }
        if (!letters) return false;
        const size_t copies = m.period < 10 ? 5 : (digits && !atLimit ? 4 : 3);
        return text_.size() - first >= (copies - 1) * m.period + (end - first);
    }

    bool sendTo(size_t end, const Sink& sink) {
        if (end <= sent_) return true;
        if (sink && !sink(text_.substr(sent_, end - sent_))) return false;
        sent_ = end;
        return true;
    }
};

}  // namespace va_native
