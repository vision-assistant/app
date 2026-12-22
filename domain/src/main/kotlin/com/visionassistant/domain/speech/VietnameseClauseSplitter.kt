package com.visionassistant.domain.speech

/**
 * Deterministic lookahead Vietnamese clause splitter for streaming VLM -> Piper TTS.
 * Preserves decimals (1.5, 3.500), versions/codes (v1.0.0, P.102), times (14:30),
 * and Vietnamese abbreviations/initials (TP. HCM, TS., BS., Q., P., v.v.) across chunk boundaries.
 */
class VietnameseClauseSplitter(
    private val softMaxChars: Int = SpeechAudioPolicy().clauseSoftMaxChars,
    private val lookaheadChars: Int = SpeechAudioPolicy().clauseLookaheadChars,
    private val minClauseChars: Int = SpeechAudioPolicy().clauseMinSplitChars,
    private val adaptiveTwoGear: Boolean = false,
) {
    private val buffer = StringBuilder()
    private var emittedCount = 0

    fun reset() {
        buffer.clear()
        emittedCount = 0
    }

    fun append(chunk: String, isFinal: Boolean = false): List<String> {
        if (chunk.isNotEmpty()) {
            buffer.append(chunk)
        }
        val emitted = mutableListOf<String>()
        while (true) {
            val splitEnd = findNextSplitEnd(isFinal) ?: break
            val clause = buffer.substring(0, splitEnd).trim()
            buffer.delete(0, splitEnd)
            while (buffer.isNotEmpty() && buffer[0].isWhitespace()) {
                buffer.deleteCharAt(0)
            }
            if (clause.isNotEmpty()) {
                emittedCount++
                emitted.add(clause)
            }
        }
        if (isFinal && buffer.isNotEmpty()) {
            val tail = buffer.toString().trim()
            buffer.clear()
            if (tail.isNotEmpty()) {
                emitted.add(tail)
            }
        }
        return emitted
    }

    fun finish(): List<String> = append("", isFinal = true)

    private fun findNextSplitEnd(isFinal: Boolean): Int? {
        val len = buffer.length
        if (len == 0) return null

        for (i in 0 until len) {
            val ch = buffer[i]
            if (ch == '\n') {
                val cand = buffer.substring(0, i).trim()
                return if (cand.isNotEmpty()) i + 1 else continue
            }

            if (ch == '!' || ch == '?') {
                if (!isFinal && i + 1 >= len) return null
                var end = i + 1
                while (end < len && (buffer[end] == '!' || buffer[end] == '?' || buffer[end] == '.')) {
                    end++
                }
                if (!isFinal && end >= len && end - i < 2) return null
                if (!isFinal && end < len && !buffer[end].isWhitespace()) continue
                val candLen = trimmedLength(0, end)
                val minLen = if (adaptiveTwoGear && emittedCount == 0) minOf(minClauseChars, 8) else minClauseChars
                if (isFinal || candLen >= minLen) {
                    return end
                }
                continue
            }

            if (ch == ';') {
                if (!isFinal && i + 1 >= len) return null
                if (!isFinal && i + 1 < len && !buffer[i + 1].isWhitespace()) continue
                val candLen = trimmedLength(0, i + 1)
                val minLen = if (adaptiveTwoGear && emittedCount == 0) minOf(minClauseChars, 8) else minClauseChars
                if (isFinal || candLen >= minLen) return i + 1
                continue
            }

            if (ch == ':') {
                val prevDigit = i > 0 && buffer[i - 1].isDigit()
                if (prevDigit) {
                    if (!isFinal && len - (i + 1) < lookaheadChars) return null
                    if (i + 1 < len && buffer[i + 1].isDigit()) continue
                }
                if (!isFinal && i + 1 >= len) return null
                if (!isFinal && i + 1 < len && !buffer[i + 1].isWhitespace()) continue
                val candLen = trimmedLength(0, i + 1)
                val minLen = if (adaptiveTwoGear && emittedCount == 0) minOf(minClauseChars, 8) else minClauseChars
                if (isFinal || candLen >= minLen) return i + 1
                continue
            }

            if (ch == '.') {
                if (isProtectedPeriod(i, isFinal)) {
                    if (!isFinal && len - (i + 1) < lookaheadChars) return null
                    continue
                }
                if (!isFinal && i + 1 >= len) return null
                var end = i + 1
                while (end < len && buffer[end] == '.') end++
                if (!isFinal && end >= len && len - (i + 1) < lookaheadChars) return null
                if (end < len && !buffer[end].isWhitespace()) continue
                val candLen = trimmedLength(0, end)
                val minLen = if (adaptiveTwoGear && emittedCount == 0) minOf(minClauseChars, 8) else minClauseChars
                if (isFinal || candLen >= minLen) return end
                continue
            }

            if (ch == ',') {
                val prevDigit = i > 0 && buffer[i - 1].isDigit()
                if (prevDigit) {
                    if (!isFinal && len - (i + 1) < lookaheadChars) return null
                    if (i + 1 < len && buffer[i + 1].isDigit()) continue
                }
                if (!isFinal && i + 1 >= len) return null
                if (i + 1 < len && !buffer[i + 1].isWhitespace()) continue
                val candLen = trimmedLength(0, i + 1)
                val gear1Ready = adaptiveTwoGear && emittedCount == 0 && candLen >= minClauseChars
                if (gear1Ready || candLen >= softMaxChars) return i + 1
            }
        }
        if (adaptiveTwoGear && emittedCount == 0 && !isFinal) {
            var words = 0
            var inWord = false
            for (i in 0 until len) {
                val ws = buffer[i].isWhitespace()
                if (!ws && !inWord) {
                    inWord = true
                    words++
                } else if (ws && inWord) {
                    inWord = false
                    if (words >= 6 && trimmedLength(0, i) >= minClauseChars) {
                        return i
                    }
                }
            }
        }
        if (!isFinal && trimmedLength(0, len) >= softMaxChars * 2) {
            var lastSpace = -1
            val searchLimit = minOf(len - 1, softMaxChars * 2)
            for (i in searchLimit downTo minClauseChars) {
                if (buffer[i].isWhitespace() && trimmedLength(0, i) >= minClauseChars) {
                    lastSpace = i
                    break
                }
            }
            if (lastSpace > 0) return lastSpace
        }
        return null
    }

    private fun isProtectedPeriod(dotIdx: Int, isFinal: Boolean): Boolean {
        val prev = if (dotIdx > 0) buffer[dotIdx - 1] else '\u0000'
        val next = if (dotIdx + 1 < buffer.length) buffer[dotIdx + 1] else '\u0000'

        // Ellipsis "..." or dot followed immediately by digit/letter (3.500, 1.5, P.102, v1.0.0, v.v.)
        if (prev == '.' || next == '.') return true
        if (next != '\u0000' && (next.isDigit() || next.isLetter())) return true

        // Digit before '.' could be a decimal/thousands/version number awaiting lookahead
        if (prev.isDigit()) {
            if (!isFinal && buffer.length - (dotIdx + 1) < lookaheadChars) return true
            if (next.isDigit()) return true
        }

        // Extract preceding word token before '.'
        var tokenStart = dotIdx
        while (tokenStart > 0 && (buffer[tokenStart - 1].isLetterOrDigit() || buffer[tokenStart - 1] == '.')) {
            tokenStart--
        }
        val token = buffer.substring(tokenStart, dotIdx)
        val lower = token.lowercase()
        if (lower in PROTECTED_ABBREVIATIONS) {
            // Protected title/place/unit abbreviations like "TP. HCM", "TS. Nguyễn", "BS. Trần", "P. 102", "v.v."
            return true
        }
        // Single uppercase letter initial like "A. B."
        if (token.length == 1 && token[0].isUpperCase()) {
            return true
        }
        return false
    }

    private fun trimmedLength(start: Int, end: Int): Int {
        var s = start
        var e = end
        while (s < e && buffer[s].isWhitespace()) s++
        while (e > s && buffer[e - 1].isWhitespace()) e--
        return e - s
    }

    companion object {
        private val PROTECTED_ABBREVIATIONS = setOf(
            "tp", "q", "p", "tx", "tt", "ts", "bs", "gs", "pgs", "ths",
            "ks", "cn", "stt", "vd", "v.v", "tnhh", "cp", "mr", "mrs", "dr", "v",
        )

        fun split(
            text: String,
            softMaxChars: Int = SpeechAudioPolicy().clauseSoftMaxChars,
            lookaheadChars: Int = SpeechAudioPolicy().clauseLookaheadChars,
            minClauseChars: Int = SpeechAudioPolicy().clauseMinSplitChars,
        ): List<String> = VietnameseClauseSplitter(
            softMaxChars = softMaxChars,
            lookaheadChars = lookaheadChars,
            minClauseChars = minClauseChars,
        ).append(text, isFinal = true)
    }
}
