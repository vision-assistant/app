package com.visionassistant.measurement

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.fixture.Encounter
import com.visionassistant.application.fixture.Journey
import com.visionassistant.application.fixture.JourneyTimeline
import com.visionassistant.domain.task.FeatureMode

/**
 * Both instrumentation and host tests use this driver. No test calls a detector,
 * submits a private action, fabricates a result, or skips a confirmation here.
 */
internal class JourneyDriver(
    private val rule: ComposeTestRule,
    private val read: () -> AssistantState,
    val timeline: JourneyTimeline,
    private val timeoutMs: Long = 120_000,
    private val observedDraft: (String) -> Unit = {},
) {
    private fun until(predicate: (AssistantState) -> Boolean) {
        rule.waitUntil(timeoutMillis = timeoutMs) {
            val state = read()
            timeline.observe(state)
            predicate(state)
        }
    }
    private fun label(text: String) = rule.onNodeWithContentDescription(text)
    private fun synchronize(step: String) {
        rule.waitForIdle()
        timeline.observe(read())
        timeline.once(step + "_compose_idle")
    }
    private fun permissionOrBlock(): Encounter = if (read().prompt == null)
        Encounter.BLOCKED else Encounter.NEEDS_CONFIRMATION

    private fun take(anchor: Boolean): Encounter? {
        val key = if (anchor) "anchor" else "answer"
        val click = label("Chụp").assertIsEnabled()
        timeline.arm(key)
        click.performClick()
        until { state ->
            val s = state.session
            state.prompt != null || s != null && !s.busy &&
                (timeline.confirmed(key) || s.notice.isNotBlank() || s.feed == Feed.FAILED)
        }
        synchronize(key)
        return if (timeline.confirmed(key)) null else permissionOrBlock()
    }

    private fun input(text: String, finder: Boolean, mic: Boolean): Encounter? {
        if (mic) {
            val control = label(if (finder) "Nói tên vật" else "Nói câu hỏi").assertIsEnabled()
            timeline.arm("mic")
            control.performClick()
            until { it.prompt != null || !it.recording && (timeline.confirmed("mic") ||
                it.session?.noticeTone in listOf(Tone.ERROR, Tone.WARNING)) }
            synchronize("mic")
            if (read().prompt != null) return Encounter.NEEDS_CONFIRMATION
            val heard = read().session
            if (heard?.hasDraft != true) return Encounter.NO_TRANSCRIPT
            observedDraft(heard.draft)
        } else {
            label(if (finder) "Tên vật cần tìm" else "Câu hỏi về ảnh").performTextReplacement(text)
            until { it.session?.hasDraft == true }
        }
        return null
    }

    private fun submit(finder: Boolean, turn: Int): Encounter? {
        val name = read().session?.search?.exactTargetName
        val control = if (finder) label(name?.let { "Tìm $it" } ?: "Tìm") else rule.onNodeWithText("Gửi")
        control.assertIsEnabled()
        val step = if (turn == 0) "answer" else "followup"
        timeline.arm(step, turn)
        control.performClick()
        until { state ->
            val s = state.session
            state.prompt != null || timeline.confirmed(step) ||
                (s != null && !s.busy && (s.notice.isNotBlank() || s.search.finderStopped))
        }
        synchronize(step)
        return if (timeline.confirmed(step)) null else permissionOrBlock()
    }

    fun run(plan: Journey, settled: (String, Workspace) -> Unit): Encounter {
        until { it.page == Page.HOME || it.setup.failed }
        check(read().page == Page.HOME && read().currentGuide == null) { "Finish setup and onboarding" }
        val control = rule.onNodeWithText(plan.homeLabel).assertIsEnabled()
        timeline.once("feature_click")
        control.performClick()
        until { it.session?.feed == Feed.READY || it.session?.feed == Feed.FAILED ||
            it.prompt != null || it.settings.access.camera != Access.GRANTED }
        if (read().session?.feed != Feed.READY) return Encounter.NO_CAMERA
        check(read().session?.mode == plan.feature)
        timeline.once("camera_ready")
        val finder = plan.feature == FeatureMode.OBJECT_FINDER
        if (!finder) take(plan.feature == FeatureMode.VQA)?.let { return it }
        if (plan.feature.usesQueryInput) {
            input(plan.typed, finder, plan.dictation)?.let { return it }
            submit(finder, 0)?.let { return it }
        }
        if (finder && read().session?.following == true) {
            // Allow smooth multi-frame pan (Left -> Center lock -> Right) to stream across YOLOE-11s before settled/stop!
            val holdEnd = android.os.SystemClock.elapsedRealtime() + 4_500L
            while (android.os.SystemClock.elapsedRealtime() < holdEnd) {
                rule.waitForIdle()
                timeline.observe(read())
                android.os.SystemClock.sleep(80)
            }
        }
        settled("answer", requireNotNull(read().session))
        if (plan.followUp.isNotEmpty()) {
            input(plan.followUp, false, false)?.let { return it }
            submit(false, 1)?.let { return it }
            settled("followup", requireNotNull(read().session))
        }
        if (finder && read().session?.following == true) {
            label("Dừng tìm").assertIsEnabled().performClick()
            until { it.session?.following == false }
            timeline.once("stopped")
        }
        return Encounter.RESULT
    }
}
