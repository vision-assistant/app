package com.visionassistant.domain.speech

import com.visionassistant.domain.speech.VietnameseNumbers.decimal

internal object VietnameseMeasures {
    private const val NUMBER = """-?(?:[1-9][0-9]{0,2}(?:\.[0-9]{3})++|[0-9]++(?:[.,][0-9]++)?)"""
    private const val UNIT = """(?:%|°\s*C|độ\s*C|[kh]m\s*/\s*h|[ckm]?m[²³]?|mg|ml|mb|gb|kg|g|lít|l)"""
    private val measurement = Regex(
        """(?<![\p{L}0-9.,])($NUMBER)(?:\s*(?:[-–—]|đến)\s*($NUMBER))?(\s*)($UNIT)""" +
            """(?:\s*/\s*(?:($NUMBER)\s*)?(s|h|ml|kg|l))?(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE,
    )
    private val plainRange = Regex("""(?<![\p{L}0-9.,-])($NUMBER)\s*[-–—]\s*($NUMBER)(?![\p{L}0-9-]|[.,][0-9])""")
    private val ratio = Regex("""(?<![\p{L}0-9.,/])([0-9]++[.,][0-9]++)\s*/\s*($NUMBER)(?![0-9/])""")
    private val slashNumber = Regex("""(?<![0-9/])([0-9]{1,4}(?:/[0-9]{1,4})++)(?![0-9/])""")
    private val thousands = Regex("""(?<![\p{L}0-9.,])([1-9][0-9]{0,2}(?:\.[0-9]{3})++)(?![\p{L}0-9]|[.,][0-9])""")
    private val decimalNumber = Regex("""(?<![\p{L}0-9.,])(-?[0-9]++[,.][0-9]++)(?![\p{L}0-9]|[.,][0-9])""")
    private val spaces = Regex("""\s+""")

    private val unitMapVi = mapOf(
        "mg" to "mi li gam",
        "ml" to "mi li lít",
        "mb" to "mê ga bai",
        "gb" to "ghi ga bai",
        "kg" to "ki lô gam",
        "km" to "ki lô mét",
        "cm" to "xăng ti mét",
        "mm" to "mi li mét",
        "g" to "gam",
        "m" to "mét",
        "l" to "lít",
        "lít" to "lít",
        "km/h" to "ki lô mét trên giờ",
        "hm/h" to "ki lô mét trên giờ",
        "s" to "giây",
        "h" to "giờ",
        "%" to "phần trăm",
    )

    private fun unit(raw: String): String {
        val key = raw.lowercase().replace(spaces, "")
        return when {
            key == "°c" || key == "độc" -> "độ xê"
            key.endsWith('²') -> unit(key.dropLast(1)) + " vuông"
            key.endsWith('³') -> unit(key.dropLast(1)) + " khối"
            else -> unitMapVi[key] ?: raw
        }
    }

    fun expandUnits(text: String): String = measurement.replace(text) { match ->
        val (start, end, space, base, divisor, denominator) = match.destructured
        // Compact uppercase labels such as 5G and 3M are often identifiers.
        if (space.isEmpty() && (base == "G" || base == "M")) return@replace match.value
        buildString {
            append(decimal(start))
            if (end.isNotEmpty()) append(" đến ").append(decimal(end))
            append(' ').append(unit(base))
            if (denominator.isNotEmpty()) {
                append(" trên ")
                if (divisor.isNotEmpty()) append(decimal(divisor)).append(' ')
                append(unit(denominator))
            }
        }
    }

    fun expandStandaloneValues(input: String): String {
        var text = plainRange.replace(input) { match ->
            decimal(match.groupValues[1]) + " đến " + decimal(match.groupValues[2])
        }
        text = ratio.replace(text) { match ->
            decimal(match.groupValues[1]) + " trên " + decimal(match.groupValues[2])
        }
        text = slashNumber.replace(text) { match ->
            match.value.split('/').joinToString(" xuyệt ") { decimal(it) }
        }
        text = thousands.replace(text) { decimal(it.value) }
        return decimalNumber.replace(text) { decimal(it.value) }
    }
}
