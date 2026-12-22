package com.visionassistant.domain.speech

import java.text.Normalizer

/** Structure of OCR, answers and labels before and after quantity expansion.
 * All transformations apply solely to speech. Never feed this back into prompts or on-screen text.
 */
internal object SpeechLayout {
    private val spaces = Regex("""\s+""")
    private val timeRange = Regex("""[0-9]{1,2}[:hH][0-9]{2}\s*[-–—]\s*[0-9]{1,2}[:hH][0-9]{2}""")
    private val endsAtTime = Regex("""[0-9]{1,2}[:hH][0-9]{2}$""")
    private val identifier = Regex("""(?<![\p{L}0-9.])([A-Z]{1,8}[-/]?[0-9]++(?:[-/][A-Z0-9]++)*+)(?![\p{L}0-9])""")
    private val codeRuns = Regex("""[A-Z]+|[0-9]+|[-/]""")
    private val operator = Regex("""(?<=[0-9])\s*([+=×÷])\s*(?=[0-9])""")
    private val digits = Regex("""[0-9]+""")
    private val word = Regex("""\p{L}+""")
    private val tone = Regex("[\u0300\u0301\u0303\u0309\u0323]")
    private val syllable = Regex(
        """(?:ngh|ng|ch|gh|gi|kh|nh|ph|qu|th|tr|[bcdđghklmnpqrstvx])?[aăâeêioôơuưy]{1,3}(?:ch|nh|ng|[ckmnpt])?""",
    )
    private val layoutMarks = Regex("""[\p{So}\p{Sk}\p{Cs}\p{Pi}\p{Pf}*_#\uFE0E\uFE0F]""")
    private val gaps = Regex("""\s+([,.!?:;])""")
    private val pause = Regex("""\.{2,}""")
    private val runOn = Regex("""([!?])(?=\p{L})""")

    /** Keep a short heading, time range and day together when they occupy adjacent lines. */
    fun blocks(raw: String): Sequence<String> = sequence {
        var pending = ""
        for (source in raw.lineSequence()) {
            val line = VietnameseValues.surface(source)
            if (line.isEmpty()) continue
            pending = when {
                pending.isEmpty() -> line
                timeRange.containsMatchIn(line) && heading(pending) -> pending.trimEnd(':') + " " + line
                endsAtTime.containsMatchIn(pending) && line.first().isLetter() && line.count { it == ' ' } < 4 ->
                    pending + " " + line.replaceFirstChar { it.lowercase() }
                else -> {
                    yield(pending)
                    line
                }
            }
        }
        if (pending.isNotEmpty()) yield(pending)
    }

    private fun heading(line: String) =
        line.count { it == ' ' } < 5 && !line.last().isDigit() && line.last() !in ".!?"

    fun prepare(block: String): String {
        val separated = block.replace('•', ',').replace('·', ',').replace('|', ',').replace("…", "...")
        if (separated.none(Char::isDigit)) return separated
        val expression = operator.replace(separated) {
            when (it.groupValues[1]) {
                "+" -> " cộng "
                "=" -> " bằng "
                "×" -> " nhân "
                else -> " chia "
            }
        }
        return identifier.replace(expression) { code ->
            codeRuns.findAll(code.value).joinToString(" ") { run ->
                when (run.value) {
                    "-" -> "gạch nối"
                    "/" -> "gạch chéo"
                    else -> if (run.value[0].isDigit()) VietnameseNumbers.digits(run.value) else run.value
                }
            }
        }
    }

    /** Expand residual integers before splitting, so newly spoken words count towards the limit. */
    fun render(expanded: String): String {
        val numbers = digits.replace(expanded) { match ->
            val token = match.value
            val attached = expanded.getOrNull(match.range.first - 1)?.isLetter() == true ||
                expanded.getOrNull(match.range.last + 1)?.isLetter() == true
            val cardinal = if (attached || token.startsWith("0")) null else token.toLongOrNull()
            val spoken = cardinal?.let(VietnameseNumbers::integer) ?: VietnameseNumbers.digits(token)
            if (attached) " $spoken " else spoken
        }
        val words = word.replace(numbers) { caseForSpeech(it.value) }
        val spaced = layoutMarks.replace(words, " ")
        val punctuated = pause.replace(gaps.replace(spaced, "$1"), ". ")
        return runOn.replace(punctuated, "$1 ").replace(spaces, " ").trim(' ', ',')
    }

    // Test syllable shape on a copy without tone marks, then return the original vowels and tones.
    private fun caseForSpeech(token: String): String {
        if (token.length == 1 || token.none(Char::isUpperCase)) return token
        val lower = token.lowercase()
        val bare = tone.replace(Normalizer.normalize(lower, Normalizer.Form.NFD), "")
        if (syllable.matches(Normalizer.normalize(bare, Normalizer.Form.NFC))) {
            return if (token[0].isUpperCase() && token.drop(1).all(Char::isLowerCase)) token else lower
        }
        return if (token.all { it in 'A'..'Z' }) token.toList().joinToString(" ") else token
    }
}
