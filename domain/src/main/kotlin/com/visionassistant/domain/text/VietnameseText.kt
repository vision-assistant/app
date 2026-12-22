package com.visionassistant.domain.text

import java.text.Normalizer

object VietnameseText {
    fun stripDiacriticsVi(input: String): String {
        val norm = Normalizer.normalize(input.lowercase().trim(), Normalizer.Form.NFD)
        return norm.replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .replace('đ', 'd')
            .replace(Regex("""\s+"""), " ")
    }
}
