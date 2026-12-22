package com.visionassistant.domain.speech

import kotlin.math.abs

/** Cardinal words and digit sequences serve different purposes, especially for amounts and IDs. */
internal object VietnameseNumbers {
    val digitsVi = listOf("không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín")
    private val units = listOf("", "nghìn", "triệu", "tỷ", "nghìn tỷ", "triệu tỷ", "tỷ tỷ")
    private val grouped = Regex("""^[1-9][0-9]{0,2}(?:\.[0-9]{3})++$""")

    fun digits(value: String) = value.map { digitsVi[it - '0'] }.joinToString(" ")

    fun decimal(raw: String): String {
        val unsigned = raw.removePrefix("-")
        val plain = if (grouped.matches(unsigned)) unsigned.replace(".", "") else unsigned.replace(',', '.')
        return signedDecimal(plain, raw.startsWith("-"))
    }

    /** [plain] uses a single decimal point and has no grouping separator. */
    fun signedDecimal(plain: String, negative: Boolean): String {
        val whole = plain.substringBefore('.')
        val fraction = plain.substringAfter('.', "")
        val cardinal = whole.toLongOrNull()?.let(::integer) ?: digits(whole)
        val sign = if (negative) "âm " else ""
        if (fraction.isEmpty()) return sign + cardinal
        val tail = if (fraction.startsWith('0')) digits(fraction) else {
            fraction.toLongOrNull()?.let(::integer) ?: digits(fraction)
        }
        return "$sign$cardinal phẩy $tail"
    }

    fun integer(value: Long): String {
        if (value == 0L) return "không"
        if (value == Long.MIN_VALUE) return "âm " + digits(value.toString().drop(1))
        if (value < 0L) return "âm ${integer(abs(value))}"
        val groups = mutableListOf<Int>()
        var rem = value
        while (rem > 0L) {
            groups.add((rem % 1000L).toInt())
            rem /= 1000L
        }
        val parts = mutableListOf<String>()
        for (i in groups.indices.reversed()) {
            val g = groups[i]
            if (g == 0) continue
            val isHighest = i == groups.lastIndex
            val groupText = readThreeDigitsVi(g, readZeroHundred = !isHighest)
            val unit = units.getOrElse(i) { "" }
            parts.add(if (unit.isNotEmpty()) "$groupText $unit" else groupText)
        }
        return parts.joinToString(" ")
    }

    private fun readThreeDigitsVi(num: Int, readZeroHundred: Boolean): String {
        val h = num / 100
        val t = (num / 10) % 10
        val u = num % 10
        val out = mutableListOf<String>()
        if (h > 0 || readZeroHundred) {
            out.add("${digitsVi[h]} trăm")
        }
        when {
            t == 0 && u > 0 -> {
                if (h > 0 || readZeroHundred) out.add("lẻ")
                out.add(digitsVi[u])
            }
            t == 1 -> {
                out.add("mười")
                when (u) {
                    5 -> out.add("lăm")
                    0 -> Unit
                    else -> out.add(digitsVi[u])
                }
            }
            t >= 2 -> {
                out.add("${digitsVi[t]} mươi")
                when (u) {
                    1 -> out.add("mốt")
                    4 -> out.add("tư")
                    5 -> out.add("lăm")
                    0 -> Unit
                    else -> out.add(digitsVi[u])
                }
            }
        }
        return out.joinToString(" ")
    }
}
