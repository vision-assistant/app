package com.visionassistant.presentation.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FinderState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.PlaybackState
import com.visionassistant.application.api.ReaderCue
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.VolumeButton
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.volumeBinding
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.sign.TrafficSignMatch
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.DenominationCount
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.task.result.ValidatedBanknote
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.presentation.design.AssistantTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w320dp-h720dp-mdpi", application = android.app.Application::class)
class PresentationAndFormatterTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun resultTextCompliesWithSafetyAndNoRawConfidenceRules() {
        FeatureMode.entries.forEach { mode ->
            val guideSteps = Instructions.guide(Workspace(mode))
            assertTrue(guideSteps.isNotEmpty())
            guideSteps.forEach { step ->
                assertFalse(step.line.contains(Regex("""\bF[1-6]\b""")))
                assertFalse(step.line.contains("FR-"))
            }
        }

        // Blocked traffic light class remains strictly refused without emitting unsafe crossing advice
        val lightRefusal = ResultText.final(
            FeatureMode.TRAFFIC_SIGN,
            TaskOutput(signResult = SignResult.SafetyLightBlocked, isFinal = true),
        )
        assertEquals("Không xác định trạng thái đèn giao thông. Không dùng ứng dụng để sang đường.", lightRefusal)

        // Upgraded IQA guidance messages for finger occlusion and global backlight overexposure
        val occludedMsg = Instructions.quality(IqaIssue.LENS_OCCLUDED_CHECK_FINGER)
        assertTrue(occludedMsg.contains("che", ignoreCase = true))
        val overexposedMsg = Instructions.quality(IqaIssue.OVEREXPOSED_BACKLIGHT)
        assertTrue(overexposedMsg.contains("quá sáng", ignoreCase = true))

        // Traffic sign formatting omits raw confidence percentages and boilerplate disclaimers
        val partialSignText = ResultText.final(
            FeatureMode.TRAFFIC_SIGN,
            TaskOutput(
                signResult = SignResult.RoadSignsDetected(
                    listOf(
                        TrafficSignMatch(
                            DetectionBox(999, "Unknown", 0.83f, RectNorm(0.1f, 0.1f, 0.4f, 0.4f)),
                            signInfo = null,
                        )
                    )
                ),
                isFinal = true,
            ),
        )
        assertEquals("Chưa xác định được biển.", partialSignText)
        assertFalse(partialSignText.contains("%"))

        val knownSignText = ResultText.final(
            FeatureMode.TRAFFIC_SIGN,
            TaskOutput(
                signResult = SignResult.RoadSignsDetected(
                    listOf(
                        TrafficSignMatch(
                            DetectionBox(0, "No Entry", 0.95f, RectNorm(0.1f, 0.1f, 0.4f, 0.4f)),
                            SignEntry(0, "No Entry", "P.102", "Biển cấm", "Cấm đi ngược chiều", "Không đi vào."),
                        )
                    )
                ),
                isFinal = true,
            ),
        )
        assertFalse(knownSignText.contains("%"))
        assertFalse(knownSignText.contains("tham khảo", ignoreCase = true))
        assertTrue(knownSignText.contains("Cấm đi ngược chiều"))

        // Partial VND sum and undetermined non-zero reporting
        val partial = ResultText.currency(
            CurrencyResult(
                outcome = TallyOutcome.PARTIAL_SUM_WITH_WARNING,
                totalConfirmedVnd = 50_000L,
                confirmedNotes = listOf(ValidatedBanknote(50_000L, 0.9f, RectNorm(0f, 0f, 0.3f, 0.3f))),
                denominationCounts = listOf(DenominationCount(50_000L, 1)),
                ambiguousNoteCount = 1,
            )
        )
        assertTrue(partial.contains("1 tờ 50.000 đồng"))
        assertTrue(partial.contains("Tạm tính 50.000 đồng"))

        val allAmbiguous = ResultText.currency(
            CurrencyResult(
                outcome = TallyOutcome.UNDETERMINED_NO_ZERO_SUM,
                totalConfirmedVnd = 0L,
                confirmedNotes = emptyList(),
                denominationCounts = emptyList(),
                ambiguousNoteCount = 2,
            )
        )
        assertFalse(allAmbiguous.contains(": 0 đồng"))
        assertTrue(allAmbiguous.contains("Chưa xác định được tổng tiền"))
    }

    @Test
    fun volumeBindingsYieldToTalkBackAndMapDownUpCorrectly() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val workspace = Workspace(FeatureMode.SCENE, feed = Feed.READY, bindGeneration = 1L)
        val activeState = AssistantState(
            page = Page.FEATURE,
            foreground = true,
            setup = readySetup,
            session = workspace,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(volumeShortcuts = true),
            ),
        )
        assertEquals(Action.Capture, activeState.volumeBinding(VolumeButton.DOWN)?.command)
        assertEquals(Action.ToggleSpeech, activeState.volumeBinding(VolumeButton.UP)?.command)

        val talkBackState = activeState.copy(
            settings = activeState.settings.copy(
                access = activeState.settings.access.copy(touchExploration = true),
            ),
        )
        assertNull(talkBackState.volumeBinding(VolumeButton.DOWN))
        assertNull(talkBackState.volumeBinding(VolumeButton.UP))
    }

    @Test
    fun r6_assistantThemePreserves200PercentOsFontScaleWithoutClampingAndRenders320dpSettings() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val stepState = mutableIntStateOf(AppPreferences.MIN_FONT_SCALE_STEP)
        val pageState = mutableStateOf(Page.FEATURE)
        val scalesByStep = mutableMapOf<Int, Float>()
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            val step = stepState.intValue
            val page = pageState.value
            val state = AssistantState(
                page = page,
                foreground = true,
                setup = readySetup,
                session = if (page == Page.SETTINGS) null else Workspace(FeatureMode.SCENE, feed = Feed.READY, bindGeneration = 1L),
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(fontScaleStep = step, showGuides = false, hasSeenIntro = true),
                ),
            )
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, 2.0f)) {
                AssistantApp(state = state, send = {}) { mod ->
                    val currentStep = stepState.intValue
                    scalesByStep[currentStep] = LocalDensity.current.fontScale
                    Box(mod)
                }
            }
        }
        val observedScales = mutableListOf<Float>()
        for (step in AppPreferences.MIN_FONT_SCALE_STEP..AppPreferences.MAX_FONT_SCALE_STEP) {
            stepState.intValue = step
            composeRule.waitForIdle()
            val observed = scalesByStep[step]
            assertNotNull("Step $step must compose inside AssistantTheme", observed)
            assertEquals(
                "Step $step must preserve 2.0f inside AssistantTheme",
                2.0f,
                observed!!,
                0.0001f,
            )
            observedScales.add(observed)
        }
        assertEquals(List(6) { 2.0f }, observedScales)

        pageState.value = Page.SETTINGS
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Cài đặt", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Chỉ tải qua Wi-Fi", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Kiểm tra cập nhật", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun settingsAccessibilityLabelsAndNarrowLayoutsRespectBlindUxContracts() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val initialSettings = AssistantState(
            page = Page.SETTINGS,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                preferences = AppPreferences(fontScaleStep = 2, showGuides = false, hasSeenIntro = true),
            ),
        )
        val uiState = mutableStateOf(initialSettings)
        val viewWidthDp = mutableIntStateOf(320)
        val viewHeightDp = mutableIntStateOf(720)
        val osScale = mutableStateOf(1.0f)

        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, osScale.value)) {
                Box(androidx.compose.ui.Modifier.requiredSize(viewWidthDp.intValue.dp, viewHeightDp.intValue.dp)) {
                    AssistantApp(state = uiState.value, send = {}) { Box(it) }
                }
            }
        }

        // Announce the selected step and percentage without reading a literal slash.
        composeRule.onNode(
            hasText("Cỡ chữ", substring = true),
            useUnmergedTree = false,
        ).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Mức 3 trên 6, 115 phần trăm."),
        )

        // Bug #2: Language footer avoids reading raw middle-dot symbol.
        composeRule.onNodeWithText("Ngôn ngữ · Tiếng Việt")
            .performScrollTo()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf("Ngôn ngữ: Tiếng Việt"),
                ),
            )

        // Bug #9: Settings header must not reserve 50dp dead placeholder when GuideBookmark is not tucked.
        val settingsTitle = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Cài đặt"),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        assertTrue(
            "Settings heading width (${settingsTitle.boundsInRoot.width}px) must use freed space when !tucked",
            settingsTitle.boundsInRoot.width >= 230f,
        )

        // Bug #5: Dock items keep >= 4dp horizontal padding on 320dp viewport at 2.0x scale.
        osScale.value = 2.0f
        viewWidthDp.intValue = 320
        viewHeightDp.intValue = 720
        uiState.value = AssistantState(
            page = Page.FEATURE,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.REQUEST, Access.GRANTED),
                preferences = AppPreferences(fontScaleStep = 4, showGuides = false, hasSeenIntro = true),
            ),
            session = Workspace(FeatureMode.SCENE, feed = Feed.OPENING),
        )
        composeRule.waitForIdle()
        val permButton = composeRule.onNode(
            hasContentDescription("Cấp quyền camera"),
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val permLabel = composeRule.onNode(
            hasAnyAncestor(hasContentDescription("Cấp quyền camera")) and SemanticsMatcher.expectValue(SemanticsProperties.TestTag, "dock-label"),
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Dock label (${permLabel.left}..${permLabel.right}) must keep >= 4dp inset inside button (${permButton.left}..${permButton.right})",
            permLabel.left >= permButton.left + 3.5f && permLabel.right <= permButton.right - 3.5f,
        )

        // Bug #4b: Tight GuideCard at 2.0x keeps scrollable body/heading instead of dropping body = null.
        osScale.value = 2.0f
        viewWidthDp.intValue = 320
        viewHeightDp.intValue = 420
        uiState.value = AssistantState(
            page = Page.HOME,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(fontScaleStep = 4, showGuides = true, hasSeenIntro = false),
            ),
            walk = FirstUse.Walk(enabled = true).home(),
        )
        composeRule.waitForIdle()
        val guideCopy = composeRule.onNodeWithTag("guideCopy", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(
            "GuideCopy must support verticalScroll when constrained",
            guideCopy.config.getOrNull(SemanticsActions.ScrollBy) != null,
        )
        composeRule.onNode(
            hasAnyAncestor(hasTestTag("guideCopy")) and hasText("Chọn Mô tả cảnh", substring = true),
            useUnmergedTree = true,
        ).assertExists()
    }

    @Test
    fun homeSettingsReaderCueLiveRegionsRootFocusAndTrackingCameraAnnouncementRespectAccessibility() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val uiState = mutableStateOf(
            AssistantState(
                page = Page.HOME,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                    preferences = AppPreferences(showGuides = false, hasSeenIntro = true),
                ),
                playback = PlaybackState(
                    readerCue = ReaderCue(serial = 1L, words = "Không thể phát tiếng trên loa."),
                ),
            ),
        )
        composeRule.setContent {
            AssistantApp(state = uiState.value, send = {}) { Box(it) }
        }

        // #157-5: Root wrapper must not expose an unlabeled focusable node.
        composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus) and
                !hasClickAction() and
                !hasSetTextAction() and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription) and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription) and
                !SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress) and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText),
            useUnmergedTree = true,
        ).assertCountEquals(0)

        // #157-2: HomeScreen renders TalkBack live readerCue announcement cleanly.
        composeRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Không thể phát tiếng trên loa."),
            useUnmergedTree = true,
        ).assertIsDisplayed()

        // #157-1: SettingsScreen exposes TalkBack readerCue AND live checking state on OtaUpdateRow.
        uiState.value = uiState.value.copy(
            page = Page.SETTINGS,
            playback = uiState.value.playback.copy(
                readerCue = ReaderCue(serial = 2L, words = "Ứng dụng đang ở phiên bản mới nhất."),
            ),
            settings = uiState.value.settings.copy(
                otaCheck = OtaCheckResult(
                    status = OtaCheckStatus.CHECKING,
                    activeVersion = "1.0.0",
                    catalogSeq = 1L,
                    messageVi = "Đang kiểm tra bản cập nhật mới…",
                ),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ứng dụng đang ở phiên bản mới nhất."),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                hasText("Đang kiểm tra cập nhật…", substring = true),
        ).performScrollTo().assertIsDisplayed()

        // #157-6: Suppress misleading "Camera sẵn sàng" node while F5 tracking/processing is active.
        uiState.value = uiState.value.copy(
            page = Page.FEATURE,
            playback = uiState.value.playback.copy(readerCue = null),
            session = Workspace(
                mode = FeatureMode.OBJECT_FINDER,
                feed = Feed.READY,
                operation = Operation.FINDING,
                search = FinderState(sonarTargetVi = "chìa khóa"),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription("Camera sẵn sàng").assertCountEquals(0)

        // #157-7: F5 onboarding guide stays concise (~<= 85 words) while retaining every core safety/cue rule.
        val f5Guide = Instructions.guide(Workspace(FeatureMode.OBJECT_FINDER))
        val spokenWords = f5Guide.joinToString(" ") { it.speech }.trim().split(Regex("""\s+"""))
        val joined = f5Guide.joinToString(" ") { it.speech }.lowercase()
        assertTrue("F5 guide too verbose (${spokenWords.size} words)", spokenWords.size <= 85)
        assertTrue(joined.contains("lia chậm") && joined.contains("giữ yên"))
        assertTrue(joined.contains("bíp") && joined.contains("rung hai nhịp"))
        assertTrue(joined.contains("không đo khoảng cách") && joined.contains("dừng tìm"))
    }
}
