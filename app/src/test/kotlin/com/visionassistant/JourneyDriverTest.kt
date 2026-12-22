package com.visionassistant

import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.FinderRequest
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.ConversationState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.fixture.Encounter
import com.visionassistant.application.fixture.Journey
import com.visionassistant.application.fixture.JourneyTimeline
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.measurement.JourneyDriver
import com.visionassistant.presentation.shell.AssistantApp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scripted state is used solely to verify driver selectors and observation semantics.
 * These never appear in a benchmark directory, an installed app or a device result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w390dp-h844dp-mdpi", application = android.app.Application::class)
class JourneyDriverTest {
    @get:Rule val rule = createComposeRule()
    private val home = AssistantState(
        page = Page.HOME,
        settings = SettingsState(
            preferences = AppPreferences(showGuides = false, hasSeenIntro = true),
            access = DeviceAccess(Access.GRANTED, Access.GRANTED),
        ),
        setup = StartupState(
        progress = ProvisionProgress(ProvisionStatus.READY, 100),
        smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS })),
    )
    private val vault = FrameBufferVault()
    private val image = vault.replace(FrameBuffer(16, 16, ByteArray(16 * 16 * 3), 1L, 1L))
    private var page by mutableStateOf(home)
    private var failedCapture = false
    private val actions = mutableListOf<Action>()

    private fun respond(action: Action) {
        actions += action
        if (action is Action.Open) {
            page = home.copy(page = Page.FEATURE, session = Workspace(action.mode, feed = Feed.READY))
            return
        }
        val s = page.session ?: return
        val updated = when (action) {
            Action.Capture -> when {
                failedCapture -> s.copy(notification = WorkspaceNotice.Message("Ảnh tối."), noticeTone = Tone.WARNING)
                s.asking -> s.copy(photoId = image)
                else -> s.copy(photoId = image, output = "Một kết quả.")
            }
            is Action.Edit -> s.copy(
                draft = action.value,
                search = s.search.copy(request = if (s.finder) FinderRequest.Track(TargetLexiconMatch(0, "cốc", "cup", "cốc")) else FinderRequest.Empty),
            )
            Action.Record -> s.copy(draft = if (s.finder) "cốc" else "Có gì ở đây?")
            Action.Submit -> if (s.finder) s.copy(operation = Operation.FINDING, output = "Bên trái.")
                else s.copy(
                    draft = "",
                    conversation = s.conversation.copy(
                        transcript = s.conversation.transcript +
                        ConversationTurn(s.conversation.transcript.size + 1, s.draft, "Lượt " + (s.conversation.transcript.size + 1)),
                    ),
                )
            Action.StopFinding -> s.copy(operation = Operation.IDLE, search = s.search.copy(stopTone = Tone.NORMAL))
            else -> s
        }
        page = page.copy(session = updated)
    }

    @Test fun sixFlowsFollowVisibleControlsAndNeverSkipSubmission() {
        rule.setContent { WithPhotoDecoder(vault.reader) { AssistantApp(page, ::respond) { Box(it) } } }
        val plans = listOf(Journey(FeatureMode.SCENE), Journey(FeatureMode.CURRENCY),
            Journey(FeatureMode.TRAFFIC_SIGN), Journey(FeatureMode.OCR),
            Journey(FeatureMode.VQA, "Màu gì?", "Còn bên trái?"), Journey(FeatureMode.VQA, dictation = true),
            Journey(FeatureMode.OBJECT_FINDER, "cốc"), Journey(FeatureMode.OBJECT_FINDER, dictation = true))
        for (plan in plans) {
            rule.runOnIdle { actions.clear(); page = home }
            val events = JourneyTimeline()
            val answers = mutableListOf<String>()
            val drafts = mutableListOf<String>()
            val driver = JourneyDriver(rule, { page }, events, 5_000, drafts::add)
            val outcome = driver.run(plan) { _, s -> answers.add(s.replayText) }
            assertEquals(plan.feature.name, Encounter.RESULT, outcome)
            assertEquals(if (plan.followUp.isBlank()) 1 else 2, answers.size)
            assertTrue(answers.none { it.isBlank() })
            assertEquals(plan.feature.usesQueryInput, Action.Submit in actions)
            assertEquals(plan.feature != FeatureMode.OBJECT_FINDER, Action.Capture in actions)
            assertEquals(plan.feature == FeatureMode.OBJECT_FINDER, Action.StopFinding in actions)
            assertEquals(plan.dictation, Action.Record in actions)
            assertEquals(if (plan.dictation) 1 else 0, drafts.size)
            if (plan.followUp.isNotBlank()) assertEquals(listOf("Lượt 1", "Lượt 2"), answers)
            val stream = events.snapshot()
            assertTrue(stream.zipWithNext().all { it.first.timeUs <= it.second.timeUs })
            assertEquals(1, stream.count { it.key == "answer_state" })
            assertFalse(stream.any { it.key.endsWith("_draw") })
        }
        rule.runOnIdle { actions.clear(); failedCapture = true; page = home }
        val blocked = JourneyDriver(rule, { page }, JourneyTimeline(), 5_000)
        assertEquals(Encounter.BLOCKED, blocked.run(Journey(FeatureMode.VQA, "Gì?")) { _, _ -> fail() })
        assertFalse(Action.Submit in actions)
    }

    @Test fun repeatedDrawAndAnOlderAnswerCannotSatisfyAnotherTurn() {
        var tick = 0L
        val events = JourneyTimeline { ++tick }
        val first = Workspace(
            FeatureMode.VQA,
            photoId = image,
            conversation = ConversationState(
                transcript = listOf(ConversationTurn(1, "trái?", "cốc")),
            ),
        )
        events.arm("followup", turns = 1)
        events.observe(home.copy(session = first))
        events.draw()
        assertEquals(1, events.snapshot().size)
        events.observe(home.copy(session = first.copy(
            conversation = first.conversation.copy(
                transcript = first.conversation.transcript +
                ConversationTurn(2, "phải?", "bàn"),
            ),
        )))
        assertTrue(events.confirmed("followup"))
        events.draw()
        events.draw()
        assertEquals(listOf("followup_click", "followup_state", "followup_draw"), events.snapshot().map { it.key })
    }

    @Test fun taskInputsAreExplicitAndUnambiguous() {
        for (invalid in listOf<() -> Journey>(
                { Journey(FeatureMode.VQA) },
                { Journey(FeatureMode.OBJECT_FINDER, "cốc", dictation = true) },
                { Journey(FeatureMode.CURRENCY, typed = "100") },
                { Journey(FeatureMode.OBJECT_FINDER, "cốc", "gì?") })) {
            assertThrows(IllegalArgumentException::class.java) { invalid() }
        }
    }
}
