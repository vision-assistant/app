package com.visionassistant.domain.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VietnameseQuantitiesTest {
    private fun speak(raw: String) = VietnameseNormalizer.expandNumbersAndCurrencyVi(raw)

    @Test
    fun scalingNeverWrapsAnAmountOrDropsAGroup() {
        val large = 999_999_999_999_999_999L
        val words = VietnameseNormalizer.readNonNegativeLongVi(large)
        assertEquals("$words triệu đồng", speak(large.toString() + "tr"))
        assertEquals("$words nghìn đồng", speak(large.toString() + "k"))
        assertEquals("bảy triệu phẩy năm mươi đồng", speak("7.000.000,50 đồng"))
        assertEquals("bảy triệu phẩy không năm đồng", speak("₫7,000,000.05"))
        assertEquals("chín ".repeat(21) + "đồng", speak("999.999.999.999.999.999.999 đồng"))
        assertEquals("âm hai mươi nghìn đồng", speak("−20.000 ₫"))
        assertEquals("không đồng", speak("0 đồng"))
    }

    @Test
    fun rangesKeepAmountsAndDimensionsOnTheCorrectSide() {
        assertEquals("mười nghìn đồng đến mười lăm nghìn đồng", speak("10–15 nghìn đồng"))
        assertEquals("mười hai phẩy năm mét vuông", speak("12,5 m²"))
        assertEquals("ba mét khối", speak("3 m³"))
        assertEquals("âm năm đến âm hai độ xê", speak("−5 đến −2°C"))
        assertEquals("năm mi li gam trên mi li lít", speak("5mg/ml"))
        assertEquals("năm trăm mi li gam trên năm mi li lít", speak("500 mg/5 ml"))
        assertEquals("mười mét trên giây", speak("10 m/s"))
        assertEquals("âm năm độ xê", speak("-5°C"))
    }

    @Test
    fun oneClockSpanIsSpokenOnlyOnce() {
        assertEquals("Từ bảy giờ ba mươi phút đến chín giờ", speak("Từ 7:30-9:00"))
        assertEquals("từ bảy giờ đến tám giờ năm phút", speak("7h00 – 8H05"))
        assertEquals("mười hai giờ ba mươi phút năm giây", speak("12:30:05"))
        assertEquals("thứ ba lúc mười giờ", speak("thứ ba lúc 10:00"))
        assertFalse(speak("29:72:45").contains("giờ"))
    }

    @Test
    fun textFromOcrMayUseOtherDecimalDigitsAndNonBreakingSpaces() {
        assertEquals(speak("10.500 đồng"), speak("１０.５００\u00a0đồng"))
        assertEquals(speak("P.102"), speak("P.１０２"))
        assertEquals(speak("2kg"), speak("٢kg"))
    }
}
