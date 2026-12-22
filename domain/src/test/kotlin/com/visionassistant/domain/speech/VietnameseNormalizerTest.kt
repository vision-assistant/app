package com.visionassistant.domain.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VietnameseNormalizerTest {
    @Test
    fun shortHeadingsShareTheNextPhraseWithoutChangingOcrData() {
        val input = "Bước 1. Đặt tờ tiền phẳng. Bước 2. Giữ yên. Bước 3. Chọn Chụp."
        assertEquals(
            listOf("Bước một, Đặt tờ tiền phẳng.", "Bước hai, Giữ yên.", "Bước ba, Chọn Chụp."),
            VietnameseNormalizer.splitIntoClauses(input),
        )
        assertEquals("Bước 1.", VietnameseNormalizer.splitIntoClauses("Bước 1.").single())
        assertEquals(
            listOf("Đã làm bước 2.", "Dừng lại."),
            VietnameseNormalizer.splitIntoClauses("Đã làm bước 2. Dừng lại."),
        )
        assertEquals(
            "Bước một phẩy năm",
            VietnameseNormalizer.splitIntoClauses("Bước 1.5").single(),
        )
        val long = VietnameseNormalizer.splitIntoClauses("Bước 1. " + "Hướng máy về phía trước. ".repeat(8))
        assertTrue(long.all { it.length <= 68 })
        assertTrue(long.first().startsWith("Bước một, Hướng"))
    }

    @Test
    fun speechKeepsCommonControlsAndAmountsTogether() {
        val input = "Camera sau, micrô và Wi-Fi. Đây là hàng thứ 1, bên trái."
        val parts = VietnameseNormalizer.splitIntoClauses(input)
        assertEquals(listOf("ca mê ra sau, mi crô và oai phai.", "Đây là hàng thứ nhất, bên trái."), parts)
        assertEquals("cameraX", VietnameseNormalizer.splitIntoClauses("cameraX").single())
        assertEquals(
            "ngày chín tháng mười hai năm hai nghìn không trăm hai mươi sáu",
            VietnameseNormalizer.expandNumbersAndCurrencyVi("Ngày 09/12/2026"),
        )
        val line = "Số tiền trên trang này theo máy đọc là 250.000 đồng và hôm nay đã thanh toán đủ."
        val spoken = VietnameseNormalizer.splitIntoClauses(line)
        assertTrue(spoken.size >= 2)
        assertTrue(spoken.any { "hai trăm năm mươi nghìn đồng" in it })
        assertEquals(VietnameseNormalizer.expandNumbersAndCurrencyVi(line), spoken.joinToString(" "))
        assertTrue(spoken.all { it.length <= 68 && it.split(" ").size > 2 })
        assertTrue(spoken.none { it.endsWith("không") })
    }

    @Test
    fun preferredBreakUsesPunctuationAndHasNoDanglingDirection() {
        val input = "Đứng yên và giữ máy chắc, rồi quay sang bên trái và chụp lại."
        val clauses = VietnameseNormalizer.splitIntoClauses(input, 38)
        assertEquals(listOf("Đứng yên và giữ máy chắc,", "rồi quay sang bên trái và chụp lại."), clauses)
        val long = ("Hãy giữ yên điện thoại và nghiêng máy một chút sang bên trái ").repeat(300)
        val all = VietnameseNormalizer.splitIntoClauses(long)
        assertTrue(all.none { it.endsWith("bên") || it.startsWith("trái") || it.length > 68 })
        assertEquals(long.trim(), all.joinToString(" "))
    }

    @Test
    fun expandsCurrencyWithDotCommaAndNoSeparator() {
        val dot = VietnameseNormalizer.expandNumbersAndCurrencyVi("Tờ 100.000 đồng")
        assertTrue(dot, dot.contains("một trăm nghìn đồng"))

        val plain = VietnameseNormalizer.expandNumbersAndCurrencyVi("Tổng 500000 đồng và 20000₫")
        assertTrue(plain, plain.contains("năm trăm nghìn đồng"))
        assertTrue(plain, plain.contains("hai mươi nghìn đồng"))

        val comma = VietnameseNormalizer.expandNumbersAndCurrencyVi("Giá 200,000đ")
        assertTrue(comma, comma.contains("hai trăm nghìn đồng"))

        val smallAndK = VietnameseNormalizer.expandNumbersAndCurrencyVi("Còn 500đ, 200đ và 200k")
        assertTrue(smallAndK, smallAndK.contains("năm trăm đồng"))
        assertTrue(smallAndK, smallAndK.contains("hai trăm đồng"))
        assertTrue(smallAndK, smallAndK.contains("hai trăm nghìn đồng"))

        val bareThousands = VietnameseNormalizer.expandNumbersAndCurrencyVi("tờ 50.000, giá 100.000, tổng 1.500")
        assertTrue(bareThousands, bareThousands.contains("tờ năm mươi nghìn"))
        assertTrue(bareThousands, bareThousands.contains("giá một trăm nghìn"))
        assertTrue(bareThousands, bareThousands.contains("tổng một nghìn năm trăm"))
        assertFalse(bareThousands, bareThousands.contains("phẩy"))
    }

    @Test
    fun expandsTrafficSignCodesWithoutDecimalCorruption() {
        val out = VietnameseNormalizer.expandNumbersAndCurrencyVi("Phát hiện P.102, R.420 và I.407a phía trước; Biển báo P.102")
        assertTrue(out, out.contains("biển P một không hai"))
        assertTrue(out, out.contains("biển R bốn hai không"))
        assertTrue(out, out.contains("biển I bốn không bảy a"))
        assertTrue(out, out.contains("Biển báo P một không hai"))
        assertFalse(out, out.lowercase().contains("biển báo biển"))
        assertFalse(out, out.contains("phẩy"))
    }

    @Test
    fun expandsDatesTimesAndAlleySlashNumbers() {
        val dt = VietnameseNormalizer.expandNumbersAndCurrencyVi("Ngày 09/12/2026 lúc 14:30 tại 12/5 và 08:00")
        assertTrue(dt, dt.contains("ngày chín tháng mười hai năm hai nghìn không trăm hai mươi sáu"))
        assertTrue(dt, dt.contains("mười bốn giờ ba mươi phút"))
        assertTrue(dt, dt.contains("mười hai xuyệt năm"))
        assertTrue(dt, dt.contains("tám giờ"))
    }

    @Test
    fun expandsDecimalsAndMeasurementUnits() {
        val out = VietnameseNormalizer.expandNumbersAndCurrencyVi("Uống 12,5 mg và 1.000 ml nước, cân 2.500 g, nhiệt độ 38.5°C, cách 1,5 km, tốc độ 50 km/h, pin 95%")
        assertTrue(out, out.contains("mười hai phẩy năm mi li gam"))
        assertTrue(out, out.contains("một nghìn mi li lít"))
        assertTrue(out, out.contains("hai nghìn năm trăm gam"))
        assertTrue(out, out.contains("ba mươi tám phẩy năm độ xê"))
        assertTrue(out, out.contains("một phẩy năm ki lô mét"))
        assertTrue(out, out.contains("năm mươi ki lô mét trên giờ"))
        assertTrue(out, out.contains("chín mươi lăm phần trăm"))
    }

    @Test
    fun diacriticsAndBoundariesAreStableAcrossVietnameseEncodings() {
        val original = "Ma má mà mả mã mạ.\nTờ năm mươi nghìn đồng.\nTổng 100.000 đồng."
        val decomposed = java.text.Normalizer.normalize(original, java.text.Normalizer.Form.NFD)
        val spoken = VietnameseNormalizer.splitIntoClauses(original, 20)
        assertEquals(spoken, VietnameseNormalizer.splitIntoClauses(decomposed, 20))
        assertTrue(spoken.all { it.isNotBlank() && it.length <= 20 })
        assertTrue(spoken.first().contains("má mà mả mã mạ"))
        val emoji = "x\uD83D\uDFE0".repeat(45)
        val split = VietnameseNormalizer.splitIntoClauses(emoji, 8)
        assertEquals(emoji, split.joinToString(""))
        assertTrue(split.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }

    @Test
    fun expandsDecimalShorthandsUnitsDatesAndRangesWithNfcNormalization() {
        val nfcSample = "Giá 1,5k và 2.5tr; liều 500mg, 5ml ngày 09/12/2026 hoặc 09-12-2026; giảm 10-20%, 50-100mg."
        val nfdSample = java.text.Normalizer.normalize(nfcSample, java.text.Normalizer.Form.NFD)
        val out = VietnameseNormalizer.expandNumbersAndCurrencyVi(nfdSample)
        assertEquals(VietnameseNormalizer.expandNumbersAndCurrencyVi(nfcSample), out)
        assertTrue(out, out.contains("một nghìn năm trăm đồng"))
        assertTrue(out, out.contains("hai triệu năm trăm nghìn đồng"))
        assertTrue(out, out.contains("năm trăm mi li gam"))
        assertTrue(out, out.contains("năm mi li lít"))
        assertTrue(out, out.contains("ngày chín tháng mười hai năm hai nghìn không trăm hai mươi sáu"))
        assertTrue(out, out.contains("mười đến hai mươi phần trăm"))
        assertTrue(out, out.contains("năm mươi đến một trăm mi li gam"))
    }

    @Test
    fun regressionChallengerEdgeCasesCurrencyTempNfdAndOver12Digits() {
        assertEquals("năm trăm đồng", VietnameseNormalizer.expandNumbersAndCurrencyVi("0.500k"))
        assertEquals("âm năm độ xê", VietnameseNormalizer.expandNumbersAndCurrencyVi("-5°C"))

        val nfdGluedUnit = VietnameseNormalizer.expandNumbersAndCurrencyVi("ma\u0301500mg")
        assertTrue(nfdGluedUnit, nfdGluedUnit.startsWith("má"))

        val nfdCombiningSuffixK = VietnameseNormalizer.expandNumbersAndCurrencyVi("10k\u0301")
        assertFalse(nfdCombiningSuffixK, nfdCombiningSuffixK.contains("nghìn đồng"))

        val thirteenDigits = VietnameseNormalizer.expandNumbersAndCurrencyVi("1000000000000")
        assertTrue(thirteenDigits, thirteenDigits.isNotBlank())
    }

    @Test
    fun trace17_expandsGluedKmPerHourAndLegacyHmPerHourAndRanges() {
        assertEquals("bốn mươi ki lô mét trên giờ", VietnameseNormalizer.expandNumbersAndCurrencyVi("40hm/h"))
        assertEquals("Speed limit bốn mươi ki lô mét trên giờ", VietnameseNormalizer.expandNumbersAndCurrencyVi("Speed limit 40hm/h"))
        assertEquals("bốn mươi ki lô mét trên giờ", VietnameseNormalizer.expandNumbersAndCurrencyVi("40km/h"))
        assertEquals("bốn mươi đến sáu mươi ki lô mét trên giờ", VietnameseNormalizer.expandNumbersAndCurrencyVi("40-60hm/h"))
    }

    @Test
    fun deep12_doesNotCorrupt5g4g3mOrPrefixedAlphanumericCodesIntoUnits() {
        val sample = "Mạng 5G và 4G hoặc 3G chuẩn 3M với mã A5g, nhưng vẫn đọc 500g đường và 3m dây và 250 g bột."
        val expanded = VietnameseNormalizer.expandNumbersAndCurrencyVi(sample)
        assertTrue(expanded, expanded.contains("5G"))
        assertTrue(expanded, expanded.contains("4G"))
        assertTrue(expanded, expanded.contains("3G"))
        assertTrue(expanded, expanded.contains("3M"))
        assertTrue(expanded, expanded.contains("A5g"))
        assertFalse(expanded, expanded.contains("năm gam"))
        assertFalse(expanded, expanded.contains("bốn gam"))
        assertFalse(expanded, expanded.contains("ba gam"))
        assertFalse(expanded, expanded.contains("3M") && expanded.contains("ba mét với"))
        assertTrue(expanded, expanded.contains("năm trăm gam đường"))
        assertTrue(expanded, expanded.contains("ba mét dây"))
        assertTrue(expanded, expanded.contains("hai trăm năm mươi gam bột"))
    }

    @Test
    fun ttsViPure1_normalizesLoanWordsAndUnitsToPureVietnamese() {
        val sample = "Cần 50 MB, 4 GB, kết nối Wi-Fi, wifi, TalkBack trên Android, Internet, Bluetooth, tệp PDF."
        val out = VietnameseNormalizer.splitIntoClauses(sample, maxClauseChars = 500).joinToString(" ")
        assertTrue(out, out.contains("năm mươi mê ga bai"))
        assertTrue(out, out.contains("bốn ghi ga bai"))
        assertTrue(out, out.contains("oai phai"))
        assertTrue(out, out.contains("trình đọc màn hình"))
        assertTrue(out, out.contains("an đờ roi"))
        assertTrue(out, out.contains("in tơ nét"))
        assertTrue(out, out.contains("bờ lu tút"))
        assertTrue(out, out.contains("pê đê ép"))
        assertFalse(out, out.contains("MB"))
        assertFalse(out, out.contains("GB"))
        assertFalse(out, out.contains("TalkBack"))
        assertFalse(out, out.contains("Android"))
        assertFalse(out, out.contains("PDF"))
    }

    @Test
    fun pureVietnameseObjectLabelsNormalizeCleanlyWithoutEnglishLeakage() {
        val pureLabels = listOf("kính mắt", "chìa khóa", "ví tiền", "dép lê", "quạt máy", "tai nghe nhét tai", "đèn bàn", "gối nằm", "khăn tắm")
        for (label in pureLabels) {
            val clauses = VietnameseNormalizer.splitIntoClauses(label)
            assertEquals(listOf(label), clauses)
            val sentence = VietnameseNormalizer.splitIntoClauses("Phía trước có $label ở bên phải.")
            assertEquals(listOf("Phía trước có $label ở bên phải."), sentence)
        }
    }
}
