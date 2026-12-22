package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.finder.TrackingHint

/** The dock and its guide must agree even if camera access changes during a stopped search. */
val AssistantState.needsCameraRecovery: Boolean
    get() = session?.let { active ->
        !active.frozen && (settings.access.camera != Access.GRANTED || active.requiresPreview && active.feed == Feed.FAILED)
    } == true

/** Controls for temporary states. The normal lesson resumes when the operation ends. */
internal object SessionHints {
    fun camera(state: AssistantState): Tip {
        val active = requireNotNull(state.session)
        val access = state.settings.access.camera
        val status = Instructions.cameraStatus(active, access)
        val help = Instructions.cameraHelp(active, access)
        val target = when (access) {
            Access.GRANTED -> Target.RESTART
            Access.UNAVAILABLE -> Target.BACK
            Access.BLOCKED, Access.REQUEST -> Target.CAMERAACCESS
        }
        val action = if (state.settings.access.touchExploration) " Chạm đúp để chọn." else ""
        return Tip("camera-${access.name}", status.removeSuffix("."), help, "$status $help$action", target)
    }

    private const val finish = "Nói xong, chọn Xong ở dưới bên phải. Chọn Hủy ở giữa để dừng."
    val record = Tip("record", "Đang nghe", finish, finish, Target.FINISH_VOICE, "Xong")

    val replace = Tip("replace", "Chụp ảnh mới", "Chọn Chụp để thay ảnh. Quay lại để giữ ảnh cũ.",
        "Nếu máy hỗ trợ, bạn có thể lấy nét và thu phóng. Chọn Chụp ở giữa hàng dưới để thay ảnh. Quay lại ở trên bên trái để giữ ảnh cũ.",
        Target.CAPTURE, "Chụp")
    val retryCapture = Tip("retryCapture", "Thử chụp lại", "Chỉnh máy theo lời nhắc rồi chọn Chụp ở giữa hàng dưới.",
        "Chỉnh máy theo lời nhắc rồi chọn Chụp ở giữa hàng dưới để thử lại.", Target.CAPTURE, "Chụp")
    val retryQuestion = Tip("retryAnswer", "Gửi lại câu hỏi", "Chọn Gửi lại hoặc nhập câu khác vào ô bên dưới.",
        "Chọn Gửi lại để hỏi câu trước. Bạn cũng có thể sửa câu đang soạn rồi chọn Gửi.", Target.RETRY, "Gửi lại")

    val keep = Tip("preserved", "Vẫn giữ ảnh trước", "Chọn Chụp lại để thử lần nữa. Chọn Tiếp để dùng ảnh cũ.",
        "Ảnh mới chưa dùng được. Chọn Chụp lại ở giữa hàng dưới để thử lần nữa. Chọn Tiếp để dùng ảnh cũ.",
        Target.RETAKE, "Chụp lại")

    private fun stop(id: String, title: String, advice: String): Tip {
        val instruction = "$advice Chọn Dừng tìm ở giữa hàng dưới."
        return Tip(id, title, instruction, instruction, Target.STOPFIND, "Dừng tìm")
    }
    private const val resumeSearch = "Nghe xong, chọn Tiếp tục ở dưới bên trái. Chọn Dừng tìm ở giữa để kết thúc."
    private val paused = Tip("resumeSearch", "Đã tạm dừng tìm", resumeSearch, resumeSearch, Target.READ, "Tiếp tục")
    private val waiting = stop("checkFrame", "Đang kiểm tra", "Giữ yên máy và nghe lời nhắc.")
    private val scanning = stop("scanStop", "Đang quét", "Giữ yên máy. Nghe kết quả rồi đổi hướng.")
    private val centered = stop("centerStop", "Vật ở giữa", "Giữ yên máy.")
    private val lost = stop("lost", "Chưa thấy vật", "Đứng yên và lia chậm sang hướng khác.")
    private val tracking = stop("listenFind", "Đang tìm vật", "Lia chậm theo hướng được báo.")

    fun search(state: AssistantState): Tip {
        val session = requireNotNull(state.session)
        val guidance = session.search.guidance
        return when {
            state.searchPausedForReader -> paused
            session.noticeTone != Tone.NORMAL || guidance?.hint == TrackingHint.VERIFYING -> waiting
            session.search.sonarTargetVi != null -> scanning
            guidance?.zone == SpatialZone.CENTER -> centered
            guidance?.zone == SpatialZone.NOT_FOUND -> lost
            else -> tracking
        }
    }

    fun stopped(session: Workspace): List<Tip> {
        val reopen = when {
            session.noticeTone == Tone.NORMAL && session.draft.isNotBlank() -> GuideText.nextFind.copy(
                body = "Chọn Mở lại ở giữa để tìm vật khác. Chọn Tiếp để trở về.",
                speech = "Chọn Mở lại ở giữa để tìm vật khác. Chọn Tiếp để xem cách trở về Trang chủ.",
            )
            session.noticeTone == Tone.NORMAL || session.notice.isBlank() -> GuideText.nextFind
            else -> GuideText.nextFind.copy(
                title = "Đã dừng tìm", heading = "Đã dừng tìm",
                body = "${session.notice} Chọn Mở lại để thử lại.",
                speech = Instructions.cameraDirections(session, Access.GRANTED),
            )
        }
        return if (session.draft.isBlank()) listOf(reopen) else listOf(reopen, GuideText.exitDraft)
    }
}
