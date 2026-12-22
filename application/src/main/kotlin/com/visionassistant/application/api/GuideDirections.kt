package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.FoldLocation
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.finder.FinderRequest

/** Adapt instructions to existing controls without changing step identities. */
internal object GuideDirections {
    fun tip(state: AssistantState, route: Route, original: Tip): Tip {
        val layout = state.walk.layout
        val session = state.session
        val input = GuideInputHints.adapt(original, state.settings.guideInput)
        val step = when {
            original == GuideText.book && session != null -> input.copy(speech = "${FeatureMenu[session.mode].title}. ${input.speech}")
            original == GuideText.startFind -> finder(input, session?.search?.request)
            original == GuideText.optics -> optics(input, layout, state.settings.access.touchExploration)
            original == GuideText.askField && route == Route.CHAT -> {
                val reader = state.settings.access.touchExploration
                val body = if (reader) "Chạm đúp ô Câu hỏi về ảnh để gõ. Nếu đã hỏi xong, chọn Hướng dẫn tiếp theo để xem cách đổi ảnh."
                    else "Gõ câu hỏi vào ô bên dưới. Nếu đã hỏi xong, chọn Tiếp để xem cách đổi ảnh."
                input.copy(title = "Hỏi bằng bàn phím", heading = "Hỏi bằng bàn phím",
                    body = body, speech = "Hỏi bằng bàn phím. $body", emphasis = "")
            }
            input.target == Target.TALK && state.settings.preferences.hapticFeedback -> input.copy(
                body = input.body + " Máy rung khi bắt đầu và kết thúc thu âm.",
                speech = input.speech + " Nếu máy hỗ trợ rung, chờ một nhịp rung rồi nói. Máy rung lần nữa khi dừng nghe.",
            )
            input.signal != null && state.settings.access.touchExploration -> input.copy(
                body = input.body + " Chọn loa để nghe âm báo.",
                speech = input.speech + " Chạm đúp nút Nghe thử âm báo trong hướng dẫn để nghe thử.",
            )
            else -> input
        }
        if (route == Route.ZOOM) return photoTip(step, session?.saving)
        return if (original == GuideText.docInfo && state.settings.access.touchExploration) {
            step.copy(
                body = "Cuộn bằng hai ngón để đọc tiếp.",
                speech = "Văn bản ở trên hàng nút. Cuộn bằng hai ngón để đọc tiếp. Bước sau giúp bạn nghe lại từ đầu.",
            )
        } else if (step.target == Target.LAMP && session?.lightingAlert == LightingAlert.SWITCH && session.notice.isNotBlank()) {
            step.copy(heading = "Đèn trợ sáng", title = "Đèn trợ sáng", body = session.notice, speech = session.notice, emphasis = "")
        } else if (step.target == Target.FOLD &&
            (layout.fold == FoldLocation.IMAGE_TOP || layout.fold == FoldLocation.IMAGE_BOTTOM)) {
            val where = if (layout.fold == FoldLocation.IMAGE_TOP) "góc trên bên trái ảnh" else "góc dưới bên phải ảnh"
            val short = if (original == GuideText.fold) "Thu gọn ở $where. Các câu vẫn được giữ."
                else "Hội thoại ở $where. Chọn để mở lại."
            step.copy(body = short, speech = short + if (original == GuideText.fold)
                " Chọn Hội thoại ở cùng vị trí để mở lại lịch sử." else " Bạn có thể hỏi tiếp trên ảnh này.")
        } else step
    }

    private fun finder(input: Tip, request: FinderRequest?): Tip {
        // The detector follows a moving camera. A visual scan needs a stable frame.
        val motion = when (request) {
            is FinderRequest.Track -> "Đứng yên và lia máy chậm."
            is FinderRequest.Scan -> "Giữ máy yên đến khi nghe kết quả rồi đổi hướng."
            is FinderRequest.Confirm -> "Kiểm tra tên vật trong hộp thoại trước khi tìm."
            else -> return input
        }
        return input.copy(body = "${input.body} $motion", speech = "${input.speech} $motion")
    }

    private fun optics(tip: Tip, layout: FirstUse.Layout, reader: Boolean): Tip {
        val directions = buildList {
            if (layout.focus) add(if (reader)
                "Ở mục Camera sẵn sàng, mở Hành động để lấy nét, khóa nét ở giữa hoặc bỏ khóa."
                else tip.speech)
            if (layout.zoom) add(if (reader)
                "Ở mục Thu phóng camera, chọn Phóng to hoặc Thu nhỏ. Chạm đúp để về một lần."
                else "Chụm hoặc mở hai ngón để thu phóng. Chạm số lần phóng để về một lần.")
        }
        val words = directions.joinToString(" ")
        val body = when {
            reader || !layout.focus -> words
            !layout.zoom -> tip.body
            else -> "Chạm ảnh để lấy nét. Giữ để khóa, chạm lại để mở. Chụm hoặc mở hai ngón để thu phóng."
        }
        return tip.copy(body = body, speech = words)
    }

    private fun photoTip(tip: Tip, saving: Saving?): Tip = when {
        tip.target == Target.BACK && saving == Saving.SAVED -> tip.copy(
            title = "Đã lưu ảnh", heading = "Đã lưu ảnh",
            body = "Chọn Đóng ảnh ở trên bên trái để tiếp tục.",
            speech = "Đã lưu ảnh. Chọn Đóng ảnh ở trên bên trái để tiếp tục hướng dẫn.",
        )
        tip.target == Target.SAVE && saving == Saving.FAILED -> tip.copy(
            title = "Chưa lưu được ảnh", heading = "Chưa lưu được ảnh",
            body = "Chọn Thử lưu lại hoặc sang bước tiếp theo để đóng ảnh.",
            speech = "Chưa lưu được ảnh. Chọn Thử lưu lại ở trên bên phải, hoặc chọn Hướng dẫn tiếp theo để đóng ảnh.",
            emphasis = "Thử lưu lại",
        )
        else -> tip
    }
}
