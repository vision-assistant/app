package com.visionassistant.domain.task

import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TargetParseResult
import com.visionassistant.domain.finder.TargetQueryParser
import com.visionassistant.domain.finder.ZoneTracker
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import java.text.Normalizer
import org.junit.Assert.*
import org.junit.Test

class DeliveryPolicyTest {
    @Test fun neverCopyAWipedFrameOrExposeAMalformedOne() {
        val sample = FrameBuffer(2, 2, ByteArray(12) { 3 }, 100, 1)
        val detached = sample.copyDetached()
        sample.closeZeroFill()
        assertNull(sample.copyIfAvailable())
        assertTrue(sample.rgbBytes.all { it == 0.toByte() })
        assertTrue(detached.rgbBytes.all { it == 3.toByte() })
        assertNull(FrameBuffer(3, 3, ByteArray(2), 100, 1).copyIfAvailable())
        assertTrue(detached.isExpired(90, 100))
    }

    @Test fun noExtraNoteWhenTwoBoxesOverlap() {
        val tally = BanknoteNmsTally(agnosticIouMax = .6f, containmentIouMax = .8f)
        val a = NoteCandidate(RectNorm(.0f, .0f, .5f, .5f), 50_000, .91f)
        val b = a.copy(boxNorm = RectNorm(.22f, .0f, .72f, .5f))
        val sum = tally.evaluate(listOf(a, b))
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, sum.outcome)
        assertTrue(sum.overlapWarning)
        assertEquals(0, sum.ambiguousNoteCount)
        assertEquals(2, sum.confirmedNotes.size)
    }

    @Test fun theFirstRequestedNounWinsAndOneCharacterConditionsSurvive() {
        val parser = TargetQueryParser(listOf(
            CocoEntry(41, "cup", "cốc", listOf("cốc", "ly")),
            CocoEntry(49, "orange", "cam", listOf("cam")),
            CocoEntry(60, "dining table", "bàn ăn", listOf("bàn ăn")),
        ))
        assertTrue(parser.parse("camera") is TargetParseResult.Unsupported)
        assertEquals("x", (parser.parse("cốc x") as TargetParseResult.ModifiedRequiresConfirm).strippedModifiersVi)
        assertEquals(41, (parser.parse("cốc trên bàn ăn") as TargetParseResult.ModifiedRequiresConfirm).match.classId)
        assertTrue(parser.parse("coc") is TargetParseResult.ExactSupported)
        assertTrue(parser.parse("Tôi đang tìm chiếc cốc") is TargetParseResult.ExactSupported)
        assertTrue(parser.requiresOneTarget("Đừng tìm cốc"))
        assertTrue(parser.isNegativeCommand("Đừng tìm cốc"))
        assertFalse(parser.isNegativeCommand("cốc hay bàn ăn"))
        assertTrue(parser.requiresOneTarget("cốc hay bàn ăn"))
        assertFalse(parser.requiresOneTarget("cốc đỏ và xanh"))
        assertFalse(parser.requiresOneTarget("cốc trên bàn ăn"))
        assertTrue(parser.parse("không tìm cốc") is TargetParseResult.ModifiedRequiresConfirm)
        assertTrue(parser.parse(Normalizer.normalize("cốc", Normalizer.Form.NFD)) is TargetParseResult.ExactSupported)
    }

    @Test fun aScoreSwapAloneCannotFlipTheTarget() {
        val left = DetectionBox(41, "cup", .86f, RectNorm(.0f, .1f, .2f, .3f))
        val right = left.copy(score = .65f, boxNorm = RectNorm(.7f, .1f, .9f, .3f))
        val tracker = ZoneTracker()
        tracker.update("cốc", listOf(left, right), 1, 100)
        val next = tracker.update("cốc", listOf(left.copy(score = .51f), right.copy(score = .95f)), 2, 200)!!
        assertEquals(SpatialZone.LEFT, next.zone)
        assertFalse(next.targetSwitched)
        val change = tracker.update("cốc", listOf(right), 3, 230)!!
        assertTrue(change.targetSwitched)
        assertEquals(SpatialZone.RIGHT, change.zone)
        assertEquals(SpatialZone.NOT_FOUND, tracker.update("cốc", emptyList(), 4, 240)?.zone)
    }

    @Test fun normaliseBeforeSplittingRejectingEmbeddedSerials() {
        val raw = "50.000, 100.000. 3,5. A1.234B"
        val read = VietnameseNormalizer.expandNumbersAndCurrencyVi(raw)
        assertEquals("năm mươi nghìn, một trăm nghìn. ba phẩy năm. A1.234B", read)
        val lines = VietnameseNormalizer.splitIntoClauses("Dòng đầu\nDòng cuối\n" + "từ ".repeat(60) + "X".repeat(91), 20)
        assertEquals("Dòng đầu", lines.first())
        assertTrue(lines.all { it.length <= 20 })
        assertEquals("một nghìn tỷ", VietnameseNormalizer.readNonNegativeLongVi(1_000_000_000_000))
    }

    @Test fun phoneAndEmergencyNumbersNormalizeBeforeClauseSplitting() {
        val raw = "Gọi +84 912 345 678 hoặc 0912.345.678, tổng đài 1800-1090 và 113 lúc khẩn cấp."
        val expanded = VietnameseNormalizer.expandNumbersAndCurrencyVi(raw)
        assertTrue(expanded, expanded.contains("cộng tám bốn chín một hai, ba bốn năm, sáu bảy tám"))
        assertTrue(expanded, expanded.contains("không chín một hai, ba bốn năm, sáu bảy tám"))
        assertTrue(expanded, expanded.contains("một tám không không, một không chín không"))
        assertTrue(expanded, expanded.contains("một một ba"))
        assertFalse(expanded, expanded.contains("đến"))
        val clauses = VietnameseNormalizer.splitIntoClauses("Số hỗ trợ là 0912.345.678 hoặc khẩn cấp 115.", 45)
        assertTrue(clauses.joinToString(" ").contains("không chín một hai, ba bốn năm, sáu bảy tám"))
    }
}
