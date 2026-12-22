package com.visionassistant.application.api

import com.visionassistant.application.api.Instructions.Step
import com.visionassistant.domain.task.FeatureMode

/** The card, its accessibility nodes and the spoken introduction all use the same steps. */
internal class GuideCardText private constructor(val title: String, val steps: List<Step>) {
    val spokenSteps get() = steps.mapIndexed { index, step -> step.numbered(index) }.joinToString(" ")
    val entry get() = "$title. $spokenSteps"

    companion object {
        private const val capture = "Chọn Chụp ở giữa hàng dưới"
        private val scene = listOf(
            Step("Hướng máy về phía trước", "Hướng mặt sau điện thoại về phía bạn muốn nghe mô tả.", "Hướng ra trước"),
            Step("Giữ máy yên", "Khép khuỷu tay sát người để giữ máy chắc hơn.", "Giữ yên"),
            Step(capture, shortLine = "Chọn Chụp"),
        )
        private val document = listOf(
            Step("Đặt giấy trên mặt phẳng", "Sờ các mép giấy rồi rút tay ra.", "Trải phẳng giấy"),
            Step("Giữ máy song song với giấy", "Đưa máy lên trên giữa trang, cách mặt giấy khoảng một gang tay rưỡi đến hai gang tay.", "Giữ máy song song"),
            Step(capture, "Nếu thiếu đầu hoặc cuối dòng, nâng máy lên một chút rồi chụp lại.", "Chọn Chụp"),
        )
        private val sign = listOf(
            Step("Dừng ở nơi an toàn", shortLine = "Đứng nơi an toàn"),
            Step("Hướng máy về biển báo", "Giữ máy ngang tầm mắt.", "Hướng vào biển"),
            Step(capture, "Không dùng kết quả để quyết định sang đường.", "Chọn Chụp"),
        )
        private val money = listOf(
            Step("Trải phẳng các tờ tiền", "Ứng dụng chỉ ước tính mệnh giá tiền Việt, không kiểm tra tiền thật giả.", "Trải phẳng tiền"),
            Step("Để các tờ cách nhau", "Giữ máy cách tiền khoảng một gang tay, tránh để tay che ống kính.", "Tách các tờ tiền"),
            Step(capture, "Nếu chưa đếm đủ, thử chụp từng tờ.", "Chọn Chụp"),
        )
        private val photo = listOf(
            Step("Hướng máy về vật cần hỏi", shortLine = "Hướng về vật"),
            Step("Giữ máy ổn định", "Cầm điện thoại bằng hai tay.", "Giữ yên"),
            Step(capture, "Khi ảnh sẵn sàng, bạn có thể hỏi nhiều câu về cùng một ảnh.", "Chọn Chụp"),
        )

        // Only fixed menu text is shared. A draft, photo or session never enters this table.
        private val shutterTips by lazy {
            FeatureMode.entries.filterNot { it == FeatureMode.OBJECT_FINDER }.associateWith { mode ->
                GuideInput.entries.associateWith { input -> shutterTip(mode, input) }
            }
        }

        fun captureTip(mode: FeatureMode, input: GuideInput): FirstUse.Tip =
            shutterTips.getValue(mode).getValue(input)

        private fun shutterTip(mode: FeatureMode, input: GuideInput): FirstUse.Tip {
            val title = when (mode) {
                FeatureMode.SCENE -> "Chụp khung cảnh"
                FeatureMode.VQA -> "Chụp ảnh để hỏi"
                FeatureMode.OCR -> "Chụp trang giấy"
                FeatureMode.CURRENCY -> "Chụp các tờ tiền"
                FeatureMode.TRAFFIC_SIGN -> "Chụp biển báo"
                FeatureMode.OBJECT_FINDER -> error("Finder has no shutter")
            }
            val steps = captureSteps(mode)
            val action = when (input) {
                GuideInput.READER -> "Vuốt đến Chụp ở giữa hàng dưới rồi chạm đúp"
                GuideInput.VOLUME -> "$capture hoặc bấm nhanh phím giảm âm lượng"
                GuideInput.TOUCH -> capture
            }
            val last = Step(action, steps.last().detail)
            val body = steps.joinToString(" ") { "${it.line}." }
            val words = steps.mapIndexed { index, step ->
                (if (index == steps.lastIndex) last else step).numbered(index)
            }.joinToString(" ")
            return FirstUse.Tip(FeatureMenu[mode].lessonId, title, body, words, FirstUse.Target.CAPTURE, "Chụp")
        }

        private fun captureSteps(mode: FeatureMode) = when (mode) {
            FeatureMode.SCENE -> scene
            FeatureMode.OCR -> document
            FeatureMode.TRAFFIC_SIGN -> sign
            FeatureMode.CURRENCY -> money
            FeatureMode.VQA -> photo
            FeatureMode.OBJECT_FINDER -> error("Finder uses the target editor")
        }

        private fun input(typing: Boolean, question: Boolean): Step {
            val what = if (question) "câu hỏi" else "tên một vật"
            if (typing) return Step("Gõ $what vào ô ngay trên hàng nút", shortLine = if (question) "Gõ câu hỏi" else "Gõ tên vật")
            val how = if (question) "hỏi" else "nói tên vật"
            return Step("Nói hoặc gõ $what", "Chọn Nói ở dưới bên phải, $how rồi chọn Xong. Bạn cũng có thể gõ vào ô ngay trên hàng nút.", "Nói hoặc gõ")
        }

        private fun question(typing: Boolean) = listOf(
            input(typing, question = true),
            Step("Chọn Gửi bên phải ô nhập", "Bạn có thể hỏi tiếp về cùng một ảnh.", "Chọn Gửi"),
        )

        private fun target(typing: Boolean, tones: Boolean): List<Step> {
            val find = if (tones) "Chọn Tìm ở giữa hàng dưới. Hai tiếng bíp cao báo vật ở giữa" else "Chọn Tìm ở giữa hàng dưới"
            val pulse = if (tones) "Lúc đó máy cũng rung hai nhịp. " else ""
            return listOf(
                input(typing, question = false),
                Step(find,
                    "${pulse}Đứng yên. Lia chậm hoặc giữ yên máy theo lời nhắc. Máy không đo khoảng cách. Chọn Dừng tìm ở cùng vị trí.",
                    "Chọn Tìm"),
            )
        }

        fun forMode(mode: FeatureMode, chat: Boolean, typing: Boolean, tones: Boolean): GuideCardText {
            val title = if (chat && mode == FeatureMode.VQA) "Ảnh đã sẵn sàng" else FeatureMenu[mode].title
            val steps = when {
                mode == FeatureMode.OBJECT_FINDER -> target(typing, tones)
                mode == FeatureMode.VQA && chat -> question(typing)
                else -> captureSteps(mode)
            }
            return GuideCardText(title, steps)
        }
    }
}
