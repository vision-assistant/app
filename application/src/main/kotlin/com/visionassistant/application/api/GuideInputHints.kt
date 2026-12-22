package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Tip

/** TalkBack owns the hardware volume keys, even when shortcuts are enabled in preferences. */
internal enum class GuideInput { TOUCH, READER, VOLUME }

internal val SettingsState.guideInput: GuideInput
    get() = when {
        access.touchExploration -> GuideInput.READER
        preferences.volumeShortcuts -> GuideInput.VOLUME
        else -> GuideInput.TOUCH
    }

/** Input-specific wording never changes the identity, target or signal of a step. */
internal object GuideInputHints {
    fun adapt(step: Tip, input: GuideInput): Tip = when (input) {
        GuideInput.READER -> reader[step] ?: step
        GuideInput.VOLUME -> keys[step] ?: step
        GuideInput.TOUCH -> step
    }

    private fun Tip.wording(body: String, speech: String) = this to copy(body = body, speech = speech)

    private fun Tip.readerMic(purpose: String) = wording(
        "Chạm đúp Nói ở dưới bên phải. Muốn gõ, chọn Hướng dẫn tiếp theo.",
        "Vuốt đến Nói ở dưới bên phải rồi chạm đúp để $purpose. " +
            "Ngừng một chút hoặc chạm đúp Xong ở cùng vị trí. Muốn gõ, chọn Hướng dẫn tiếp theo.",
    )

    private fun Tip.shortcutMic(purpose: String) = wording(
        "Chọn Nói ở dưới bên phải. Muốn gõ, chọn bước tiếp theo.",
        "Chọn Nói ở dưới bên phải để $purpose. Khi đang thu âm, nhấn Giảm âm lượng để kết thúc, " +
            "Tăng để hủy. Muốn gõ, chọn Hướng dẫn tiếp theo.",
    )

    private val reader = mapOf(
        GuideText.book.wording(
            "Nút sách trước Tự đọc mở lại cách dùng.",
            "Nút Xem hướng dẫn ở trước Tự đọc. Vuốt đến Hướng dẫn tiếp theo rồi chạm đúp. " +
                "Hai phím bên cạnh vẫn chỉnh âm lượng.",
        ),
        GuideText.settingsRead.wording(
            "Khi dùng TalkBack, bạn chỉ nghe một giọng.",
            "Tự đọc kết quả. Khi dùng TalkBack, ứng dụng nhường lời cho trình đọc màn hình.",
        ),
        GuideText.settingsSpeed.wording(
            "Vuốt lên hoặc xuống để chỉnh giọng ứng dụng. TalkBack có tốc độ riêng.",
            "Tốc độ đọc. Vuốt lên hoặc xuống trên thanh trượt để chỉnh giọng của ứng dụng. TalkBack có tốc độ riêng.",
        ),
        GuideText.settingsSize.wording(
            "Vuốt lên xuống trên thanh trượt để đổi cỡ chữ.",
            "Cỡ chữ ở đầu phần Giao diện. Vuốt lên để tăng cỡ chữ, vuốt xuống để giảm.",
        ),
        GuideText.photo.wording(
            "Vuốt đến Xem ảnh rồi chạm đúp để mở ảnh.",
            "Vuốt đến Xem ảnh rồi chạm đúp. Bạn có thể phóng to hoặc lưu ảnh.",
        ),
        GuideText.zoomPhoto.wording(
            "Vuốt đến Phóng to ảnh rồi chạm đúp.",
            "Nút Phóng to ảnh ở dưới bên phải. Vuốt đến nút rồi chạm đúp. " +
                "Chọn Hướng dẫn tiếp theo để tìm nút Lưu ảnh.",
        ),
        GuideText.dragPhoto.wording(
            "Chọn hướng trong mục Hành động của ảnh. Chạm đúp Đặt lại để xem toàn ảnh.",
            "Vuốt đến Ảnh đã chụp. Mở mục Hành động rồi chọn hướng cần xem. " +
                "Để xem toàn ảnh, chạm đúp Đặt lại ở giữa hàng dưới.",
        ),
        GuideText.save.wording(
            "Chạm đúp Lưu ảnh. Bạn sẽ được hỏi trước khi lưu.",
            "Vuốt đến Lưu ảnh ở trên bên phải rồi chạm đúp. Chỉ lưu khi bạn xác nhận.",
        ),
        GuideText.fold.wording(
            "Vuốt đến Thu gọn hội thoại rồi chạm đúp.",
            "Vuốt đến Thu gọn hội thoại rồi chạm đúp. Các câu hỏi và câu trả lời vẫn còn.",
        ),
        GuideText.openChat.wording(
            "Vuốt đến Mở hội thoại rồi chạm đúp.",
            "Vuốt đến Mở hội thoại rồi chạm đúp để xem lại các câu trước.",
        ),
        GuideText.resize.wording(
            "Chọn Tăng chiều cao hoặc Giảm chiều cao trong nhóm thao tác.",
            "Chọn vạch Chiều cao nội dung. Dùng thao tác Tăng chiều cao hoặc Giảm chiều cao.",
        ),
        GuideText.chat.wording(
            "Câu mới nhất ở dưới. Cuộn bằng hai ngón để xem câu cũ.",
            "Hội thoại ở trên ô nhập. Câu mới nhất ở dưới. Cuộn bằng hai ngón để xem câu cũ. " +
                "Bước tiếp theo chỉ cách nghe lại.",
        ),
        GuideText.turn.wording(
            "Chạm đúp nút loa cạnh câu trả lời mới nhất. Chạm đúp và giữ để nghe cả câu hỏi.",
            "Vuốt đến nút Nghe câu trả lời của lượt mới nhất rồi chạm đúp. " +
                "Chạm đúp và giữ để nghe cả câu hỏi và câu trả lời.",
        ),
        GuideText.hearResult.wording(
            "Nghe lại ở dưới bên trái đọc từ đầu.",
            "Nghe lại ở dưới bên trái đọc từ đầu. Nếu máy hỗ trợ, chạm hai ngón để tạm dừng.",
        ),
        GuideText.tracking.wording(
            "Giữ yên máy. Để dừng, vuốt đến Dừng tìm rồi chạm đúp.",
            "Chưa có vị trí mới. Giữ yên máy. Nếu muốn dừng, vuốt đến Dừng tìm ở giữa hàng dưới rồi chạm đúp.",
        ),
        GuideText.lamp.wording(
            "Chạm đúp Đèn trợ sáng để bật hoặc tắt. Chọn Tiếp khi đã đủ sáng.",
            "Đèn trợ sáng ở góc trên bên phải khung camera. Chạm đúp để bật hoặc tắt. " +
                "Khi đã đủ sáng, vuốt đến Hướng dẫn tiếp theo rồi chạm đúp.",
        ),
        GuideText.settingsKeys.wording(
            "Khi dùng trình đọc màn hình, hai phím vẫn chỉnh âm lượng. " +
                "Dùng mục Hành động trên tiêu đề để thao tác nhanh.",
            "Hai phím bên cạnh vẫn chỉnh âm lượng. Ở tên chức năng, mở trình đơn TalkBack rồi chọn Hành " +
                "động để thao tác nhanh.",
        ),
        GuideText.auto.wording(
            "Tìm Tự đọc ở trên bên phải. Chạm đúp để bật hoặc tắt.",
            "Tự đọc ở trên bên phải. Chạm đúp để bật hoặc tắt đọc kết quả.",
        ),
        GuideText.follow.wording(
            "Chạm đúp Nói để hỏi thêm. Muốn gõ hoặc đã hỏi xong, chọn Hướng dẫn tiếp theo.",
            "Vuốt đến Nói ở dưới bên phải rồi chạm đúp để hỏi thêm. Nếu muốn gõ hoặc đã hỏi xong, chọn Hướng dẫn tiếp theo.",
        ),
        GuideText.ask.readerMic("đặt câu hỏi"),
        GuideText.finder.readerMic("đọc tên vật"),
        GuideText.draft.wording(
            "Kiểm tra câu hỏi rồi chạm đúp Gửi bên phải ô nhập.",
            "Chọn loa trong khung hướng dẫn để nghe câu hỏi. Sửa nếu cần rồi chạm đúp Gửi bên phải ô nhập. " +
                "Sau hướng dẫn, nút Nghe ở dưới bên trái cũng đọc câu đang soạn.",
        ),
        GuideText.startFind.wording(
            "Vuốt đến Tìm ở giữa hàng dưới rồi chạm đúp.",
            "Chọn loa trong khung hướng dẫn để nghe tên vật. Vuốt đến Tìm ở giữa hàng dưới rồi chạm đúp. " +
                "Máy chỉ báo hướng trong ảnh, không đo khoảng cách.",
        ),
    )

    private val keys = mapOf(
        GuideText.speakHelp.wording(
            "Giữ nút loa ở dưới bên trái để nghe toàn bộ cách dùng. Khi bắt đầu nghe, thả tay. " +
                "Chạm lại để dừng.",
            "Chạm nút loa ở dưới bên trái hoặc nhấn nhanh phím tăng âm lượng để nghe lại hoặc dừng đọc. " +
                "Nhấn giữ nút loa để nghe hướng dẫn đầy đủ. Khi bắt đầu nghe, bạn có thể thả tay. " +
                "Nhấn giữ phím âm lượng để chỉnh âm lượng.",
        ),
        GuideText.follow.wording(
            GuideText.follow.body,
            "Chọn Nói ở dưới bên phải để hỏi thêm. Nhấn giảm âm lượng để kết thúc, tăng để hủy thu âm. " +
                "Nếu muốn gõ hoặc đã hỏi xong, chọn Tiếp.",
        ),
        GuideText.ask.shortcutMic("đặt câu hỏi"),
        GuideText.finder.shortcutMic("đọc tên vật"),
        GuideText.draft.wording(
            "Kiểm tra câu hỏi rồi chọn Gửi hoặc nhấn nhanh phím giảm âm lượng.",
            "Loa trong khung hướng dẫn đọc lại câu hỏi. Chỉnh lại nếu cần. " +
                "Chọn Gửi bên phải ô nhập hoặc nhấn Giảm âm lượng để gửi.",
        ),
        GuideText.startFind.wording(
            "Chọn Tìm ở giữa hoặc nhấn Giảm để bắt đầu. Nhấn Giảm lần nữa để dừng tìm.",
            "Loa trong khung hướng dẫn đọc lại tên vật. Chọn Tìm hoặc nhấn Giảm âm lượng để bắt đầu. " +
                "Nhấn Giảm lần nữa để dừng.",
        ),
    )
}
