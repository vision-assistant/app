package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.FeatureMode

/** Short labels and complete narration for each live control. */
internal object GuideText {
    fun open(item: FeatureMenu.Item): Tip {
        fun invitation(body: String, speech: String, heading: String) =
            Tip(item.lessonId, item.title, body, speech, Target.OPEN, item.title, heading)

        return when (item.mode) {
            FeatureMode.SCENE -> invitation(
                "Chọn ${item.title} để bắt đầu với chức năng đầu tiên.",
                "Bây giờ, hãy chọn ${item.title} để thử chức năng đầu tiên.", "Cùng thực hành",
            )
            FeatureMode.VQA -> invitation(
                "Chọn ${item.title} để đặt nhiều câu hỏi về cùng một ảnh.",
                "Hỏi nhiều câu trên cùng một ảnh.", "Hỏi nhiều câu",
            )
            FeatureMode.OCR -> invitation(
                "Chọn ${item.title} để nghe nội dung trang giấy.",
                "Nghe chữ trên trang giấy.", "Nghe chữ trên giấy",
            )
            FeatureMode.CURRENCY -> invitation(
                "Chọn ${item.title} để nghe từng mệnh giá và tổng số tiền ước tính.",
                "Nghe ước tính số tiền Việt.", "Nghe mệnh giá",
            )
            FeatureMode.OBJECT_FINDER -> invitation(
                "Chọn ${item.title}. Bạn có thể nói hoặc gõ tên vật.",
                "Nói hoặc gõ tên vật cần tìm.", "Tìm đồ quanh bạn",
            )
            FeatureMode.TRAFFIC_SIGN -> invitation(
                "Chọn ${item.title}. Chỉ dùng khi đã đứng ở nơi an toàn.",
                "Đứng ở nơi an toàn rồi chụp biển.", "Nhận biết biển báo",
            )
        }
    }

    val book = Tip("book", "Xem hướng dẫn", "Nút sách bên trái Tự đọc mở lại hướng dẫn.",
        "Nút Xem hướng dẫn ở trên bên phải, ngay bên trái nút Tự đọc. Bạn có thể mở lại khi không bận chụp hay tìm vật. Chọn Tiếp để bắt đầu.", Target.HELP)
    val optics = Tip("optics", "Căn ảnh", "Chạm ảnh để lấy nét. Nhấn giữ để khóa. Chạm lại để mở khóa.",
        "Camera tự lấy nét. Chạm vào vùng cần xem. Nhấn giữ để khóa nét rồi chạm lại để mở khóa.", Target.OPTICS)

    val keys = Tip("keys", "Chụp bằng phím", "Bấm nhanh phím giảm để chụp. Giữ phím để chỉnh âm lượng.",
        "Bấm nhanh phím giảm âm lượng để chụp. Phím tăng dừng đọc hoặc nghe lại. Nhấn giữ để chỉnh âm lượng.", Target.CAPTURE)
    val readKeys = Tip("readKeys", "Nghe bằng phím", "Bấm nhanh phím tăng để nghe lại hoặc dừng đọc. Nhấn giữ để chỉnh âm lượng.",
        "Bấm nhanh phím tăng âm lượng để nghe lại hoặc dừng đọc. Nhấn giữ để chỉnh âm lượng.", Target.READ)

    val shotTone = Tip("shotTone", "Khi chụp ảnh", "Một bíp ngắn và một nhịp rung báo đã chụp. Tiếng trầm nhẹ báo đang chờ.",
        "Khi chụp ảnh, một tiếng bíp và một nhịp rung báo đã nhận ảnh. Tiếng trầm nhẹ báo máy đang xử lý. Bạn không cần chụp lại.",
        Target.CAPTURE, signal = HapticSignal.CAPTURE_CONFIRM)
    val resultTone = Tip("resultTone", "Khi có kết quả", "Hai bíp lên cao báo đã có kết quả. Một nhịp rung nhẹ đi kèm.",
        "Khi có kết quả. Hai bíp lên cao báo đã có kết quả. Một nhịp rung nhẹ đi kèm.", Target.PANEL, signal = HapticSignal.RESULT_READY)

    val centerTone = Tip("centerTone", "Vật ở giữa", "Hai bíp cao giống nhau và hai nhịp rung ngắn. Tín hiệu chỉ báo hướng trong ảnh.",
        "Khi vật ở giữa ảnh, bạn nghe hai tiếng bíp cao bằng nhau và cảm thấy hai nhịp rung ngắn. Máy chỉ báo hướng, không đo khoảng cách.",
        Target.SUBMIT, signal = HapticSignal.TARGET_CENTERED_PULSE)
    val slowTone = Tip("slowTone", "Lia chậm lại", "Hai bíp trầm dần và hai nhịp rung dài nhắc bạn lia chậm hơn.",
        "Khi nghe hai tiếng bíp trầm dần kèm hai nhịp rung dài, hãy dừng một chút rồi lia máy chậm hơn.",
        Target.SUBMIT, signal = HapticSignal.WARNING_DOUBLE_PULSE)
    val scanTip = Tip("scanTip", "Quét từng hướng", "Một bíp báo bắt đầu quét. Giữ yên đến khi nghe kết quả rồi đổi hướng.",
        "Hướng máy về một phía. Khi nghe một tiếng bíp, giữ yên đến khi có kết quả rồi xoay nhẹ sang hướng khác.",
        Target.SUBMIT, signal = HapticSignal.CAPTURE_CONFIRM)
    val scanQuiet = Tip("scanQuiet", "Quét từng hướng", "Giữ yên đến khi nghe kết quả rồi đổi hướng.",
        "Hướng máy về một phía. Giữ yên đến khi có kết quả rồi xoay nhẹ sang hướng khác.", Target.SUBMIT)

    val finder = Tip("finder", "Nói tên vật", "Chọn Nói dưới bên phải rồi nói tên một vật. Để gõ, chọn Tiếp.",
        "Chọn Nói ở dưới bên phải để đọc tên vật, rồi chọn Xong ở cùng vị trí. Nếu muốn gõ, chọn Hướng dẫn tiếp theo.", Target.TALK, "Nói")
    val fieldFind = Tip("fieldFind", "Gõ tên vật", "Chạm ô nhập phía trên hàng nút. Gõ tên một vật, chẳng hạn quyển sách.",
        "Ô Tên vật ở trên hàng nút. Gõ tên một vật, chẳng hạn quyển sách, rồi chọn Tìm ở giữa hàng dưới.", Target.FIELD, "Tìm")

    val speakHelp = Tip("speakHelp", "Chạm và nhấn giữ", "Giữ nút loa ở dưới bên trái để nghe hướng dẫn đầy đủ. Khi bắt đầu nghe, bạn có thể thả tay.",
        "Nút loa ở dưới bên trái. Chạm để nghe lại hoặc dừng đọc. Nhấn giữ để nghe hướng dẫn đầy đủ. Khi bắt đầu nghe, bạn có thể thả tay. Loa trên thẻ chỉ nhắc lại bước này.", Target.READ, "Nghe lại")
    val readerControls = Tip("touchReader", "Dùng TalkBack",
        "Vuốt để chọn. Chạm đúp để thực hiện. Phím âm lượng vẫn chỉnh âm lượng.",
        "Vuốt đến nút cần dùng rồi chạm đúp. Hai phím bên cạnh vẫn chỉnh âm lượng. " +
            "Ở tên chức năng, mở mục Hành động để nghe hướng dẫn đầy đủ. " +
            "Bạn cũng có thể chạm đúp rồi giữ loa dưới bên trái. Khi bắt đầu nghe, bạn có thể thả tay.",
        Target.TITLE, alternative = Target.READ)
    val auto = Tip("auto", "Tự đọc kết quả", "Loa góc trên bên phải bật hoặc tắt tự đọc. Nút loa dưới vẫn dùng được.",
        "Tự đọc ở trên bên phải. Chạm để bật hoặc tắt đọc kết quả. Nút loa dưới bên trái vẫn dùng được.", Target.AUTOMATIC, "Tự đọc")

    val ask = Tip("ask", "Hỏi bằng giọng nói", "Chọn Nói dưới bên phải. Muốn gõ, chọn Tiếp.",
        "Bạn có thể hỏi nhiều lần về ảnh vừa chụp. Chọn Nói ở dưới bên phải rồi chọn Xong khi nói xong. Nếu muốn gõ, chọn Tiếp.", Target.TALK, "Nói")
    val askField = Tip("askField", "Gõ câu hỏi", "Chạm ô nhập trên hàng nút. Gõ xong, chọn Gửi ở ngay bên phải.",
        "Ô Câu hỏi ở trên hàng nút. Gõ câu hỏi rồi chọn Gửi ở bên phải ô.", Target.FIELD, "Gửi")
    val draft = Tip("draft", "Gửi câu hỏi", "Sửa câu nếu cần. Chọn Gửi ở bên phải ô nhập.",
        "Loa trong khung hướng dẫn đọc lại câu hỏi. Sửa nếu cần rồi chọn Gửi ở bên phải ô nhập.", Target.SUBMIT, "Gửi")
    val startFind = Tip("startFind", "Bắt đầu tìm", "Kiểm tra tên rồi chọn Tìm ở giữa hàng dưới.",
        "Loa trong khung hướng dẫn đọc lại tên vật. Kiểm tra tên rồi chọn Tìm ở giữa hàng dưới.", Target.SUBMIT, "Tìm")

    val nextFind = Tip("nextFind", "Tìm tiếp", "Chọn Mở lại ở giữa để tiếp tục hoặc đổi tên vật.",
        "${DailyText.stopFind} ${DailyText.reopen} Đổi tên vật trong ô phía trên nếu cần.", Target.RESTART, "Mở lại")

    val info = Tip("info", "Mô tả cảnh", "Lời mô tả nằm ngay trên hàng nút.",
        "Kết quả nằm ngay trên hàng nút. Cuộn trong khung để đọc tiếp. Chọn Hướng dẫn tiếp theo để tìm nút nghe kết quả.", Target.PANEL, "")
    val moneyInfo = Tip("moneyInfo", "Kết quả đếm tiền", "Tổng ở trên, từng mệnh giá ở dưới. Ứng dụng không xác thực tiền thật giả.",
        "Tổng tiền ước tính. Tổng ở trên, từng mệnh giá ở dưới. Ứng dụng không xác thực tiền thật giả.", Target.PANEL)
    val incompleteMoney = Tip("incompleteMoney", "Kết quả đếm tiền", "Số tiền là ước tính. Nếu còn thiếu, hãy tách các tờ ra rồi chụp lại.",
        "Đây là số tiền ước tính. Ứng dụng không kiểm tra tiền thật giả. Nếu còn thiếu, hãy tách từng tờ rồi chụp lại.", Target.PANEL, "")
    val signInfo = Tip("signInfo", "Ý nghĩa của biển", "Nghe tên và ý nghĩa biển báo. Không dùng để quyết định sang đường.",
        "Đây là nội dung nhận được từ ảnh. Không dùng kết quả để quyết định sang đường.", Target.PANEL, "")
    val hearResult = Tip("hearResult", "Nghe lại kết quả", "Chạm loa dưới bên trái để nghe từ đầu. Chạm lại để dừng.",
        "Nghe lại kết quả. Chạm loa dưới bên trái để nghe từ đầu. Chạm lại để dừng.", Target.READ, "")
    val resize = Tip("resize", "Đổi chiều cao", "Kéo vạch lên để đọc thêm, kéo xuống để thấy ảnh.",
        "Kéo vạch ở mép trên của khung. Kéo lên để đọc thêm, kéo xuống để thấy ảnh.", Target.RESIZE, "")
    val qa = Tip("qa", "Hỏi ảnh này", "Nút dưới bên phải mở phần hỏi đáp trên chính ảnh vừa chụp.",
        "Hỏi ảnh này ở dưới bên phải. Bạn có thể đặt câu hỏi ngay trên ảnh vừa chụp.", Target.TRANSFER, "Hỏi ảnh này")

    val photo = Tip("photo", "Xem ảnh", "Mở Xem ảnh ở góc trên bên phải để phóng to hoặc lưu. Chọn Tiếp nếu muốn bỏ qua.",
        "Chọn để mở ảnh, phóng to hoặc lưu vào máy. Chọn Tiếp nếu muốn bỏ qua.", Target.PHOTO, "Xem ảnh")
    val zoomPhoto = Tip("zoomPhoto", "Phóng to ảnh", "Chọn Phóng to ở dưới bên phải. Bạn cũng có thể chạm đúp vào ảnh.",
        "Phóng to ảnh. Chọn Phóng to ở dưới bên phải hoặc mở rộng hai ngón trên ảnh. Chạm đúp để phóng to hoặc trở về kích thước ban đầu.", Target.PHOTO_ZOOM, "Phóng to")
    val dragPhoto = Tip("dragPhoto", "Di chuyển ảnh", "Kéo ảnh để xem các phần khác. Chọn Đặt lại bên dưới để xem toàn ảnh.",
        "Kéo ảnh hoặc chọn mũi tên để xem từng vùng. Đặt lại ở giữa hàng dưới đưa ảnh về kích thước ban đầu. Chọn Tiếp để xem cách lưu ảnh.", Target.PHOTO_RESET, "Đặt lại")
    val photoClose = Tip("photoClose", "Về kết quả", "Chọn Đóng ảnh ở trên bên trái để tiếp tục hướng dẫn.",
        "Đóng ảnh ở trên bên trái. Bạn sẽ về màn hình trước và vẫn giữ ảnh.", Target.BACK, "Đóng ảnh")
    val save = Tip("save", "Lưu ảnh", "Chọn Lưu ảnh rồi xác nhận. Nếu không cần lưu, chọn Tiếp.",
        "Lưu ảnh ở trên cùng bên phải. Chọn Lưu ảnh rồi xác nhận để giữ một bản trong thư viện. Không cần lưu thì chọn Tiếp.", Target.SAVE, "Lưu ảnh")

    val cancelledSave = Tip("cancelledSave", "Đã hủy lưu ảnh",
        "Chọn Đóng ảnh bên trái để tiếp tục, hoặc Lưu ảnh bên phải để thử lại.",
        "Đã hủy lưu ảnh. Chọn Đóng ảnh ở trên bên trái để tiếp tục. Muốn thử lại, chọn Lưu ảnh ở trên bên phải.",
        Target.BACK, "Đóng ảnh", alternative = Target.SAVE)

    val retake = Tip("retake", "Chụp lại", "Chọn Mở camera để chụp ảnh mới, hoặc Giữ ảnh để quay lại.",
        "Nút Chụp lại nằm ở giữa hàng dưới. Chọn Mở camera để chụp ảnh mới, hoặc chọn Giữ ảnh để quay lại.", Target.RETAKE, "Chụp lại")
    val retakeChat = Tip("retakeChat", "Đổi ảnh", "Chụp lại ở giữa. Hội thoại cũ sẽ bị xóa khi chụp ảnh mới.",
        "Chụp lại ở giữa hàng dưới. Chọn Giữ ảnh để hỏi tiếp. Khi chụp ảnh mới thành công, hội thoại cũ sẽ bị xóa.", Target.RETAKE, "Chụp lại")

    val chat = Tip("chat", "Câu trả lời", "Câu hỏi nằm bên phải. Câu trả lời ở ngay dưới. Cuộn lên để xem các câu trước.",
        "Hội thoại ở trên ô nhập. Câu hỏi nằm bên phải, câu trả lời ở ngay dưới. Cuộn lên để xem các câu trước.", Target.PANEL, "")
    val last = Tip("last", "Nghe câu mới nhất", "Chạm loa dưới bên trái để nghe lại câu trả lời gần nhất. Chạm lại để dừng.",
        "Nút Nghe lại ở dưới bên trái để đọc câu trả lời mới nhất. Nếu đang gõ, nút này đọc câu đang soạn.", Target.READ, "Nghe lại")
    val turn = Tip("turn", "Nghe từng câu", "Chạm loa cạnh câu trả lời để nghe riêng. Giữ để nghe cả câu hỏi và câu trả lời.",
        "Nghe từng câu. Chạm loa cạnh câu trả lời để nghe riêng. Giữ để nghe cả câu hỏi và câu trả lời.", Target.TURN, "")
    val fold = Tip("fold", "Thu gọn hội thoại", "Chọn Thu gọn để xem ảnh rõ hơn. Các câu vẫn được giữ lại.",
        "Thu gọn ở trên bên phải khung hội thoại. Lịch sử vẫn còn. Chọn Hội thoại để mở lại.", Target.FOLD, "Thu gọn")
    val openChat = Tip("openChat", "Mở hội thoại", "Chọn Hội thoại để xem lại các câu và tiếp tục hướng dẫn.",
        "Chọn Hội thoại ở bên phải, trên ô nhập, để xem lại các câu trước.", Target.FOLD, "Hội thoại")
    val answeredAgain = Tip("answeredAgain", "Câu trả lời mới", "Loa dưới bên trái đọc lại câu trả lời. Chọn Tiếp để xem cách đổi ảnh.",
        "Chọn Nghe lại ở dưới bên trái để nghe câu trả lời vừa rồi. Chọn Hướng dẫn tiếp theo để xem cách đổi ảnh.", Target.READ, "Nghe lại")
    val changedPhoto = Tip("changedPhoto", "Đã đổi ảnh", "Chọn Quay lại ở trên bên trái để kết thúc phần hỏi đáp.",
        "Đã chụp ảnh mới. Chọn Quay lại ở trên bên trái để kết thúc phần hỏi đáp.", Target.BACK, "Quay lại")

    val follow = Tip("follow", "Hỏi tiếp", "Chọn Nói để hỏi thêm. Nếu muốn dùng bàn phím hoặc đã hỏi xong, chọn Tiếp.",
        "Hỏi tiếp. Chọn Nói ở dưới bên phải để hỏi thêm. Nếu muốn dùng bàn phím hoặc đã hỏi xong, chọn Tiếp.", Target.TALK, "Nói")

    val exitInfo = Tip("exitInfo", "Về Trang chủ", "Chọn Quay lại ở trên bên trái. Rời đi sẽ xóa ảnh và kết quả.",
        "Quay lại ở trên bên trái. Chọn Rời đi để xóa ảnh và kết quả, hoặc Ở lại để giữ ảnh.", Target.BACK, "Quay lại")
    val exitChat = Tip("exitChat", "Rời hội thoại", "Chọn Quay lại ở trên bên trái. Rời đi sẽ xóa ảnh và hội thoại.",
        "Quay lại ở trên bên trái. Rời đi sẽ xóa ảnh và hội thoại. Chọn Ở lại để hỏi tiếp.", Target.BACK, "Quay lại")
    val exitDraft = Tip("exitDraft", "Về Trang chủ", "Chọn Quay lại ở trên bên trái rồi chọn Rời đi để xóa tên vật.",
        "Quay lại ở trên bên trái. Rời đi sẽ xóa tên vật. Chọn Ở lại để tìm tiếp.", Target.BACK, "Quay lại")
    val tracking = Tip("tracking", "Chưa có vị trí mới", "Giữ yên máy hoặc chọn Dừng tìm ở giữa hàng dưới.",
        DailyText.stale, Target.STOPFIND, "Dừng tìm")
    val docInfo = Tip("docInfo", "Nội dung trang giấy", "Cuộn trong khung để đọc các dòng tiếp theo.",
        "Cuộn trong khung để đọc các dòng tiếp theo. Chọn Tiếp để xem cách nghe lại từ đầu.", Target.PANEL, "Nghe lại")

    val settingsHome = Tip("settingsHome", "Cài đặt", "Mở bánh răng ở góc trên bên phải.",
        "Cuối cùng là Cài đặt, ở góc trên bên phải.", Target.SETTINGS, "Cài đặt")
    val settingsGuide = Tip("settingsGuide", "Hướng dẫn từng bước", "Bật để hiện gợi ý khi dùng camera. Tắt đi, bạn vẫn có nút sách trong từng chức năng.",
        "Hướng dẫn từng bước. Bật để hiện gợi ý khi dùng camera. Tắt đi, bạn vẫn có nút sách trong từng chức năng.", Target.GUIDES, "")
    val settingsReplay = Tip("settingsReplay", "Xem lại hướng dẫn", "Nút này đưa bạn về phần giới thiệu sáu chức năng. Chọn Tiếp để ở lại Cài đặt.",
        "Xem lại hướng dẫn. Nút này đưa bạn về phần giới thiệu sáu chức năng. Chọn Tiếp để ở lại Cài đặt.", Target.REPLAY, "Xem lại hướng dẫn")
    val settingsRead = Tip("settingsRead", "Tự đọc kết quả", "Khi bật, bạn nghe ngay câu trả lời. Khi tắt, chạm Nghe lại để nghe.",
        "Tự đọc kết quả. Khi bật, bạn nghe ngay câu trả lời. Khi tắt, chạm Nghe lại để nghe.", Target.AUTOMATIC, "")
    val settingsSpeed = Tip("settingsSpeed", "Tốc độ đọc", "Kéo sang phải để đọc nhanh hơn, sang trái để chậm hơn. Chọn Nghe thử để so sánh.",
        "Tốc độ đọc. Kéo thanh trượt sang phải để đọc nhanh hơn, sang trái để chậm hơn. Nút Nghe thử nằm ngay bên dưới.", Target.SPEED, "")
    val settingsVibrate = Tip("settingsVibrate", "Rung và âm báo", "Bật để nhận phản hồi khi chụp, nói và tìm vật. Tắt đi, lời hướng dẫn vẫn còn.",
        "Rung và âm báo. Một tiếng bíp báo đã nhận ảnh. Hai tiếng cao dần báo có kết quả. Khi mở hoặc tắt micrô, máy chỉ rung. Tắt âm báo, bạn vẫn nghe được lời hướng dẫn.", Target.VIBRATE, "")
    val settingsSize = Tip("settingsSize", "Cỡ chữ", "Chạm hoặc kéo trái phải trên thanh trượt. Sang phải để chữ lớn hơn, sang trái để chữ nhỏ hơn.",
        "Cỡ chữ ở đầu phần Giao diện. Chạm hoặc kéo trái phải trên thanh trượt. Sang phải để chữ lớn hơn, sang trái để chữ nhỏ hơn.", Target.SIZE, "")
    val settingsContrast = Tip("settingsContrast", "Tương phản cao", "Bật nếu bạn thấy chữ và đường viền khó phân biệt với nền.",
        "Tương phản cao. Bật nếu bạn thấy chữ và đường viền khó phân biệt với nền.", Target.CONTRAST, "")
    val settingsTheme = Tip("settingsTheme", "Chủ đề", "Chọn Sáng, Tối hoặc Tự động theo điện thoại.",
        "Chủ đề. Chọn Sáng, Tối hoặc Tự động theo điện thoại.", Target.THEME, "")
    val settingsPermissions = Tip("settingsPermissions", "Quyền ứng dụng", "Mở mục này để xem quyền camera và micrô. Chọn Tiếp nếu không cần thay đổi.",
        "Quyền ứng dụng. Mở mục này để xem quyền camera và micrô. Chọn Tiếp nếu không cần thay đổi.", Target.PERMISSIONS, "Quyền ứng dụng")
    val settingsWifi = Tip("settingsWifi", "Chỉ tải qua Wi-Fi", "Bật nếu bạn muốn tránh dùng dữ liệu di động để tải bản cập nhật.",
        "Chỉ tải qua Wi-Fi. Bật nếu bạn muốn tránh dùng dữ liệu di động để tải bản cập nhật.", Target.WIFIONLY, "Chỉ tải qua Wi-Fi")
    val settingsUpdate = Tip("settingsUpdate", "Kiểm tra cập nhật", "Ứng dụng tự kiểm tra khi mở. Chọn mục này nếu bạn muốn kiểm tra ngay.",
        "Khi vào Trang chủ, ứng dụng tự kiểm tra cập nhật. Để kiểm tra ngay, chọn Kiểm tra cập nhật ở cuối phần Hệ thống.", Target.MODELUPDATE, "Kiểm tra cập nhật")

    val permCamera = Tip("permCamera", "Camera", "Bật để chụp ảnh và tìm vật. Chạm công tắc để đổi quyền.",
        "Camera dùng để chụp ảnh và tìm vật. Chọn công tắc để cấp quyền hoặc mở cài đặt của máy.", Target.CAMERAACCESS, "")
    val permMic = Tip("permMic", "Micrô", "Bật để nói câu hỏi hoặc tên vật. Nếu tắt, bạn có thể gõ.",
        "Micrô. Bật để nói câu hỏi hoặc tên vật. Nếu tắt, bạn có thể gõ.", Target.MICACCESS, "")
    val permReturn = Tip("permReturn", "Về Cài đặt", "Chọn Quay lại ở trên bên trái để tiếp tục.",
        "Về Cài đặt. Chọn Quay lại ở trên bên trái để tiếp tục.", Target.BACK, "Quay lại")
    val finishSettings = Tip("finishSettings", "Bạn đã sẵn sàng", "Chọn Quay lại ở trên bên trái để về Trang chủ. Nút sách trong mỗi chức năng sẽ hướng dẫn lại khi cần.",
        "Bạn đã sẵn sàng. Chọn Quay lại ở trên bên trái để về Trang chủ. Nút sách trong mỗi chức năng sẽ hướng dẫn lại khi cần.", Target.BACK, "Quay lại")

    val lamp = Tip("lamp", "Đèn trợ sáng", "Khi thiếu sáng, chạm tia sét ở góc trên bên phải khung ảnh.",
        "Đèn trợ sáng ở góc trên bên phải khung camera. Chạm để bật hoặc tắt. Khi đã đủ sáng, chọn Hướng dẫn tiếp theo.", Target.LAMP, "Đèn trợ sáng")
    val settingsKeys = Tip("settingsKeys", "Phím âm lượng", "Khi bật, bấm nhanh để chụp hoặc nghe lại. Nhấn giữ để chỉnh âm lượng.",
        "Phím âm lượng. Nhấn nhanh phím giảm để chụp, gửi hoặc tìm. Phím tăng dừng đọc hoặc nghe lại. Khi đang thu âm, nhấn giảm để kết thúc, tăng để hủy. Nhấn giữ để chỉnh âm lượng.", Target.SHORTCUTS, "")
}
