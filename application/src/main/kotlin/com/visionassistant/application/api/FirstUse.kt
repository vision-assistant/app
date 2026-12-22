package com.visionassistant.application.api

import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.FeatureMode

/** This controller only describes the controls that exist in the live session. */
object FirstUse {
    enum class Target {
        BRAND, TITLE, OPEN, HELP, OPTICS, LAMP, CAPTURE, READ, BACK, TALK, SUBMIT, FIELD, RESTART,
        FINISH_VOICE, CANCEL_VOICE, RETRY,
        PHOTO, PHOTO_ZOOM, PHOTO_RESET, SAVE, PANEL, RESIZE, TURN, FOLD, AUTOMATIC, TRANSFER, RETAKE,
        STOPFIND, SETTINGS, GUIDES, REPLAY, SPEED, VIBRATE, SHORTCUTS, SIZE, CONTRAST, THEME,
        PERMISSIONS, WIFIONLY, MODELUPDATE, CAMERAACCESS, MICACCESS,
    }
    enum class Route {
        WELCOME, MODE_INTRO, SHOT, FIND, ASKING, FINDDRAFT, ASKDRAFT, STOPPED, RESULT, CHAT,
        CAMERA, RECORD, SEARCH, REPLACE, RETRY_CAPTURE, RETRY_QUESTION, PRESERVED,
        COLLAPSED, ZOOM, FIRSTSHOT, TRACK, DOCUMENT, AMOUNT, SIGNRESULT, SETTINGS, PERMISSIONS,
    }
    data class Tip(
        val id: String,
        val title: String,
        val body: String,
        val speech: String,
        val target: Target,
        val emphasis: String = "",
        val heading: String = title,
        val signal: HapticSignal? = null,
        val alternative: Target? = null,
    )
    /** A replay can revisit the same control on the same photo. Its callbacks belong to a new visit. */
    data class Address(
        val route: Route,
        val mode: FeatureMode?,
        val index: Int,
        val visit: Long,
        val bind: Long,
        val turn: Int,
        val step: String,
    )
    /** Capabilities of the controls in the current camera viewport, never of a guessed screen size. */
    enum class FoldLocation { HEADER, IMAGE_TOP, IMAGE_BOTTOM, NONE }
    enum class Viewer { FIT, MAGNIFIED, UNAVAILABLE }
    data class Layout(
        val photo: Boolean = true, val resize: Boolean = true, val history: Boolean = true,
        val fold: FoldLocation = FoldLocation.HEADER,
        val viewer: Viewer? = null,
        val focus: Boolean = false, val zoom: Boolean = false,
    )
    enum class ChatLesson { INITIAL, LINKED, FOLLOWED_UP, REPLACED }

    data class Walk(
        val enabled: Boolean = false, val greeting: Boolean = false, val replay: Boolean = false,
        val chapter: FeatureMode? = null, val index: Int = 0, val pass: Long = 0L,
        val layout: Layout = Layout(),
        val completed: Set<String> = emptySet(),
        /** 0 is the greeting, 1..6 orient the home tiles. Null starts hands-on use. */
        val overview: Int? = null,
        val local: Boolean = false,
        val modeIntro: Boolean = false,
        val chatLesson: ChatLesson = ChatLesson.INITIAL,
    ) {
        fun home() = if (local) Walk(pass = pass + 1) else copy(chapter = null, chatLesson = ChatLesson.INITIAL, greeting = enabled, layout = Layout(), pass = pass + 1,
            index = if (enabled) homeIndex(completed) else 0)
        fun feature(mode: FeatureMode) = if (local && mode != chapter) Walk(pass = pass + 1)
        else copy(overview = null, greeting = false, index = 0, layout = Layout(), pass = pass + 1,
            chatLesson = ChatLesson.INITIAL, chapter = mode.takeIf { enabled && it.name !in completed })
        fun settings(returning: Boolean) = copy(overview = null, greeting = false, chapter = null, pass = pass + 1,
            index = if (returning && enabled) GuidePlan.afterPermissions else 0)
        val featuresDone get() = FeatureMenu.items.all { it.mode.name in completed }
        fun earned(session: Workspace): Boolean = enabled && chapter == session.mode && when {
            session.asking -> session.conversation.transcript.isNotEmpty() || chatLesson == ChatLesson.REPLACED
            // A later audio warning can replace the notice without changing why tracking stopped.
            session.finder -> session.search.finderStopped && session.search.stopTone != Tone.ERROR
            else -> session.resultPhotoVisible
        }
    }
    data class Guide(
        val address: Address, val tip: Tip, val count: Int, val open: FeatureMode? = null,
        val overview: Int? = null, val local: Boolean = false,
    ) {
        val first get() = address.index == 0
        val last get() = address.index == count - 1
        val home get() = address.route == Route.WELCOME
        val canNext get() = !home && (!last || address.route == Route.MODE_INTRO)
        val canAdvance get() = overview != null || canNext
        val canPrevious get() = (!home || overview != null) && !first
        val finishesHere get() = (local && last && tip.target == Target.BACK && address.route != Route.ZOOM) ||
            tip.id.startsWith("access-")
        fun advance(previous: Boolean = false): Action.Guidance =
            if (overview != null) Action.BrowseHome(address, previous) else Action.NextHint(address, previous)
        fun visibleTip(linear: Boolean) = if (overview == null || overview == 0) tip
            else tip.copy(body = (if (linear) "Mục $overview" else HomeOrientation.position(overview - 1, false)) +
                ". " + tip.body)
        // The mic, tracker and recovery messages own their audio while these controls are visible.
        val automaticNarration get() = when (address.route) {
            Route.RECORD, Route.SEARCH, Route.RETRY_QUESTION, Route.RETRY_CAPTURE -> false
            Route.PRESERVED -> !first
            else -> true
        }
        /** Controls needed to finish or undo the highlighted operation without leaving its context. */
        fun allows(target: Target): Boolean {
            if (target == tip.target || target == tip.alternative) return true
            return when (target) {
                Target.BACK -> address.route == Route.ZOOM || address.route == Route.PERMISSIONS ||
                    address.route == Route.REPLACE || address.route == Route.RECORD
                Target.CANCEL_VOICE -> address.route == Route.RECORD
                Target.STOPFIND -> address.route == Route.SEARCH
                Target.FIELD -> tip.target == Target.SUBMIT || tip.target == Target.RETRY
                Target.SUBMIT -> tip.target == Target.RETRY
                Target.READ -> tip.target == Target.SUBMIT || tip.target == Target.STOPFIND
                Target.LAMP -> address.route == Route.REPLACE || address.route == Route.RETRY_CAPTURE ||
                    tip.target == Target.STOPFIND
                Target.OPTICS -> address.route == Route.REPLACE || address.route == Route.RETRY_CAPTURE
                else -> false
            }
        }

        val presentsResult get() = address.route in GuidePlan.resultRoutes
        val readsDraft get() = last && (address.route == Route.ASKDRAFT || address.route == Route.FINDDRAFT)
        fun narration(linear: Boolean, left: Boolean, touch: Boolean): String {
            if (overview != null) return HomeOrientation.speak(this, linear, touch)
            if (home && open != null) {
                val place = HomeOrientation.position(address.index, linear)
                return "${tip.title}. $place. ${tip.speech}"
            }
            if (tip.target != Target.PHOTO) return tip.speech
            val side = if (left) "trái" else "phải"
            return "Xem ảnh ở góc trên bên $side của khung ảnh. ${tip.speech}"
        }
    }

    const val welcome = "Chào bạn! Mình là Trợ lý thị giác."
    const val talkBackHomeHint = "Vuốt sang phải để chuyển mục, chạm đúp để mở. Nếu máy hỗ trợ, chạm hai ngón để tạm dừng lời đọc. Hai phím bên cạnh vẫn chỉnh âm lượng."
    const val replay = "Nút loa nhắc lại bước này. Chọn Bỏ qua nếu bạn đã quen."
    val bootTips = listOf(
        "Trong lúc chờ, bạn có thể làm quen với vài mẹo nhỏ.",
        "Bạn có thể nghe kết quả mà không cần nhìn màn hình.",
        "Khi đọc chữ, giữ máy song song với trang giấy.",
        "Bạn có thể hỏi nhiều câu về cùng một ảnh.",
        "Loa cạnh câu trả lời chỉ đọc riêng câu đó.",
        "Nói tên vật muốn tìm rồi lia máy thật chậm.",
        "Đổi cỡ chữ và tốc độ đọc trong Cài đặt.",
    )

    fun homeIndex(completed: Set<String>): Int {
        val index = FeatureMenu.items.indexOfFirst { it.mode.name !in completed }
        return if (index < 0) FeatureMenu.items.size else index
    }

    internal fun lookup(state: AssistantState): Guide? {
        val route = GuidePlan.route(state) ?: return null
        val session = state.session
        val mode = session?.mode
        if (route == Route.WELCOME && state.walk.overview != null) return HomeOrientation.at(state.walk, state.settings.access.mic.prefersTyping)
        if (route == Route.MODE_INTRO) return ModeOrientation.start(state, requireNotNull(session))
        val steps = GuidePlan.steps(state, route)
        if (steps.isEmpty()) return null
        val index = state.walk.index.coerceIn(0, steps.lastIndex)
        val step = steps[index]
        val id = step.id
        val address = Address(route, mode, index, state.walk.pass, session?.bindGeneration ?: 0L,
            session?.conversation?.latestTurn ?: 0, id)
        val tile = if (route == Route.WELCOME) FeatureMenu.items.getOrNull(index)?.mode else null
        val located = GuideDirections.tip(state, route, step)
        return Guide(address, located, steps.size, tile, local = state.walk.local)
    }
}
val AssistantState.currentGuide get() = FirstUse.lookup(this)

/** Keep the same instruction across rotation if its control still exists. */
fun AssistantState.withGuideLayout(event: Action.GuideLayout): AssistantState {
    val active = session ?: return this
    val old = currentGuide ?: return this
    if (old.address.route == FirstUse.Route.MODE_INTRO || recording || active.following || active.replacement) return this
    if (event.bind != active.bindGeneration || event.mode != active.mode ||
        active.zoomed != (event.layout.viewer != null) || event.layout == walk.layout
    ) return this
    val next = copy(walk = walk.copy(layout = event.layout))
    val steps = GuidePlan.steps(next, old.address.route)
    val desired = when {
        old.tip.target == FirstUse.Target.PHOTO_RESET && event.layout.viewer == FirstUse.Viewer.FIT -> GuideText.save.id
        else -> old.tip.id
    }
    val same = steps.indexOfFirst { it.id == desired }
    val index = if (same >= 0) same else old.address.index.coerceAtMost(steps.lastIndex.coerceAtLeast(0))
    return if (index == walk.index) next else next.copy(walk = next.walk.copy(index = index))
}
