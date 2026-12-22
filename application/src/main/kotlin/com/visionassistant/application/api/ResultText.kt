package com.visionassistant.application.api

import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.task.result.TaskOutput
import java.text.NumberFormat
import java.util.Locale

object ResultText {
    private fun amount(vnd: Long) = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN")).format(vnd) + " đồng"

    fun currency(result: CurrencyResult, includeSessionDisclaimer: Boolean = true): String {
        if (result.isOfflineModelMissing) return "Chức năng đếm tiền chưa sẵn sàng."
        if (result.outcome == TallyOutcome.UNDETERMINED_NO_ZERO_SUM || result.confirmedNotes.isEmpty()) {
            val base = when {
                result.hasRejectedNonVnd -> "Chưa xác định được tiền Việt. Hãy tách riêng tiền Việt và chụp lại."
                else -> "Chưa xác định được tổng tiền. Hãy tách các tờ và chụp lại."
            }
            return if (result.hasEdgeClippedNotes) "$base\nCó tờ sát mép ảnh, hãy lùi nhẹ máy nếu cần lấy trọn khung." else base
        }
        val partial = result.outcome == TallyOutcome.PARTIAL_SUM_WITH_WARNING
        return buildList {
            val label = if (partial) "Chưa đếm đủ. Tạm tính" else "Ước tính"
            add("$label ${amount(result.totalConfirmedVnd)}.")
            result.denominationCounts.forEach { add("${it.count} tờ ${amount(it.denominationVnd)}.") }
            if (result.ambiguousNoteCount > 0) add("${result.ambiguousNoteCount} tờ chưa rõ mệnh giá.")
            if (result.hasRejectedNonVnd) add("Có vùng chưa xác định được là tiền Việt, đã bỏ qua.")
            if (includeSessionDisclaimer) add("Chỉ ước tính mệnh giá tiền Việt, không xác thực tiền thật giả.")
            if (result.overlapWarning) add("Các vùng chồng lên nhau. Hãy tách các tờ và chụp lại.")
            if (result.hasEdgeClippedNotes) add("Có tờ sát mép ảnh, hãy lùi nhẹ máy nếu cần lấy trọn khung.")
        }.joinToString("\n")
    }

    private fun sign(result: SignResult): String = when (result) {
        is SignResult.RoadSignsDetected -> {
            val base = result.signs.joinToString("\n") { it.formatVi() }
            val extra = result.extraSignDescription?.trim()?.takeIf { it.isNotBlank() }
            val body = when {
                extra == null -> base
                result.isPartialTruncated -> listOf(base, "Nội dung chưa đầy đủ.\n$extra")
                    .filter(String::isNotBlank).joinToString("\n")
                else -> listOf(base, extra).filter(String::isNotBlank).joinToString("\n")
            }
            if (result.hasEdgeClippedSigns) {
                listOf(body, "Có biển sát mép ảnh, hãy lùi nhẹ máy nếu cần lấy trọn biển.")
                    .filter(String::isNotBlank).joinToString("\n")
            } else {
                body
            }
        }
        SignResult.SafetyLightBlocked -> "Không xác định trạng thái đèn giao thông. Không dùng ứng dụng để sang đường."
        SignResult.NoSignDetected -> "Chưa xác định được biển. Hãy thử chụp lại."
        SignResult.ModelMissing -> "Chức năng đọc biển báo chưa sẵn sàng."
        is SignResult.PublicSignDescription -> if (result.isPartialTruncated) {
            "Nội dung chưa đầy đủ.\n${result.text}"
        } else {
            result.text
        }
    }

    /** Structured Vietnamese evidence summary injected into VQA follow-up context (replaces regex question routers). */
    fun guidance(update: GuidanceUpdate): String {
        val target = update.targetNameVi.replaceFirstChar { it.uppercase() }
        when (update.hint) {
            com.visionassistant.domain.finder.TrackingHint.MOVE_SLOWER -> return "Lia máy chậm hơn. Đang tìm ${update.targetNameVi}."
            com.visionassistant.domain.finder.TrackingHint.VERIFYING -> return "Đang tìm ${update.targetNameVi}."
            com.visionassistant.domain.finder.TrackingHint.POSITION -> Unit
        }
        val box = update.bestBoxNorm
        if (box == null || update.zone == SpatialZone.NOT_FOUND) return "Chưa thấy ${update.targetNameVi} trong khung hình."
        val direction = when (update.zone) {
            SpatialZone.LEFT -> "bên trái"
            SpatialZone.CENTER -> "ở giữa"
            SpatialZone.RIGHT -> "bên phải"
            SpatialZone.NOT_FOUND -> return "Chưa thấy ${update.targetNameVi} trong khung hình."
        }
        return buildString {
            if (update.targetSwitched) append("Đã đổi vật đang theo dõi. ")
            if (update.matchingCount > 1) {
                append("Có nhiều ${update.targetNameVi} trong khung hình, vị trí đang theo dõi $direction.")
            } else {
                append("$target $direction.")
            }
        }
    }

    fun final(mode: FeatureMode, result: TaskOutput, includeCurrencyDisclaimer: Boolean = true): String {
        result.currencyResult?.let { return currency(it, includeCurrencyDisclaimer) }
        result.signResult?.let { return sign(it) }
        val text = result.streamText.trim()
        if (text.isBlank()) return if (mode == FeatureMode.OCR) {
            "Chưa đọc được chữ trong ảnh. Hãy giữ máy thẳng, đủ sáng rồi chụp lại."
        } else {
            "Chưa nhận diện được nội dung. Hãy hướng máy rõ hơn rồi chụp lại."
        }
        return if (result.isPartialTruncated) "Kết quả chưa đầy đủ.\n$text" else text
    }
}
