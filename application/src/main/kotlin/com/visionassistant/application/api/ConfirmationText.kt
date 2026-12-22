package com.visionassistant.application.api

class ConfirmationText internal constructor(
    val title: String, val body: String, val cancel: String, val confirm: String,
    val destructive: Boolean = false, val spokenBody: String = body,
) {
    val announcement: String get() = "$title $spokenBody Chọn $cancel hoặc $confirm."
}

/** Both visible choices and the offline announcement come from the current session. */
fun AssistantState.confirmationText(prompt: Prompt): ConfirmationText = when (prompt) {
    Prompt.ReplacePhoto -> ConfirmationText("Chụp ảnh mới?",
        if (session?.asking == true) "Ảnh và cuộc trò chuyện hiện tại sẽ bị xóa khi chụp thành công."
        else "Ảnh mới sẽ thay ảnh và kết quả hiện tại khi chụp thành công.",
        "Giữ ảnh", "Mở camera", destructive = true)
    Prompt.SavePhoto -> ConfirmationText("Lưu ảnh?",
        "Ảnh sẽ được lưu vào thư viện.",
        "Hủy", "Lưu ảnh")
    Prompt.AskPrevious -> ConfirmationText("Hỏi trên ảnh trước?",
        "Lần chụp mới chưa thành công. Bạn sẽ hỏi trên ảnh đã chụp trước đó.", "Hủy", "Dùng ảnh trước")
    Prompt.DisableGuide -> ConfirmationText("Tắt gợi ý trên camera?",
        "Bạn vẫn có thể mở hướng dẫn bằng nút sách.", "Giữ lại", "Tắt hướng dẫn",
        spokenBody = "Phần hướng dẫn hiện tại sẽ kết thúc. Bạn vẫn có thể mở hướng dẫn bằng nút sách.")
    Prompt.RestartGuide -> ConfirmationText("Hướng dẫn lại từ đầu?",
        "Bạn sẽ nghe lại phần giới thiệu sáu chức năng từ Trang chủ. Các lựa chọn trong Cài đặt được giữ nguyên.", "Ở lại", "Bắt đầu lại")
    Prompt.SkipGuide -> if (walk.local) ConfirmationText("Đóng hướng dẫn?",
        "Bạn vẫn ở màn hình này. Nút sách sẽ mở lại hướng dẫn.", "Tiếp tục", "Đóng")
    else ConfirmationText("Bỏ qua hướng dẫn?",
        "Bạn vẫn dùng được mọi chức năng và có thể xem lại hướng dẫn trong Cài đặt.", "Tiếp tục", "Bỏ qua")
    Prompt.LeaveResult -> ConfirmationText("Rời chức năng?",
        "Ảnh và kết quả hiện tại sẽ bị xóa.", "Ở lại", "Rời đi", destructive = true)
    Prompt.LeaveDraft -> ConfirmationText("Rời chức năng?",
        "Tên vật bạn vừa nhập sẽ bị xóa.", "Ở lại", "Rời đi", destructive = true)
    Prompt.LeaveConversation -> ConfirmationText("Rời cuộc trò chuyện?",
        "Ảnh và cuộc trò chuyện hiện tại sẽ bị xóa.", "Ở lại", "Rời đi", destructive = true)
    Prompt.ReplaceDraft -> ConfirmationText("Nhập lại bằng giọng nói?",
        "Nội dung đang gõ sẽ được thay khi nghe rõ lời nói.", "Giữ lại", "Nói")
    Prompt.MobileData -> ConfirmationText("Dùng mạng di động?",
        "Tệp tải về có thể lớn và phát sinh cước. Lựa chọn này chỉ áp dụng cho lần tải hiện tại.",
        "Chờ Wi-Fi", "Tiếp tục")
    is Prompt.PortableVision -> {
        val size = java.lang.String.format(java.util.Locale.forLanguageTag("vi"), "%.2f", prompt.bytes / 1e9)
        ConfirmationText(
            "Chuyển sang chế độ tương thích?",
            "Máy chưa xử lý được ảnh. Bản thay thế cần tải tối đa $size GB và có thể chạy chậm hơn.",
            "Để sau",
            "Tải về",
            spokenBody = "Máy chưa xử lý được ảnh. Bản thay thế cần tải tối đa $size ghi ga bai và có thể chạy chậm hơn.",
        )
    }
    is Prompt.ConfirmTarget -> if (prompt.omitted == null) ConfirmationText("Tìm “${prompt.target.canonicalVi}”?",
        "Tên “${prompt.target.matchedPhraseVi}” không có dấu. Hãy kiểm tra tên vật trước khi tìm.",
        "Sửa tên", "Tìm")
    else ConfirmationText("Tìm “${prompt.target.canonicalVi}”?",
        "Chỉ tìm theo loại vật. Bỏ qua “${prompt.omitted}”.", "Sửa tên", "Vẫn tìm")
    is Prompt.Permission -> {
        val mic = prompt.sensor == Sensor.MIC
        val blocked = settings.access[prompt.sensor] == Access.BLOCKED
        ConfirmationText(if (mic) "Cho phép dùng micrô?" else "Cho phép dùng camera?",
            when {
                mic && blocked -> "Quyền micrô đang tắt. Mở Cài đặt để bật hoặc bạn có thể gõ trực tiếp."
                mic -> "Micrô chỉ thu khi bạn chọn Nói. Bạn cũng có thể gõ."
                blocked -> "Quyền camera đang tắt. Mở Cài đặt để bật quyền camera sau."
                else -> "Cần camera sau để chụp ảnh và tìm vật."
            },
            "Để sau", if (blocked) "Cài đặt" else "Tiếp tục",
        )
    }
}
