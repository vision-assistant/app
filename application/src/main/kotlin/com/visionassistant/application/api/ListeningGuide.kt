package com.visionassistant.application.api

import com.visionassistant.domain.task.FeatureMode

/** A long press requests the whole feature. Live results, drafts and warnings belong to a short tap. */
internal class ListeningGuide(
    private val mode: FeatureMode,
    private val typing: Boolean,
    private val tones: Boolean,
    private val reader: Boolean,
    private val shortcuts: Boolean,
    private val lamp: Boolean,
) {
    private val finder get() = mode == FeatureMode.OBJECT_FINDER
    private val questions get() = mode == FeatureMode.VQA

    /** Keep the same order on every screen, including after the first answer or capture. */
    fun paragraphs(): List<String> = buildList {
        add(if (reader) {
            "Hướng dẫn ${FeatureMenu[mode].title}. Bạn có thể thả tay. Vuốt đến nút cần dùng rồi chạm đúp."
        } else {
            "Hướng dẫn ${FeatureMenu[mode].title}. Bạn có thể thả tay. Để dừng nghe, chạm nút dưới cùng bên trái."
        })
        add(HomeOrientation.purpose(mode, typing))
        if (lamp) add("Khi thiếu sáng, bạn có thể bật đèn ở góc trên bên phải khung hình.")
        if (!finder) addPhotoSteps()
        if (mode.usesQueryInput) addInput()
        if (finder) addSearch() else addResult()
        if (reader) add("Hai phím bên cạnh máy vẫn chỉnh âm lượng. Tại tên chức năng, mở mục Hành động để nghe lại hướng dẫn đầy đủ.")
        else if (shortcuts) addShortcuts()
        add("Tự đọc kết quả ở trên bên phải. Khi muốn xem lại từng bước, chọn Hướng dẫn ngay bên trái nút này.")
        if (finder) add("Khi đã dừng tìm, chọn Quay lại ở trên bên trái để về trang chủ.")
        else add("Quay lại ở trên bên trái. Chọn Ở lại để giữ ảnh, hoặc Rời đi để xóa ảnh trong ứng dụng.")
    }

    private fun MutableList<String>.addPhotoSteps() {
        val card = GuideCardText.forMode(mode, chat = false, typing, tones)
        add(card.steps.joinToString(" ") { it.speech })
        if (tones) {
            add("Một tiếng bíp ngắn kèm một nhịp rung báo máy đã chụp. Hai tiếng trầm dần báo bạn cần kiểm tra lại.")
        }
    }

    private fun MutableList<String>.addInput() {
        if (!typing) {
            add(if (questions) "Chọn Nói ở dưới bên phải để đặt câu hỏi." else "Chọn Nói ở dưới bên phải để nói tên một vật.")
            if (tones) add("Máy rung khi bắt đầu và kết thúc thu âm.")
            add("Nói xong, ngừng một chút hoặc chọn Xong ở cùng vị trí.")
        }
        val subject = if (questions) "câu hỏi" else "tên vật"
        val start = if (typing) "Gõ" else "Bạn cũng có thể gõ"
        add("$start $subject vào ô ngay trên hàng nút.")
        add("Nút loa ở dưới bên trái đọc lại nội dung vừa nhập. Bạn có thể sửa trong ô này.")
    }

    private fun MutableList<String>.addSearch() {
        add("Chọn Tìm ở giữa hàng dưới. Nếu máy hỏi lại tên vật, hãy kiểm tra trước khi xác nhận.")
        add("Đứng yên. Nếu nghe nhắc lia máy, hãy lia chậm từ bên này sang bên kia. Máy báo hướng trong khung hình, không đo khoảng cách.")
        if (tones) add(DailyText.finderSignals)
        add("Nếu máy yêu cầu giữ yên, mỗi lần máy chỉ kiểm tra một góc.")
        if (tones) add("Một tiếng bíp ngắn báo bắt đầu quét. Hai tiếng cao dần báo đã có kết quả.")
        add("Chờ nghe kết quả rồi xoay nhẹ sang góc khác. Chọn Dừng tìm ở giữa hàng dưới để kết thúc. Muốn tìm tiếp, chọn Mở lại ở cùng vị trí.")
    }

    private fun MutableList<String>.addResult() {
        if (questions) add("Chọn Gửi bên phải ô nhập. Sau mỗi câu trả lời, bạn có thể hỏi tiếp về cùng một ảnh.")
        if (tones) add("Trong lúc chờ, bạn có thể nghe tiếng bíp trầm. Hai tiếng cao dần báo đã có kết quả.")
        if (questions) {
            add("Khi ô nhập trống, nút dưới bên trái đọc câu trả lời mới nhất. Loa cạnh từng câu trả lời chỉ đọc câu đó.")
            add(if (reader) "Chạm đúp rồi giữ loa cạnh câu trả lời để nghe cả câu hỏi." else "Giữ loa cạnh câu trả lời để nghe cả câu hỏi.")
        } else {
            add("Chọn Nghe lại ở dưới bên trái để nghe kết quả từ đầu. Muốn hỏi thêm về ảnh vừa chụp, chọn Hỏi ảnh này ở dưới bên phải.")
        }
        add("Muốn lưu ảnh, chọn Xem ảnh ở mép trên khung hình, rồi chọn Lưu ảnh và xác nhận. Chọn Đóng ảnh để quay về.")
        add("Để đổi ảnh, chọn Chụp lại ở giữa hàng dưới. Chọn Giữ ảnh để hủy, hoặc Mở camera để chụp ảnh mới.")
        if (questions) add("Khi chụp ảnh mới thành công, cuộc trò chuyện cũ sẽ bị xóa.")
    }

    private fun MutableList<String>.addShortcuts() {
        add("Bạn cũng có thể nhấn nhanh phím tăng âm lượng để dừng đọc hoặc nghe lại. Nhấn giữ một trong hai phím để chỉnh âm lượng.")
        when {
            finder -> add("Sau khi nhập tên vật, nhấn nhanh phím giảm âm lượng để tìm. Nhấn lần nữa để dừng tìm.")
            questions -> add("Nhấn nhanh phím giảm âm lượng để chụp. Khi đã nhập câu hỏi, nhấn phím này để gửi.")
            else -> add("Nhấn nhanh phím giảm âm lượng để chụp. Khi có kết quả, phím này mở hộp thoại chụp lại.")
        }
        if (mode.usesQueryInput && !typing) add("Khi đang thu âm, nhấn phím giảm để kết thúc hoặc phím tăng để hủy.")
    }

    companion object {
        const val finderPause = "Máy tạm dừng tìm trong lúc bạn nghe hướng dẫn. Khi đọc xong hoặc khi bạn dừng nghe, máy sẽ tìm tiếp."
        const val readerFinderPause = "Đã tạm dừng tìm. Nghe xong, chạm đúp nút Tiếp tục tìm ở dưới bên trái. Nếu muốn kết thúc, chọn Dừng tìm ở giữa hàng dưới."

        fun forSession(state: AssistantState, session: Workspace): List<String> {
            val settings = state.settings
            val article = ListeningGuide(
                mode = session.mode,
                typing = settings.access.mic.prefersTyping,
                tones = settings.preferences.hapticFeedback,
                reader = settings.access.touchExploration,
                shortcuts = settings.guideInput == GuideInput.VOLUME,
                lamp = state.lightAvailable,
            )
            val sections = article.paragraphs()
            val access = settings.access.camera
            val status = Instructions.cameraStatus(session, access)
            val recovery = when {
                session.following -> listOf(if (settings.access.touchExploration) readerFinderPause else finderPause)
                status.isNotBlank() -> listOf(status, Instructions.cameraHelp(session, access)).filter(String::isNotBlank)
                else -> return sections
            }
            return sections.take(1) + recovery + sections.drop(1)
        }
    }
}
