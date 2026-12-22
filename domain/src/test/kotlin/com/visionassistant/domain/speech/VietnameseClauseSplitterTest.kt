package com.visionassistant.domain.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VietnameseClauseSplitterTest {
    @Test
    fun preservesNumbersAbbreviationsVersionsAndCodesAcrossChunkBoundaries() {
        val text = "Giá 3.500 đồng và 1.5 kg tại TP. HCM. TS. Nguyễn và BS. Trần ở P.102 dùng bản v1.0.0 lúc 14:30, v.v. và xong! Chụp tiếp."
        val splitter = VietnameseClauseSplitter(softMaxChars = 68, lookaheadChars = 8, minClauseChars = 12)
        val emitted = mutableListOf<String>()
        // Feed 2-character streaming fragments to stress lookahead across chunk boundaries
        var idx = 0
        while (idx < text.length) {
            val end = minOf(text.length, idx + 2)
            emitted.addAll(splitter.append(text.substring(idx, end), isFinal = false))
            idx = end
        }
        emitted.addAll(splitter.finish())

        assertTrue(emitted.any { "3.500" in it && "1.5" in it && "TP. HCM" in it })
        assertTrue(emitted.any { "TS. Nguyễn" in it && "BS. Trần" in it && "P.102" in it && "v1.0.0" in it && "14:30" in it && "v.v." in it })
        assertEquals("Chụp tiếp.", emitted.last())
        assertEquals(text, emitted.joinToString(" "))
    }

    @Test
    fun splitsNormalBoundariesAndSoftMaxCommaWithoutPrematureCutoff() {
        val longWithComma = "Đây là một mệnh đề đầu rất dài để vượt qua giới hạn mềm khi gặp dấu phẩy, phần tiếp theo đọc riêng."
        val clauses = VietnameseClauseSplitter.split(longWithComma, softMaxChars = 40, lookaheadChars = 8, minClauseChars = 10)
        assertEquals(2, clauses.size)
        assertTrue(clauses.first().endsWith(","))
        assertEquals("phần tiếp theo đọc riêng.", clauses.last())

        val multi = VietnameseClauseSplitter.split("Câu một! Câu hai?\nDòng ba.", softMaxChars = 68, lookaheadChars = 8, minClauseChars = 5)
        assertEquals(listOf("Câu một!", "Câu hai?", "Dòng ba."), multi)
    }

    @Test
    fun resetClearsPendingBuffer() {
        val splitter = VietnameseClauseSplitter(minClauseChars = 10)
        assertTrue(splitter.append("Đang dở", isFinal = false).isEmpty())
        splitter.reset()
        assertTrue(splitter.finish().isEmpty())
    }
}
