package com.visionassistant.domain.speech

import com.visionassistant.domain.speech.VietnameseNumbers.digitsVi
import com.visionassistant.domain.speech.VietnameseNumbers.integer
import java.text.Normalizer

internal object VietnameseValues {
    private val spaces = Regex("""\s+""")
    private val signCodeRegex = Regex(
        """(?:(?<!\p{L})((?i:biển(?:\s+báo)?)\s+))?\b([PRWIS])\.(\d{2,4})([a-zA-Z]?)\b""",
    )
    private val dateFullRegex = Regex("""(?<![\d\p{L}])(?:(?i:ngày)\s+)?(\d{1,2})[/-](\d{1,2})[/-](\d{4})(?!\d)""")
    private val phoneIntlRegex = Regex("""(?<![\d\p{L}])\+84(?:[\s.-]?\d){8,10}(?!\d)""")
    private val phoneGroupedRegex = Regex("""(?<![\d.,])0\d{1,3}(?:[\s.-]\d{3,4}){1,2}(?!\d)""")
    private val phonePlainRegex = Regex("""(?<![\d.,])0\d{8,10}(?!\d)""")
    private val hotlineRegex = Regex("""(?<![\d.,])(?:1800|1900)(?:[\s.-]?\d){4,6}(?![\d.,])""")
    private val emergencyRegex = Regex("""(?<![\d.,])(?:113|114|115)(?![\d.,\p{L}])""")
    private val labelAbbrevRules = listOf(
        Regex("""(?i)\bHSD\s*:?\s*(?=\d|ngày)""") to "hạn sử dụng ",
        Regex("""(?i)\bNSX\s*:?\s*(?=\d|ngày)""") to "ngày sản xuất ",
        Regex("""\bHDSD\b""") to "hướng dẫn sử dụng",
        Regex("""\bSĐK\b""") to "số đăng ký",
    )
    private val dosagePerUnit = Regex(
        """(?i)\b(viên|gói|ống|chai|lọ|hộp|giọt|nhát|liều|thìa|muỗng|lần|ngày|giờ|tuần|tháng|suất|người|chiếc|cái|tờ|trang)\s*/\s*(lần|ngày|đêm|buổi|bữa|tuần|tháng|năm|giờ|phút|người|hộp|vỉ|chai|lọ)\b""",
    )
    private const val CLOCK = """(?:[01]?[0-9]|2[0-3])(?::|\s*[hH]\s*)[0-5][0-9](?::[0-5][0-9])?"""
    private val clock = Regex(
        """(?<![\p{L}0-9:/])(?:(?i:(từ|lúc|đến))\s+)?($CLOCK)(?:\s*[-–—]\s*($CLOCK))?(?![0-9:]|\p{L})""",
    )
    private val clockSeparator = Regex("""\s*[hH:]\s*""")

    fun expand(raw: String): String = expandPrepared(surface(raw))

    fun expandPrepared(canonical: String): String {
        val withLabels = labelAbbrevRules.fold(canonical) { acc, (rx, rep) -> rx.replace(acc, rep) }
            .let { dosagePerUnit.replace(it, "$1 một $2") }
        if (withLabels.none { it in '0'..'9' || it == '%' }) return withLabels.replace(spaces, " ").trim()
        return withLabels
            .let(::normalizeSignCodes)
            .let(VietnameseMoney::expand)
            .let(::normalizeDatesAndTimes)
            .let(VietnameseMeasures::expandUnits)
            .let(::normalizePhoneNumbers)
            .let(VietnameseMeasures::expandStandaloneValues)
            .replace("%", " phần trăm ")
            .replace(spaces, " ").trim()
    }

    fun surface(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        return buildString(nfc.length) {
            for (c in nfc) {
                when {
                    c.isWhitespace() || c == '\u200b' -> if (isNotEmpty() && last() != ' ') append(' ')
                    c == '−' -> append('-')
                    c.isDigit() -> append(c.digitToInt())
                    c == '\u00ad' || c.category == CharCategory.FORMAT -> continue
                    else -> append(c)
                }
            }
        }.trimEnd()
    }

    private fun normalizeSignCodes(input: String): String =
        signCodeRegex.replace(input) { m ->
            val existingPrefix = m.groupValues[1]
            val prefix = m.groupValues[2].uppercase()
            val spokenDigits = m.groupValues[3].map { ch -> digitsVi[ch - '0'] }.joinToString(" ")
            val suffix = m.groupValues[4]
            val tail = if (suffix.isNotEmpty()) " ${suffix.lowercase()}" else ""
            if (existingPrefix.isNotEmpty()) "$existingPrefix$prefix $spokenDigits$tail"
            else "biển $prefix $spokenDigits$tail"
        }

    private fun normalizeDatesAndTimes(input: String): String {
        val dated = dateFullRegex.replace(input) { m ->
            val d = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val y = m.groupValues[3].toLongOrNull()
            if (d != null && mo != null && y != null && d in 1..31 && mo in 1..12) {
                "ngày ${integer(d.toLong())} tháng ${integer(mo.toLong())} năm ${integer(y)}"
            } else {
                m.value
            }
        }
        return clock.replace(dated) { match ->
            val (prefix, start, end) = match.destructured
            if (prefix.isEmpty() && end.isEmpty() && !start.contains('h', ignoreCase = true) &&
                start.count { it == ':' } == 1 && start.substringBefore(':').length == 1
            ) {
                return@replace match.value
            }
            val lead = when {
                prefix.isNotEmpty() -> "$prefix "
                end.isNotEmpty() -> "từ "
                else -> ""
            }
            val first = lead + clockValue(start)
            if (end.isEmpty()) first else "$first đến " + clockValue(end)
        }
    }

    private fun clockValue(raw: String): String {
        val parts = raw.split(clockSeparator).map { it.toLong() }
        return buildString {
            append(integer(parts[0])).append(" giờ")
            if (parts[1] != 0L || parts.size == 3) append(' ').append(integer(parts[1])).append(" phút")
            if (parts.size == 3) append(' ').append(integer(parts[2])).append(" giây")
        }
    }

    private fun speakDigitsGroupedVi(raw: String): String {
        val out = StringBuilder()
        var inGroup = false
        var needComma = false
        for (ch in raw) {
            if (ch in '0'..'9') {
                if (needComma && out.isNotEmpty()) {
                    out.append(", ")
                    needComma = false
                } else if (inGroup) {
                    out.append(' ')
                }
                out.append(digitsVi[ch - '0'])
                inGroup = true
            } else if (ch == ' ' || ch == '\t' || ch == '.' || ch == '-') {
                if (inGroup) {
                    needComma = true
                    inGroup = false
                }
            }
        }
        return out.toString()
    }

    private fun normalizePhoneNumbers(raw: String): String {
        var text = phoneIntlRegex.replace(raw) { m ->
            "cộng tám bốn ${speakDigitsGroupedVi(m.value.removePrefix("+84"))}"
        }
        text = phoneGroupedRegex.replace(text) { m ->
            if (m.value.count { it in '0'..'9' } < 8) m.value else speakDigitsGroupedVi(m.value)
        }
        text = phonePlainRegex.replace(text) { m -> speakDigitsGroupedVi(m.value) }
        text = hotlineRegex.replace(text) { m -> speakDigitsGroupedVi(m.value) }
        return emergencyRegex.replace(text) { m -> speakDigitsGroupedVi(m.value) }
    }
}
