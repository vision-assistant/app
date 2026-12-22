package com.visionassistant.domain.finder

import com.visionassistant.domain.text.VietnameseText
import java.text.Normalizer

/** Lexical matching only. Never claim to recognise a colour, owner or spatial relation. */
class TargetQueryParser(entries: List<CocoEntry>) {
    private data class Phrase(val text: String, val words: Int, val item: CocoEntry)
    private data class Hit(val start: Int, val wordCount: Int, val match: TargetLexiconMatch)
    private val punctuation = Regex("""[\p{P}\s]+""")
    private val prefix = Regex("""^(?:(?:(?:tôi|mình) (?:đang |muốn |cần )?|(?:xin |hãy |cần ))?(?:tìm kiếm|tìm|kiếm)(?: giúp tôi| cho tôi)? |giúp tôi |cho tôi )""")
    private val plainPrefix = Regex("""^(?:(?:(?:toi|minh) (?:dang |muon |can )?|(?:xin |hay |can ))?(?:tim kiem|tim|kiem)(?: giup toi| cho toi)? |giup toi |cho toi )""")
    private val quantity = Regex("""^(?:một|mot) """)
    private val article = Regex("""^(?:cái|chiếc|quả|con|quyển|cuốn|cai|chiec|qua|quyen|cuon) """)
    private val negative = Regex("""^(?:toi |minh |xin |hay )?(?:dung|khong|cho|huy) (?:tim|kiem|theo doi)(?: |$)""")
    private val separator = Regex("""(?:[,;/+&\n]+|\s+(?:hay|hoặc|hoac|và|va|lẫn|với)\s+)""")
    private fun tokens(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)
        .lowercase().replace(punctuation, " ").trim()

    private val phrases = entries.flatMap { entry ->
        (entry.synonymsVi + entry.primaryVi + entry.enLabel).map(::tokens)
            .filter(String::isNotBlank).distinct().map { Phrase(it, it.count { c -> c == ' ' } + 1, entry) }
    }
    private val index = phrases.groupBy { it.text }
    private val plain = phrases.filter { it.text.length >= 3 }.groupBy { VietnameseText.stripDiacriticsVi(it.text) }
    private val shortNames = phrases.filter { it.text.length < 3 && VietnameseText.stripDiacriticsVi(it.text) != it.text }
        .groupBy { VietnameseText.stripDiacriticsVi(it.text) }
    private val longest = phrases.maxOfOrNull { it.words } ?: 0

    private fun find(words: List<String>): Hit? {
        // First noun wins. Within it prefer "ghế dài" over "ghế", "ô tô" over "ô".
        for (start in words.indices) {
            for (length in minOf(words.size - start, longest) downTo 1) {
                val raw = words.subList(start, start + length).joinToString(" ")
                val matches = index[raw] ?: if (raw == VietnameseText.stripDiacriticsVi(raw)) plain[raw] else null
                if (matches.isNullOrEmpty()) continue
                val entry = matches.map { it.item }.distinctBy { it.classId }.singleOrNull() ?: return null
                return Hit(start, length, TargetLexiconMatch(entry.classId, entry.primaryVi, entry.enLabel, raw))
            }
        }
        return null
    }

    fun resolveQuery(rawQueryVi: String): TargetLexiconMatch? = find(tokens(rawQueryVi).split(' '))?.match

    /**
     * A lexical hit does not imply consent to track. Never silently pick the first of two requests.
     * Preserve relational modifiers ("cốc trên bàn ăn") for the separate confirmation step.
     */
    private fun queryWords(raw: String): List<String> {
        val body = tokens(raw).replaceFirst(prefix, "").replaceFirst(plainPrefix, "").replaceFirst(quantity, "")
        // A classifier can be part of a registered noun, e.g. "quả bóng".
        val start = body.replaceFirst(article, "")
        if (start == body) return body.split(' ')
        val bare = start.split(' ')
        val head = find(bare)
        if (head?.start == 0) return bare
        val original = body.split(' ')
        return if (find(original)?.start == 0) original else bare
    }

    fun isNegativeCommand(raw: String): Boolean =
        negative.containsMatchIn(VietnameseText.stripDiacriticsVi(tokens(raw)))

    fun requiresOneTarget(raw: String): Boolean = isNegativeCommand(raw) || hasMultipleTargets(raw)

    private fun hasMultipleTargets(raw: String): Boolean {
        val parts = Normalizer.normalize(raw, Normalizer.Form.NFC).lowercase().split(separator)
        val named = parts.mapNotNull { find(queryWords(it))?.match?.classId }.distinct()
        if (named.size > 1) return true
        // Adjacent nouns are two targets. A preposition or adjective starts a modifier instead.
        val words = queryWords(raw)
        val first = find(words) ?: return false
        val next = find(words.drop(first.start + first.wordCount)) ?: return false
        return next.start == 0 && next.match.classId != first.match.classId
    }

    fun request(raw: String): FinderRequest {
        val query = raw.trim()
        if (query.none(Char::isLetter)) return FinderRequest.Empty
        if (isNegativeCommand(query)) return FinderRequest.Negated
        if (hasMultipleTargets(query)) return FinderRequest.Multiple
        return when (val result = parse(query)) {
            is TargetParseResult.ExactSupported -> FinderRequest.Track(result.match)
            is TargetParseResult.ShortNameRequiresConfirm -> FinderRequest.Confirm(result.match)
            is TargetParseResult.ModifiedRequiresConfirm -> FinderRequest.Confirm(result.match, result.strippedModifiersVi)
            is TargetParseResult.Unsupported -> FinderRequest.Scan(query)
        }
    }

    fun parse(rawQueryVi: String): TargetParseResult {
        val words = queryWords(rawQueryVi)
        val hit = find(words) ?: run {
            // A short unaccented input is a suggestion only when the entire noun has one candidate.
            val short = words.singleOrNull() ?: return TargetParseResult.Unsupported(rawQueryVi.trim())
            val item = shortNames[short]?.map { it.item }?.distinctBy { it.classId }?.singleOrNull()
            return if (item == null) TargetParseResult.Unsupported(rawQueryVi.trim())
            else TargetParseResult.ShortNameRequiresConfirm(
                TargetLexiconMatch(item.classId, item.primaryVi, item.enLabel, short))
        }
        val rest = (words.take(hit.start) + words.drop(hit.start + hit.wordCount)).joinToString(" ")
        return if (rest.isEmpty()) TargetParseResult.ExactSupported(hit.match)
        else TargetParseResult.ModifiedRequiresConfirm(hit.match, rest, rawQueryVi.trim())
    }
}
