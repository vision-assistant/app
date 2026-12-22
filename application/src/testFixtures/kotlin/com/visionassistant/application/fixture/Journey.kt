package com.visionassistant.application.fixture

import com.visionassistant.application.api.AssistantState
import com.visionassistant.domain.task.FeatureMode

/** Test source set only. All interactions travel through the controls available to a real user. */
data class Journey(
    val feature: FeatureMode,
    val typed: String = "",
    val followUp: String = "",
    val dictation: Boolean = false,
) {
    init {
        require(typed.length <= 180 && followUp.length <= 180)
        require(if (feature.usesQueryInput) typed.isNotBlank() xor dictation
            else typed.isEmpty() && !dictation)
        require(followUp.isEmpty() || feature == FeatureMode.VQA && followUp.isNotBlank())
    }

    val homeLabel get() = when (feature) {
        FeatureMode.SCENE -> "Mô tả cảnh"
        FeatureMode.VQA -> "Hỏi về ảnh"
        FeatureMode.OCR -> "Đọc văn bản"
        FeatureMode.CURRENCY -> "Đếm tiền"
        FeatureMode.OBJECT_FINDER -> "Tìm vật thể"
        FeatureMode.TRAFFIC_SIGN -> "Đọc biển báo"
    }
}

enum class Encounter { RESULT, BLOCKED, NEEDS_CONFIRMATION, NO_CAMERA, NO_TRANSCRIPT }

data class Observed(val key: String, val timeUs: Long)

/**
 * This is the process clock used by StageRecord. A redraw is only an observation that
 * a view tree was drawn after a state change, never proof of presentation by SurfaceFlinger.
 */
class JourneyTimeline(private val micros: () -> Long = { System.nanoTime() / 1_000 }) {
    private val marks = linkedMapOf<String, Long>()
    private var armed: String? = null
    private var qaTurns = 0
    private var redraw: String? = null

    @Synchronized fun once(key: String) { if (!marks.containsKey(key)) marks[key] = micros() }
    @Synchronized fun snapshot() = marks.map { Observed(it.key, it.value) }
    @Synchronized fun arm(step: String, turns: Int = 0) {
        require(armed == null)
        qaTurns = turns
        armed = step
        once(step + "_click")
    }
    @Synchronized fun observe(state: AssistantState) {
        val step = armed ?: return
        val s = state.session ?: return
        val ready = when (step) {
            "anchor" -> s.chatVisible
            "mic" -> !state.recording && s.hasDraft
            else -> {
                if (s.output.isNotBlank() && (!s.asking || s.busy || s.conversation.transcript.size > qaTurns))
                    once(step + "_first_text")
                if (s.asking) !s.busy && s.conversation.transcript.size > qaTurns
                else if (s.finder) s.search.guidance != null || s.following && s.output.isNotBlank()
                else !s.busy && s.output.isNotBlank()
            }
        }
        if (ready) {
            once(step + "_state")
            redraw = step
            armed = null
        }
    }
    @Synchronized fun draw() {
        val step = redraw ?: return
        once(step + "_draw")
        redraw = null
    }
    @Synchronized fun confirmed(key: String): Boolean = key + "_state" in marks
}
