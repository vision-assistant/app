package com.visionassistant.domain.speech

/** A grouped amount may use either 1.000,50 or 1,000.50. Never round an amount to fit a Long. */
internal object VietnameseMoney {
    private const val AMOUNT =
        """(?:[1-9][0-9]{0,2}(?:\.[0-9]{3})++(?:,[0-9]++)?|[1-9][0-9]{0,2}(?:,[0-9]{3})++(?:\.[0-9]++)?|[0-9]++(?:[.,][0-9]++)?)"""
    private const val DONG = """(?:đồng|vnđ|vnd|đ|₫)"""
    private val prefixed = Regex("""₫\s*(-?$AMOUNT)(?![0-9]|[.,][0-9])""")
    private val amount = Regex(
        """(?<![\p{L}\p{M}0-9.,])(-?$AMOUNT)(?:\s*[-–—]\s*(-?$AMOUNT))?""" +
            """\s*(?:(k|triệu|tr)(?:\s*$DONG)?|(nghìn)\s*$DONG|$DONG)(?![\p{L}\p{M}\p{N}])""",
        RegexOption.IGNORE_CASE,
    )
    private val groups = Regex("""^[1-9][0-9]{0,2}[.,][0-9]{3}(?=[.,]|$)""")

    fun expand(text: String): String {
        val grouped = prefixed.replace(text) { it.groupValues[1] + " ₫" }
        return amount.replace(grouped) { match ->
            val (_, low, high, abbreviation, thousands) = match.groupValues
            val power = when {
                thousands.isNotEmpty() || abbreviation.equals("k", true) -> 3
                abbreviation.isNotEmpty() -> 6
                else -> 0
            }
            val start = value(low, power)
            if (high.isEmpty()) start else "$start đến " + value(high, power)
        }
    }

    private fun value(token: String, power: Int): String {
        val unsigned = token.removePrefix("-")
        val negative = token.startsWith('-')
        val plain = if (groups.containsMatchIn(unsigned)) {
            val separator = unsigned.first { it == '.' || it == ',' }
            unsigned.replace(separator.toString(), "").replace(',', '.')
        } else unsigned.replace(',', '.')
        if (power == 0) return VietnameseNumbers.signedDecimal(plain, negative) + " đồng"

        // Shift the decimal point as text. A failed exact conversion keeps the original scale.
        val fraction = plain.substringAfter('.', "")
        if (fraction.length <= power) {
            val scaled = (plain.substringBefore('.') + fraction.padEnd(power, '0')).toLongOrNull()
            if (scaled != null) return VietnameseNumbers.integer(if (negative) -scaled else scaled) + " đồng"
        }
        val name = if (power == 3) "nghìn" else "triệu"
        return VietnameseNumbers.signedDecimal(plain, negative) + " $name đồng"
    }
}
