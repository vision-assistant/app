package com.visionassistant.domain.speech

import com.visionassistant.domain.speech.VietnameseNumbers.digitsVi
import kotlin.math.abs

object VietnameseNormalizer {
    // Only the spoken representation changes. OCR, question text and UI labels stay verbatim.
    private val spokenSubstitutes = mapOf(
        "camera" to "ca mê ra", "micrô" to "mi crô", "mic" to "mích",
        "sofa" to "sô pha", "talkback" to "trình đọc màn hình",
        "wi-fi" to "oai phai", "wifi" to "oai phai",
        "mb" to "mê ga bai", "gb" to "ghi ga bai",
        "android" to "an đờ roi", "internet" to "in tơ nét",
        "bluetooth" to "bờ lu tút", "pdf" to "pê đê ép",
    )
    private val loanWords = Regex(
        """(?<![\p{L}\p{M}\p{N}_])(?:${spokenSubstitutes.keys.joinToString("|") { Regex.escape(it) }})(?![\p{L}\p{M}\p{N}_])""",
        RegexOption.IGNORE_CASE,
    )
    private val spokenHeading = Regex("""(?i)(hàng thứ|mục thứ) ([1-6])(?![\p{L}\d])""")
    // A bare two-syllable heading is a poor utterance for the bundled voice. Preserve the
    // instruction in the same inference, without touching decimals, prose or the visible label.
    private val numberedStep = Regex("""(?i)(^|[.!?]\s+)bước\s+([1-9])\.(?=\s+[\p{L}\p{N}])""")
    private val clauseEnd = Regex("""(?<=[.!?;:])\s+""")
    private val wordPattern = Regex("""\S+""")
    private val weakBreak = Regex("""\s+(?=(?:và|rồi|nếu|hoặc|nhưng|để|sau đó|khi)\s)""", RegexOption.IGNORE_CASE)
    private val numberWords = (digitsVi + arrayOf("mười", "mươi", "trăm", "nghìn", "triệu", "tỷ", "lẻ", "mốt", "tư", "lăm")).toSet()
    private val pairs = setOf("bên trái", "bên phải", "phía trước", "phía sau", "giữ yên", "đứng yên", "chụp lại", "nghe lại")

    fun expandNumbersAndCurrencyVi(rawText: String): String = VietnameseValues.expand(rawText)

    fun readCurrencyAmountVi(amount: Long): String {
        if (amount <= 0L) return "không đồng"
        return "${readNonNegativeLongVi(amount)} đồng"
    }

    fun readNonNegativeLongVi(value: Long): String = VietnameseNumbers.integer(value)

    // Prefer an audible pause inside a long sentence over a one-word tail or a split amount.
    private fun boundary(text: String, start: Int, limit: Int): Int {
        val window = text.substring(start, minOf(text.length.toLong(), start.toLong() + 2L * limit).toInt())
        val words = wordPattern.findAll(window).toList()
        val breaks = words.zipWithNext().filter { (word, after) ->
            if (word.range.last + 1 > limit) return@filter false
            val left = word.value.lowercase()
            val right = after.value.trimEnd('.', ',', '?', '!', ':', ';').lowercase()
            !(left in numberWords && (right in numberWords || right == "đồng" || right == "tờ")) &&
                "$left $right" !in pairs && left != "không"
        }.map { (word, _) -> word.range.last + 1 }
        if (breaks.isNotEmpty()) {
            val target = if (text.length - start >= 2L * limit) limit else (text.length - start) / 2
            val central = breaks.filter { it >= limit / 3 && text.length - start - it > limit / 5 }
            val connectors = weakBreak.findAll(window).map { it.range.first }.toSet()
            fun nearest(points: List<Int>) = points.minByOrNull { abs(it - target) }
            val cut = nearest(central.filter { window[it - 1] == ',' })
                ?: nearest(central.filter { it in connectors }) ?: nearest(central) ?: nearest(breaks)
            if (cut != null) return start + cut
        }
        val inside = window.lastIndexOf(' ', limit)
        if (inside > 0) return start + inside
        return start + if (window[limit].isLowSurrogate()) limit - 1 else limit
    }

    fun normalizeClauseForSpeech(rawText: String): String = formatHeadingsAndTerms(expandNumbersAndCurrencyVi(rawText))

    private fun formatHeadingsAndTerms(text: String): String {
        val words = loanWords.replace(text) {
            spokenSubstitutes[it.value.lowercase()] ?: it.value
        }
        val clean = spokenHeading.replace(words) {
            val position = it.groupValues[2].toInt()
            it.groupValues[1] + " " + if (position == 1) "nhất" else digitsVi[position]
        }
        return numberedStep.replace(clean) {
            it.groupValues[1] + "Bước " + digitsVi[it.groupValues[2].toInt()] + ","
        }
    }

    fun splitIntoClauses(rawText: String, maxClauseChars: Int = SpeechAudioPolicy().clauseSoftMaxChars): List<String> =
        segment(rawText.lineSequence().map(::normalizeClauseForSpeech), maxClauseChars)

    /** Both direct text readers and PCM backends consume the same instructions.
     * Preserve the written clause for a text reader. Only Piper needs spelled-out digits and OCR casing.
     */
    data class SpeechPhrase(val text: String, val piperInput: String)

    fun prepareSpeech(
        rawText: String,
        maxClauseChars: Int = SpeechAudioPolicy().clauseSoftMaxChars,
    ): List<SpeechPhrase> {
        require(maxClauseChars >= 2)
        return buildList {
            for (block in SpeechLayout.blocks(rawText)) {
                val values = VietnameseValues.expandPrepared(SpeechLayout.prepare(block))
                for (clause in formatHeadingsAndTerms(values).split(clauseEnd)) {
                    val input = SpeechLayout.render(clause)
                    if (input.isEmpty()) continue
                    if (input.length <= maxClauseChars && !clauseEnd.containsMatchIn(input)) {
                        if (input.any(Char::isLetterOrDigit)) add(SpeechPhrase(clause, input))
                    } else {
                        // OCR can expand a single numeric field into several phrases or uncover a missing space.
                        // Give both readers the new boundaries so neither drops nor repeats the original field.
                        for (part in segment(sequenceOf(input), maxClauseChars)) {
                            if (part.any(Char::isLetterOrDigit)) add(SpeechPhrase(part, part))
                        }
                    }
                }
            }
        }
    }

    private fun segment(lines: Sequence<String>, maxClauseChars: Int): List<String> {
        require(maxClauseChars >= 2)
        val result = mutableListOf<String>()
        for (joined in lines) {
            for (sentence in joined.split(clauseEnd)) {
                var start = 0
                while (start < sentence.length) {
                    val end = if (sentence.length - start <= maxClauseChars) sentence.length
                        else boundary(sentence, start, maxClauseChars)
                    sentence.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(result::add)
                    start = end
                    while (start < sentence.length && sentence[start].isWhitespace()) start++
                }
            }
        }
        return result
    }
}
