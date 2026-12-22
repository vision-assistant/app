package com.visionassistant.domain.speech

import java.text.Normalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechLayoutTest {
    private fun clauses(text: String) = VietnameseNormalizer.prepareSpeech(text).map { it.piperInput }

    @Test
    fun aDirectReaderKeepsItsNotationWhilePiperReceivesPronounceableText() {
        val phrases = VietnameseNormalizer.prepareSpeech("Mức 5. Vui lòng chờ...")
        assertEquals(listOf("Mức 5.", "Vui lòng chờ..."), phrases.map { it.text })
        assertEquals(listOf("Mức năm.", "Vui lòng chờ."), phrases.map { it.piperInput })
    }

    @Test
    fun wordsWithVietnameseDiacriticsAreNotSpelledAsAcronyms() {
        val cases = listOf("XEM ẢNH", "HÃY VỀ", "MỞ", "ĐỪNG", "ĐỎ", "HẰNG NGÀY", "GIỮ", "NHẬN", "KHUỶU", "TƯỞNG")
        cases.forEach { word ->
            assertEquals(listOf(word.lowercase()), clauses(word))
            assertEquals(clauses(word), clauses(Normalizer.normalize(word, Normalizer.Form.NFD)))
        }
        assertEquals(listOf("Mã Q R"), clauses("Mã QR"))
    }

    @Test
    fun numbersAndCodesKeepTheirMeaningAcrossOcrLayouts() {
        assertEquals(listOf("Mã A không một gạch nối ba gạch chéo bốn"), clauses("Mã A01-3/4"))
        assertEquals(listOf("số không không không ba năm"), clauses("số 00035"))
        assertEquals(listOf("biển P một không hai"), clauses("P.102"))
        assertEquals(listOf("năm G ba M"), clauses("5G 3M"))
        assertEquals(listOf("hai cộng ba bằng năm"), clauses("2+3=5"))
        assertEquals(listOf("Mã Q R bốn mươi hai"), clauses("Mã QR ４２"))
        assertEquals(listOf("Lịch từ tám giờ đến chín giờ ba mươi phút hằng ngày"), clauses("Lịch\n08:00–09:30\nHằng ngày"))
    }

    @Test
    fun symbolsAndMissingWhitespaceDoNotDropAdjacentVietnamese() {
        assertEquals(listOf("Hỏi?", "Có!", "Hãy xem."), clauses("Hỏi?Có!❄**Hãy xem.**"))
        assertEquals(listOf("Đầu ra.", "Câu mới."), clauses("Đầu ra.\u200bCâu mới."))
        assertEquals(emptyList<String>(), clauses("…\n☀ #  **"))
        val text = "mã " + "0".repeat(137) + " hoàn tất"
        val parts = clauses(text)
        assertTrue(parts.all { it.length <= SpeechAudioPolicy().clauseSoftMaxChars })
        assertEquals("mã " + "không ".repeat(137) + "hoàn tất", parts.joinToString(" "))
    }
}
