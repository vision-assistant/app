package com.visionassistant.presentation.setup

import com.visionassistant.application.api.StartupIssue
import com.visionassistant.application.api.StartupState
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus

/** A spoken alternative is needed only for compact units such as MB. */
internal data class SetupMessage(val visible: String, val spoken: String? = null)

internal fun StartupState.statusTitle(): String = when {
    smoke?.failed == true -> "Chưa thể khởi động"
    smoke?.accepted == false -> "Sắp xong rồi"
    else -> when (progress.status) {
        ProvisionStatus.CHECKING -> "Đang khởi động"
        ProvisionStatus.DOWNLOADING -> if (switching || updating) "Đang cập nhật" else "Đang chuẩn bị"
        ProvisionStatus.VERIFYING -> "Đang chuẩn bị"
        ProvisionStatus.READY -> "Đã sẵn sàng"
        ProvisionStatus.WIFI_REQUIRED -> "Đang chờ Wi-Fi"
        ProvisionStatus.INSUFFICIENT_STORAGE -> "Chưa đủ dung lượng"
        ProvisionStatus.NETWORK_ERROR -> "Tải chưa thành công"
        ProvisionStatus.INTEGRITY_ERROR -> "Chưa thể hoàn tất"
    }
}

internal fun StartupState.statusMessage(): SetupMessage? = when {
    smoke?.failed == true -> SetupMessage(when (smoke?.issue) {
        StartupIssue.RESOURCES -> "Máy đang thiếu bộ nhớ hoặc hơi nóng. Đóng ứng dụng khác rồi thử lại."
        StartupIssue.STORAGE -> "Không đủ dung lượng trống. Hãy giải phóng bộ nhớ rồi thử lại."
        StartupIssue.INTERRUPTED -> "Lần khởi động trước bị gián đoạn. Hãy thử lại."
        else -> "Chưa khởi động được ứng dụng. Vui lòng thử lại."
    })
    smoke?.accepted == false -> SetupMessage(
        "Ứng dụng sẽ tự mở khi sẵn sàng",
        "Ứng dụng sẽ tự mở khi sẵn sàng.",
    )
    else -> when (progress.status) {
        ProvisionStatus.WIFI_REQUIRED -> SetupMessage("Cần kết nối Wi-Fi để tải về hoặc chọn Dùng mạng di động.")
        ProvisionStatus.NETWORK_ERROR -> SetupMessage("Mất kết nối mạng. Kiểm tra kết nối mạng rồi chọn Tải lại.")
        ProvisionStatus.INTEGRITY_ERROR -> SetupMessage("Phần tải về chưa khớp hoặc bị gián đoạn. Chọn Tải lại để tiếp tục.")
        ProvisionStatus.INSUFFICIENT_STORAGE -> progress.storageMessage()
        else -> null
    }
}

private fun ProvisionProgress.storageMessage(): SetupMessage {
    val missing = requiredMb - availableMb
    return if (missing > 0) SetupMessage(
        "Cần giải phóng thêm $missing MB rồi chọn Kiểm tra lại.",
        "Cần giải phóng thêm $missing mê ga bai rồi chọn Kiểm tra lại.",
    ) else SetupMessage("Máy chưa đủ dung lượng. Hãy xóa bớt tệp rồi chọn Kiểm tra lại.")
}

internal val BundleId.downloadTitle get() = when (this) {
    BundleId.RUNTIME -> "Đang tải thành phần khởi động"
    BundleId.SPECIALISTS -> "Đang tải chức năng nhận diện"
    BundleId.VLM -> "Đang tải phần đọc và mô tả"
}

internal fun ProvisionProgress.downloadCaption(): SetupMessage? {
    if (totalMb <= 0) return null
    return SetupMessage(
        "$downloadedMb/$totalMb MB",
        "Đã tải $downloadedMb trên $totalMb mê ga bai",
    )
}
