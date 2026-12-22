package com.visionassistant.application.workspace.generation

import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.PhotoEvidence
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TallyOutcome
import java.text.NumberFormat
import java.util.Locale

/** Stable text supplied to the VLM. It never depends on UI copy, locale or spoken disclaimers. */
internal object EvidencePromptFormatter {
    fun format(evidence: PhotoEvidence): String? = when (evidence) {
        is CurrencyResult -> when {
            evidence.isOfflineModelMissing -> null
            evidence.outcome == TallyOutcome.UNDETERMINED_NO_ZERO_SUM || evidence.confirmedNotes.isEmpty() ->
                "Chưa xác định được tờ tiền Việt rõ ràng trên ảnh."
            else -> currency(evidence).replace('\n', ' ')
        }
        is SignResult.RoadSignsDetected -> sign(evidence).replace('\n', ' ').takeIf { it.isNotBlank() }
        is SignResult.PublicSignDescription -> "Nội dung trên ảnh: ${evidence.text.trim()}"
        SignResult.SafetyLightBlocked ->
            "Ảnh có đèn tín hiệu giao thông; không xác định trạng thái đèn hay thời điểm qua đường."
        SignResult.NoSignDetected -> "Chưa xác định được biển báo giao thông chuẩn trên ảnh."
        SignResult.ModelMissing -> null
    }

    private fun amount(vnd: Long) = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN")).format(vnd) + " đồng"

    private fun currency(result: CurrencyResult): String {
        val partial = result.outcome == TallyOutcome.PARTIAL_SUM_WITH_WARNING
        return buildList {
            val label = if (partial) "Chưa đếm đủ. Tạm tính" else "Ước tính"
            add("$label ${amount(result.totalConfirmedVnd)}.")
            result.denominationCounts.forEach { add("${it.count} tờ ${amount(it.denominationVnd)}.") }
            if (result.ambiguousNoteCount > 0) add("${result.ambiguousNoteCount} tờ chưa rõ mệnh giá.")
            if (result.hasRejectedNonVnd) add("Có vùng chưa xác định được là tiền Việt, đã bỏ qua.")
            add("Chỉ ước tính mệnh giá tiền Việt, không xác thực tiền thật giả.")
            if (result.overlapWarning) add("Các vùng chồng lên nhau. Hãy tách các tờ và chụp lại.")
            if (result.hasEdgeClippedNotes) add("Có tờ sát mép ảnh, hãy lùi nhẹ máy nếu cần lấy trọn khung.")
        }.joinToString("\n")
    }

    private fun sign(result: SignResult.RoadSignsDetected): String {
        val base = result.signs.joinToString("\n") { match ->
            val entry = match.signInfo
            if (entry == null || entry.blockedSafetyClass) "Chưa xác định được biển."
            else listOf(entry.titleVi.trimEnd('.') + ".", entry.guidanceVi)
                .filter(String::isNotBlank).joinToString(" ")
        }
        val extra = result.extraSignDescription?.trim()?.takeIf { it.isNotBlank() }
        val body = when {
            extra == null -> base
            result.isPartialTruncated -> listOf(base, "Nội dung chưa đầy đủ.\n$extra")
                .filter(String::isNotBlank).joinToString("\n")
            else -> listOf(base, extra).filter(String::isNotBlank).joinToString("\n")
        }
        return if (result.hasEdgeClippedSigns) {
            listOf(body, "Có biển sát mép ảnh, hãy lùi nhẹ máy nếu cần lấy trọn biển.")
                .filter(String::isNotBlank).joinToString("\n")
        } else {
            body
        }
    }
}
