package com.visionassistant.application.api

import com.visionassistant.application.api.FirstUse.Address
import com.visionassistant.application.api.FirstUse.Guide
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.FirstUse.Tip
import com.visionassistant.domain.task.FeatureMode

/** An explicit replay borrows the current workspace. It never initializes the camera or clears a draft. */
val AssistantState.modeGuideAction: Action.OpenModeGuide?
    get() {
        val active = session ?: return null
        if (page != Page.FEATURE || !foreground || !setup.ready || walk.enabled || prompt != null ||
            recording || waitingForVision || active.busy || active.following || active.lightBusy || active.zoomed ||
            active.replacement || active.previousResult) return null
        return Action.OpenModeGuide(active.mode, active.bindGeneration)
    }

internal object ModeOrientation {
    fun start(state: AssistantState, session: Workspace): Guide {
        val mode = session.mode
        val key = FeatureMenu[mode].lessonId
        val name = FeatureMenu[mode].title
        val purpose = HomeOrientation.purpose(mode, state.settings.access.mic.prefersTyping)
        if (state.needsCameraRecovery) {
            val access = state.settings.access.camera
            val reason = Instructions.cameraStatus(session, access)
            val recovery = Instructions.cameraHelp(session, access)
            val step = Tip("access-$key", name, "$reason Chọn Hướng dẫn tiếp theo để quay lại. $recovery",
                "$name. $reason Chọn Hướng dẫn tiếp theo để quay lại. $recovery", Target.TITLE)
            return Guide(Address(Route.MODE_INTRO, mode, 0, state.walk.pass, session.bindGeneration, 0, step.id), step, 1, local = true)
        }
        val next = when {
            session.search.finderStopped -> "Bạn đang dừng tìm. Mình sẽ chỉ cách tìm tiếp."
            session.hasDraft -> "Nội dung bạn vừa nhập vẫn ở đây."
            session.chatVisible -> "Bạn có thể hỏi tiếp trên ảnh đang mở."
            session.resultPhotoVisible -> "Mình sẽ chỉ cách dùng kết quả trên ảnh đang mở."
            mode == FeatureMode.OBJECT_FINDER -> "Mình sẽ chỉ cách nhập tên rồi bắt đầu tìm."
            else -> "Mình sẽ chỉ cách chụp và nghe kết quả."
        }
        val introduction = Tip("help-$key", name, "$purpose $next",
            "$name. $purpose $next Chọn Hướng dẫn tiếp theo để bắt đầu.", Target.TITLE)
        // Explain earlier actions without pointing at a shutter, text field or microphone that is absent now.
        val steps = buildList {
            add(introduction)
            val typing = state.settings.access.mic.prefersTyping
            if (session.frozen && !session.finder) {
                val start = GuideCardText.captureTip(mode, state.settings.guideInput)
                add(review("framing-$key", "Cách chụp ảnh", "Ảnh này vẫn được giữ. Lần sau, " +
                    start.body.replaceFirstChar { it.lowercase() },
                    "Ảnh này vẫn được giữ. Lần sau, " + start.speech.replaceFirstChar { it.lowercase() }))
            }
            if (session.chatVisible) {
                val input = if (typing) "Gõ câu hỏi vào ô nhập." else "Chọn Nói hoặc gõ câu hỏi vào ô nhập."
                add(review("asking", "Cách đặt câu hỏi", "$input Kiểm tra rồi chọn Gửi. Bạn có thể hỏi tiếp trên cùng một ảnh.",
                    Instructions.spokenGuide(session, state.settings.access.mic)))
            }
            if (session.finder && (session.hasDraft || session.search.finderStopped)) {
                val input = if (typing) "Gõ tên vật" else "Nói hoặc gõ tên vật"
                add(review("target", "Cách tìm vật", "$input rồi chọn Tìm ở giữa hàng dưới. Chọn Dừng tìm ở cùng vị trí.",
                    Instructions.spokenGuide(session, state.settings.access.mic, state.settings.preferences.hapticFeedback)))
            }
        }
        val index = state.walk.index.coerceIn(0, steps.lastIndex)
        val tip = steps[index]
        val address = Address(Route.MODE_INTRO, mode, index, state.walk.pass, session.bindGeneration, 0, tip.id)
        return Guide(address, tip, steps.size, local = true)
    }

    private fun review(id: String, title: String, body: String, speech: String) =
        Tip("review-$id", title, body, "$speech Chọn Hướng dẫn tiếp theo để tiếp tục.", Target.TITLE)
}
