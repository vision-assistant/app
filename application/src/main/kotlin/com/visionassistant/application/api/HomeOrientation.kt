package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Address
import com.visionassistant.application.api.FirstUse.Guide
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.domain.task.FeatureMode

/** Announce positions in the actual order of the home menu before opening a camera or asking for access. */
internal object HomeOrientation {
    private val greeting = Tip(
        "welcome", "Chào bạn!", "Mình là Trợ lý thị giác. Cùng làm quen với sáu chức năng trên Trang chủ nhé.",
        FirstUse.welcome, Target.BRAND,
    )

    fun purpose(mode: FeatureMode, typing: Boolean = false) = when (mode) {
        FeatureMode.SCENE -> "Nghe mô tả những gì ở trước mặt bạn."
        FeatureMode.VQA -> "Chụp một ảnh rồi hỏi nhiều câu về ảnh đó."
        FeatureMode.OCR -> "Chụp trang giấy để nghe nội dung văn bản."
        FeatureMode.CURRENCY -> "Nghe mệnh giá và tổng số tiền Việt ước tính."
        FeatureMode.OBJECT_FINDER -> if (typing) "Gõ tên vật để nghe hướng tìm trong khung hình."
            else "Nói hoặc gõ tên vật để nghe hướng tìm trong khung hình."
        FeatureMode.TRAFFIC_SIGN -> "Nghe nội dung biển báo. Chỉ dùng khi đã đứng ở nơi an toàn."
    }

    fun position(index: Int, linear: Boolean): String {
        if (linear) return listOf("Mục đầu tiên", "Mục thứ hai", "Mục thứ ba", "Mục thứ tư", "Mục thứ năm", "Mục thứ sáu")[index]
        val row = when (index / 2) {
            0 -> "Hàng đầu tiên"
            1 -> "Hàng thứ hai"
            else -> "Hàng thứ ba"
        }
        return row + if (index % 2 == 0) ", bên trái" else ", bên phải"
    }

    fun at(walk: FirstUse.Walk, typing: Boolean = false): Guide {
        val index = requireNotNull(walk.overview)
        val entry = FeatureMenu.items.getOrNull(index - 1)
        val tip = if (index == 0) greeting else {
            val item = requireNotNull(entry)
            val body = purpose(item.mode, typing)
            Tip("tour-${item.lessonId}", item.title, body, body, Target.OPEN)
        }
        val address = Address(Route.WELCOME, null, index, walk.pass, bind = 0L, turn = 0, step = tip.id)
        return Guide(address, tip, FeatureMenu.items.size + 1, entry?.mode, overview = index)
    }

    fun speak(guide: Guide, linear: Boolean, touch: Boolean): String {
        if (!guide.first) {
            val place = position(guide.address.index - 1, linear)
            return "${guide.tip.title}. $place. ${guide.tip.speech}"
        }
        val layout = if (linear) "Sáu chức năng xếp thành danh sách. Mình sẽ giới thiệu từ mục đầu tiên."
            else "Sáu chức năng xếp thành ba hàng, mỗi hàng hai nút. Mình sẽ giới thiệu từ hàng đầu tiên, bên trái."
        val next = if (touch) "${FirstUse.talkBackHomeHint} Chọn Hướng dẫn tiếp theo để nghe từng mục."
            else "Bạn cứ nghe hết sáu mục rồi cùng mình thực hành nhé."
        return "${FirstUse.welcome} $layout $next ${FirstUse.replay}"
    }
}
